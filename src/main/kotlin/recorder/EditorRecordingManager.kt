package recorder

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.messages.Topic
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

val TRACKED_EXTENSIONS = setOf(
    // Set of file extension that we want the recorder to track.
    // This prevents the recorder from picking up files such as `.html` when
    // using `BYU_PYTEST_UTILS` which renders an HTML test report

    // python
    ".py",

    // c++
    ".h", ".cpp",

    // java
    ".java"
)

@State(name = "EditorRecordingManagerState", storages = [Storage("editorRecorder.xml")])
@Service(Service.Level.APP)
class EditorRecordingManager :
    Disposable,
    PersistentStateComponent<EditorRecordingManager.State> {
    private val logger = Logger.getInstance(EditorRecordingManager::class.java)
    private val eventMulticaster = EditorFactory.getInstance().eventMulticaster
    private var listener: DocumentListener? = null
    private var eventQueue: BlockingQueue<QueueItem>? = null
    private var workerThread: Thread? = null
    private var workspaceRoots: List<Path> = emptyList()
    private val recordingSessionState = RecordingSessionState()
    private var desiredRecordingState: Boolean = false
    private val activeRecordingPaths: MutableSet<Path> = mutableSetOf()
    private var originalInlineCompletionEnabled: Boolean? = null
    internal var recordingPluginGuard = RecordingPluginGuard()
    private var checkingRecordingPlugins = false
    private val usesLegacyCompletionFallback = !PublicPluginApi.supportsAutomaticDisable()
    private val inlineCompletionGuard = InlineCompletionGuard(
        savedOriginal = { originalInlineCompletionEnabled },
        saveOriginal = { originalInlineCompletionEnabled = it },
        silentFailures = usesLegacyCompletionFallback,
        changed = { change ->
            queueStatusEvent(change.type.eventType, "setting" to "inlineCompletion.enabled", "value" to change.value)
        }
    )


    companion object {
        val RECORDING_STATE_TOPIC: Topic<RecordingStateListener> =
            Topic.create("Record Editor Recording State", RecordingStateListener::class.java)
        val DOCUMENT_RECORDED_TOPIC: Topic<DocumentRecordedListener> =
            Topic.create("Document Change Recorded", DocumentRecordedListener::class.java)
        private const val BATCH_IDLE_MILLIS = 1000L
    }

    data class State(
        var wasRecording: Boolean = false,
        var originalInlineCompletionEnabled: Boolean? = null
    )

    override fun getState(): State = State(desiredRecordingState, originalInlineCompletionEnabled)

    override fun loadState(state: State) {
        desiredRecordingState = state.wasRecording
        originalInlineCompletionEnabled = state.originalInlineCompletionEnabled
        logger.info("Loaded recorder state: desiredRecordingState=$desiredRecordingState")
        if (desiredRecordingState) {
            scheduleRecordingResume()
        }
    }

    private fun scheduleRecordingResume() {
        ApplicationManager.getApplication().invokeLater {
            val openProjectCount = ProjectManager.getInstance().openProjects.size
            val shouldAttemptAutoStart = recordingSessionState.shouldAttemptAutoStart(
                    desiredRecordingState = desiredRecordingState,
                    isRecording = isRecording(),
                    openProjectCount = openProjectCount
                )
            logger.info(
                "Evaluated recorder auto-start: desiredRecordingState=$desiredRecordingState, " +
                    "isRecording=${isRecording()}, openProjectCount=$openProjectCount, shouldAttempt=$shouldAttemptAutoStart"
            )
            if (!shouldAttemptAutoStart) {
                if (desiredRecordingState && !isRecording() && ProjectManager.getInstance().openProjects.isEmpty()) {
                    logger.info("Deferring auto-start until a project is fully opened")
                }
                return@invokeLater
            }
            logger.info("Attempting to auto-start recording after IDE/plugin initialization")
            startRecording()
        }
    }

    /**
     * Manages registration of document listeners used to log editor input while a recording session is active.
     */
    fun startRecording() {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater { startRecording() }
            return
        }
        logger.info(
            "Start recording requested: isRecording=${isRecording()}, " +
                "openProjectCount=${ProjectManager.getInstance().openProjects.size}, os=${System.getProperty("os.name")}"
        )
        if (listener != null) {
            logger.warn("Recording already active; ignoring start request")
            return
        }
        // Modal dialogs pump the event queue. Ignore additional startup/resume requests until the
        // current check finishes so another project cannot bypass the gate or open a second modal.
        if (checkingRecordingPlugins) return
        checkingRecordingPlugins = true
        desiredRecordingState = false
        try {
            if (!recordingPluginGuard.canStart { desiredRecordingState = true }) return
        } finally {
            checkingRecordingPlugins = false
        }
        desiredRecordingState = true

        val queue = LinkedBlockingQueue<QueueItem>()
        eventQueue = queue
        workspaceRoots = collectWorkspaceRoots()

        if (workspaceRoots.isEmpty()) {
            logger.warn("No workspace roots found; recording listener will be active but may not record until projects are opened")
        } else {
            logger.info("Recording will monitor ${workspaceRoots.size} workspace root(s): ${workspaceRoots.joinToString()}")
        }

        val writer = RecordingEventWriter()
        workerThread = startWorker(queue, writer)
        recordingSessionState.clear()
        activeRecordingPaths.clear()

        val documentListener = object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                try {
                    if (event.newFragment.isNotEmpty() || event.oldFragment.isNotEmpty()) {
                        val virtualFile = FileDocumentManager.getInstance().getFile(event.document)
                        if (!shouldRecord(virtualFile)) {
                            return
                        }
                        val descriptor = documentDescriptorFor(event.document, virtualFile)
                        recordInitialStateIfNeeded(event, descriptor)
                        val currentText = event.document.charsSequence.toString()
                        val queuedEvent = buildQueuedChange(
                            descriptor = descriptor,
                            currentText = currentText,
                            offset = event.offset,
                            oldFragment = event.oldFragment.toString(),
                            newFragment = event.newFragment.toString()
                        )
                        val offered = eventQueue?.offer(queuedEvent) == true
                        logger.debug(
                            "Queued document change: document=${descriptor.displayName}, " +
                                "outputPath=${descriptor.outputPath}, offset=${event.offset}, " +
                                "oldLength=${event.oldFragment.length}, newLength=${event.newFragment.length}, offered=$offered"
                        )
                        updateRecordedDocumentState(descriptor, currentText)
                        notifyDocumentRecorded()
                    }
                } catch (t: Throwable) {
                    logger.error("Failed to record document change event", t)
                }
            }
        }

        // On older IDEs try disabling and reading back the preference before registering the
        // recording listener. The guard swallows legacy failures so recording can still proceed.
        if (usesLegacyCompletionFallback) inlineCompletionGuard.start()
        eventMulticaster.addDocumentListener(documentListener, this)
        listener = documentListener
        if (!usesLegacyCompletionFallback) inlineCompletionGuard.start()
        recordSnapshotsForOpenFiles()
        notifyRecordingStateChanged(true)
        logger.info("Editor recording started")
    }

    fun stopRecording(updatePreference: Boolean = true) {
        if (updatePreference) {
            desiredRecordingState = false
        }
        val toRemove = listener
        if (toRemove == null) {
            logger.warn("Recording not active; ignoring stop request")
            return
        }

        // Restore before closing the queue so the restoration is included in the recording.
        inlineCompletionGuard.stop()
        eventMulticaster.removeDocumentListener(toRemove)
        listener = null
        val queue = eventQueue
        queue?.offer(StopSignal)
        workerThread?.joinSafely()
        workerThread = null
        eventQueue = null
        workspaceRoots = emptyList()
        recordingSessionState.clear()
        activeRecordingPaths.clear()
        notifyRecordingStateChanged(false)
        RecordingFileDetector.onRecordingStopped()
        logger.info("Editor recording stopped")
    }

    override fun dispose() {
        if (listener != null) {
            stopRecording(updatePreference = false)
        }
    }

    private fun describeDocument(file: VirtualFile?): String =
        file?.let { formatVirtualFile(it) } ?: "unsaved document"

    private fun formatVirtualFile(file: VirtualFile): String = file.presentableUrl

    private fun String.escapeJson(): String = buildString(length) {
        for (ch in this@escapeJson) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> if (ch < ' ') {
                    append(String.format("\\u%04x", ch.code))
                } else {
                    append(ch)
                }
            }
        }
    }

    /**
     * Formats a value as a JSON field value (with proper escaping and quoting).
     */
    private fun formatJsonValue(value: Any): String = when (value) {
        is String -> "\"${value.escapeJson()}\""
        is Boolean, is Number -> value.toString()
        else -> "\"${value.toString().escapeJson()}\""
    }

    /**
     * Builds a JSON object string from a map of fields.
     */
    private fun buildJsonObject(fields: Map<String, Any>): String =
        fields.entries.joinToString(",", "{", "}") { (key, value) ->
            "\"$key\":${formatJsonValue(value)}"
        }

    /**
     * Safely parses a path string, returning null if invalid.
     */
    private fun parsePathSafely(pathString: String, context: String? = null): Path? =
        try {
            Paths.get(pathString).normalize()
        } catch (ipe: InvalidPathException) {
            if (context != null) {
                logger.warn("$context: $pathString", ipe)
            }
            null
        }

    /**
     * Writes JSON lines to a GZIP file, handling the common output stream setup.
     */
    private fun writeToGzipFile(path: Path, lines: List<String>): Boolean {
        logger.debug("Attempting to write ${lines.size} recording line(s) to $path")
        return try {
            val parent = path.parent
            if (parent != null) {
                logger.debug(
                    "Recording output parent status for $path: " +
                        "exists=${Files.exists(parent)}, isDirectory=${Files.isDirectory(parent)}, isWritable=${Files.isWritable(parent)}"
                )
            }
            GZIPOutputStream(
                Files.newOutputStream(
                    path,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND,
                    StandardOpenOption.WRITE
                )
            ).bufferedWriter(StandardCharsets.UTF_8).use { writer ->
                lines.forEach { line ->
                    writer.write(line)
                    writer.newLine()
                }
                writer.flush()
            }
            logger.info("Wrote ${lines.size} recording line(s) to $path")
            true
        } catch (ioe: IOException) {
            logger.warn("Failed to write to $path", ioe)
            false
        } catch (se: SecurityException) {
            logger.warn("Permission denied while writing to $path", se)
            false
        }
    }

    private fun startWorker(
        queue: BlockingQueue<QueueItem>,
        writer: RecordingEventWriter
    ): Thread {
        logger.info("Starting recording worker thread")
        return Thread({
            val batch = mutableListOf<QueuedDocumentChange>()
            val deferredSnapshots = mutableMapOf<String, MutableList<QueuedDocumentChange>>()
            val editedDocuments = mutableSetOf<String>()
            val settingHistory = mutableListOf<QueuedStatusEvent>()
            fun flushBatch() {
                flushOrDeferBatch(batch, writer, deferredSnapshots, editedDocuments)
            }

            try {
                while (true) {
                    when (val item = queue.poll(BATCH_IDLE_MILLIS, TimeUnit.MILLISECONDS)) {
                        is QueuedDocumentChange -> {
                            if (batch.isNotEmpty() && batch.first().descriptor.id != item.descriptor.id) {
                                flushBatch()
                            }
                            if (item.isRealEdit()) {
                                val docId = item.descriptor.id
                                if (editedDocuments.add(docId)) {
                                    item.descriptor.outputPath?.let { activeRecordingPaths.add(it) }
                                    deferredSnapshots.remove(docId)?.let { pending ->
                                        writer.writeBatch(item.descriptor, pending)
                                    }
                                    // A file may first be edited after a setting changes. Include
                                    // session setting history without creating files for untouched documents.
                                    item.descriptor.outputPath?.let { path ->
                                        settingHistory.forEach { writer.writeStatusEvent(it, setOf(path)) }
                                    }
                                }
                            }
                            batch.add(item)
                            logger.debug(
                                "Recording worker accepted document event: document=${item.descriptor.displayName}, " +
                                    "outputPath=${item.descriptor.outputPath}, pendingBatchSize=${batch.size}"
                            )
                        }

                        is QueuedStatusEvent -> {
                            flushBatch()
                            if (SettingChangeType.entries.any { it.eventType == item.statusType }) {
                                settingHistory.add(item)
                            }
                            logger.debug(
                                "Recording worker accepted status event: type=${item.statusType}, " +
                                    "activeRecordingPathCount=${activeRecordingPaths.size}"
                            )
                            writer.writeStatusEvent(item, activeRecordingPaths)
                        }

                        StopSignal -> {
                            logger.info("Recording worker received stop signal")
                            flushBatch()
                            if (deferredSnapshots.isNotEmpty()) {
                                logger.info(
                                    "Discarding ${deferredSnapshots.size} initial snapshot(s) with no edits"
                                )
                            }
                            break
                        }

                        null -> {
                            flushBatch()
                        }
                    }
                }
            } catch (_: InterruptedException) {
                logger.warn("Recording worker interrupted")
                Thread.currentThread().interrupt()
            } catch (t: Throwable) {
                logger.error(
                    "Recording worker encountered an unexpected error; attempting to flush remaining events.",
                    t
                )
            } finally {
                flushBatch()
                writer.close()
                logger.info("Recording worker stopped")
            }
        }, "EditorRecordingManager-Worker").apply {
            isDaemon = true
            start()
        }
    }

    private fun flushOrDeferBatch(
        batch: MutableList<QueuedDocumentChange>,
        writer: RecordingEventWriter,
        deferredSnapshots: MutableMap<String, MutableList<QueuedDocumentChange>>,
        editedDocuments: MutableSet<String>
    ) {
        if (batch.isEmpty()) {
            return
        }
        val descriptor = batch.first().descriptor
        val docId = descriptor.id

        if (docId in editedDocuments) {
            logger.debug(
                "Flushing recording batch: document=${descriptor.displayName}, " +
                    "outputPath=${descriptor.outputPath}, eventCount=${batch.size}"
            )
            writer.writeBatch(descriptor, batch)
        } else {
            logger.debug(
                "Deferring initial snapshot batch for ${descriptor.displayName} until a real edit arrives"
            )
            deferredSnapshots.getOrPut(docId) { mutableListOf() }.addAll(batch)
        }
        batch.clear()
    }

    private fun Thread.joinSafely() {
        try {
            join()
        } catch (_: InterruptedException) {
            interrupt()
            Thread.currentThread().interrupt()
        }
    }

    private fun logQueuedEvent(change: QueuedDocumentChange) {
        logger.info(formatChangeAsJson(change))
    }

    private fun buildQueuedChange(
        descriptor: DocumentDescriptor,
        currentText: String,
        offset: Int,
        oldFragment: String,
        newFragment: String
    ): QueuedDocumentChange {
        val previousText = recordingSessionState.documentState(descriptor.id)
        val replayedText = previousText?.let {
            RecorderChangeValidator.applyChange(it, offset, oldFragment, newFragment)
        }

        if (previousText != null && replayedText == currentText) {
            return QueuedDocumentChange(
                timestamp = Instant.now(),
                descriptor = descriptor,
                offset = offset,
                oldFragment = oldFragment,
                newFragment = newFragment,
                kind = ChangeKind.DELTA
            )
        }

        if (previousText != null) {
            logger.warn(
                "Document change did not replay cleanly; queueing full snapshot instead. " +
                    "document=${descriptor.displayName}, offset=$offset, oldLength=${oldFragment.length}, " +
                    "newLength=${newFragment.length}, previousLength=${previousText.length}, currentLength=${currentText.length}"
            )
        } else {
            logger.debug("No previous document state for ${descriptor.displayName}; queueing full snapshot")
        }
        return QueuedDocumentChange(
            timestamp = Instant.now(),
            descriptor = descriptor,
            offset = 0,
            oldFragment = currentText,
            newFragment = currentText,
            kind = ChangeKind.RECOVERY_SNAPSHOT
        )
    }

    private fun formatChangeAsJson(change: QueuedDocumentChange): String = buildJsonObject(
        mapOf(
            "type" to "edit",
            "editor" to "jetbrains",
            "recorderVersion" to RecorderMetadata.VERSION,
            "timestamp" to change.timestamp.toString(),
            "document" to change.descriptor.displayName,
            "offset" to change.offset,
            "oldFragment" to change.oldFragment,
            "newFragment" to change.newFragment
        )
    )

    /**
     * Formats a status event as JSON. Reusable for different status types.
     * @param timestamp The timestamp for the event
     * @param statusType The type of status event (e.g., "focusStatus", "activeEdits", "cursorPosition")
     * @param fields Key-value pairs to include in the JSON object
     */
    private fun formatStatusEventAsJson(timestamp: Instant, statusType: String, fields: Map<String, Any>): String =
        buildJsonObject(
            mapOf(
                "type" to statusType,
                "editor" to "jetbrains",
                "recorderVersion" to RecorderMetadata.VERSION,
                "timestamp" to timestamp.toString()
            ) + fields
        )

    private fun collectWorkspaceRoots(): List<Path> {
        val openProjects = ProjectManager.getInstance().openProjects
        if (openProjects.isEmpty()) {
            logger.info("No open projects found while collecting recorder workspace roots")
            return emptyList()
        }
        return openProjects.mapNotNull { project ->
            val basePath = project.basePath
            if (basePath == null) {
                logger.warn("Skipping project without base path: ${project.name}")
                null
            } else {
                parsePathSafely(basePath, "Skipping project with invalid base path: ${project.name}")
            }
        }
    }

    private fun shouldRecord(virtualFile: VirtualFile?): Boolean {
        if (virtualFile == null) {
            logger.debug("Skipping document change because it is not associated with a virtual file")
            return false
        }
        if (!virtualFile.isInLocalFileSystem) {
            logger.debug("Skipping non-local file: ${formatVirtualFile(virtualFile)}")
            return false
        }

        // Exclude all files that we do not want to track
        val extension = virtualFile.extension?.let { ".$it" } ?: ""
        if (extension !in TRACKED_EXTENSIONS) {
            logger.debug("Skipping untracked file type: extension=$extension, file=${formatVirtualFile(virtualFile)}")
            return false
        }
        // Exclude recording files themselves to prevent recursive recording
        if (virtualFile.name.contains(".recording.jsonl.gz")) {
            logger.debug("Skipping recording output file to avoid recursion: ${formatVirtualFile(virtualFile)}")
            return false
        }
        // Don't record if we don't have workspace roots yet
        if (workspaceRoots.isEmpty()) {
            logger.warn("Skipping ${formatVirtualFile(virtualFile)} because recorder has no workspace roots")
            return false
        }
        val filePath = parsePathSafely(virtualFile.path, "Skipping file with invalid path") ?: return false
        val shouldRecord = workspaceRoots.any { filePath.startsWith(it) }
        if (!shouldRecord) {
            logger.debug("Skipping file outside workspace roots: file=$filePath, roots=${workspaceRoots.joinToString()}")
        }
        return shouldRecord
    }

    fun isRecording(): Boolean = listener != null

    /**
     * Queues a status event to be written to all active recording files.
     * Used for events like focus changes that apply globally.
     */
    fun queueStatusEvent(statusType: String, vararg fields: Pair<String, Any>) {
        val queue = eventQueue
        if (queue == null) {
            logger.debug("Dropping status event because recording queue is not active: type=$statusType")
            return
        }
        logger.debug("Queueing status event: type=$statusType, fields=${fields.toMap()}")
        queue.offer(
            QueuedStatusEvent(
                timestamp = Instant.now(),
                statusType = statusType,
                fields = fields.toMap()
            )
        )
    }

    /**
     * Refreshes the workspace roots if recording is active.
     * Useful when projects are opened after recording has already started.
     */
    fun refreshWorkspaceRoots() {
        if (!isRecording()) {
            return
        }
        val oldSize = workspaceRoots.size
        val newRoots = collectWorkspaceRoots()
        workspaceRoots = newRoots
        logger.info("Refreshed workspace roots: $oldSize -> ${newRoots.size}; roots=${newRoots.joinToString()}")
    }

    fun shouldResumeRecording(): Boolean = desiredRecordingState

    fun recordSnapshotsForOpenFiles() {
        if (!isRecording()) {
            logger.debug("Skipping open-file snapshots because recording is not active")
            return
        }
        logger.info("Recording snapshots for open files across ${ProjectManager.getInstance().openProjects.size} project(s)")
        for (project in ProjectManager.getInstance().openProjects) {
            val fileEditorManager = FileEditorManager.getInstance(project)
            logger.info("Inspecting ${fileEditorManager.openFiles.size} open file(s) for project ${project.name}")
            for (file in fileEditorManager.openFiles) {
                recordSnapshotIfFileChanged(file)
            }
        }
    }

    fun recordSnapshotIfFileChanged(file: VirtualFile) {
        val queue = eventQueue
        if (queue == null) {
            logger.debug("Skipping snapshot because recording queue is not active: ${formatVirtualFile(file)}")
            return
        }
        if (!shouldRecord(file)) {
            return
        }
        val document = FileDocumentManager.getInstance().getDocument(file)
        if (document == null) {
            logger.warn("Unable to get document for open file: ${formatVirtualFile(file)}")
            return
        }
        val descriptor = documentDescriptorFor(document, file)
        val currentText = document.charsSequence.toString()
        if (!recordingSessionState.shouldQueueSnapshot(descriptor.id, currentText)) {
            logger.debug("Skipping unchanged snapshot for ${descriptor.displayName}")
            return
        }
        logger.info(
            "Queueing snapshot for ${descriptor.displayName}: outputPath=${descriptor.outputPath}, " +
                "textLength=${currentText.length}"
        )
        queueSnapshot(queue, descriptor, currentText)
        recordingSessionState.rememberDocumentState(descriptor.id, currentText)
    }

    private fun recordInitialStateIfNeeded(event: DocumentEvent, descriptor: DocumentDescriptor) {
        val queue = eventQueue ?: return
        if (recordingSessionState.hasDocumentState(descriptor.id)) {
            return
        }
        val initialText = computeDocumentTextBeforeChange(event)
        logger.info(
            "Queueing initial document state for ${descriptor.displayName}: outputPath=${descriptor.outputPath}, " +
                "textLength=${initialText.length}"
        )
        queueSnapshot(queue, descriptor, initialText)
        recordingSessionState.rememberDocumentState(descriptor.id, initialText)
    }

    private fun computeDocumentTextBeforeChange(event: DocumentEvent): String {
        val currentText = event.document.charsSequence.toString()
        if (currentText.isEmpty() && event.newFragment.isEmpty() && event.oldFragment.isEmpty()) {
            return ""
        }
        val builder = StringBuilder(currentText)
        val replaceStart = event.offset.coerceIn(0, builder.length)
        val replaceEnd = (replaceStart + event.newFragment.length).coerceAtMost(builder.length)
        builder.replace(replaceStart, replaceEnd, event.oldFragment.toString())
        return builder.toString()
    }

    private fun queueSnapshot(queue: BlockingQueue<QueueItem>, descriptor: DocumentDescriptor, text: String) {
        val snapshotEvent = QueuedDocumentChange(
            timestamp = Instant.now(),
            descriptor = descriptor,
            offset = 0,
            oldFragment = text,
            newFragment = text,
            kind = ChangeKind.INITIAL_SNAPSHOT
        )
        val offered = queue.offer(snapshotEvent)
        logger.debug("Queued snapshot: document=${descriptor.displayName}, outputPath=${descriptor.outputPath}, offered=$offered")
    }

    private fun updateRecordedDocumentState(descriptor: DocumentDescriptor, currentText: String) {
        recordingSessionState.rememberDocumentState(descriptor.id, currentText)
    }

    private sealed interface QueueItem

    private data class QueuedDocumentChange(
        val timestamp: Instant,
        val descriptor: DocumentDescriptor,
        val offset: Int,
        val oldFragment: String,
        val newFragment: String,
        val kind: ChangeKind
    ) : QueueItem {
        fun isRealEdit(): Boolean = kind != ChangeKind.INITIAL_SNAPSHOT
    }

    private enum class ChangeKind {
        INITIAL_SNAPSHOT,
        DELTA,
        RECOVERY_SNAPSHOT
    }

    private data class QueuedStatusEvent(
        val timestamp: Instant,
        val statusType: String,
        val fields: Map<String, Any>
    ) : QueueItem

    private data object StopSignal : QueueItem

    private data class DocumentDescriptor(
        val id: String,
        val displayName: String,
        val outputPath: Path?
    )

    private inner class RecordingEventWriter {
        fun writeBatch(descriptor: DocumentDescriptor, batch: List<QueuedDocumentChange>) {
            val targetPath = descriptor.outputPath
            if (targetPath == null) {
                logger.warn("Recording batch has no output path for ${descriptor.displayName}; writing ${batch.size} event(s) to IDE log only.")
                batch.forEach { logQueuedEvent(it) }
                return
            }
            val lines = batch.map { formatChangeAsJson(it) }
            logger.info("Persisting recording batch: document=${descriptor.displayName}, path=$targetPath, eventCount=${batch.size}")
            if (!writeToGzipFile(targetPath, lines)) {
                logger.warn("Failed to persist recording batch for ${descriptor.displayName}; falling back to IDE log.")
                batch.forEach { logQueuedEvent(it) }
            }
        }

        fun writeStatusEvent(event: QueuedStatusEvent, paths: Set<Path>) {
            val jsonLine = formatStatusEventAsJson(event.timestamp, event.statusType, event.fields)
            if (paths.isEmpty()) {
                logger.debug("No active recording files for status event ${event.statusType}; writing to IDE log only")
                logger.info(jsonLine)
                return
            }
            for (path in paths) {
                if (!writeToGzipFile(path, listOf(jsonLine))) {
                    logger.warn("Failed to persist status event ${event.statusType} to $path")
                }
            }
        }

        fun close() {
            // No persistent resources remain open between batches.
        }
    }

    private fun documentDescriptorFor(document: Document, virtualFile: VirtualFile?): DocumentDescriptor {
        val identifier = virtualFile?.path ?: "unsaved@${System.identityHashCode(document)}"
        val outputPath = virtualFile?.let { computeRecordingPath(it) }
        logger.debug(
            "Resolved document descriptor: id=$identifier, displayName=${describeDocument(virtualFile)}, outputPath=$outputPath"
        )
        return DocumentDescriptor(
            id = identifier,
            displayName = describeDocument(virtualFile),
            outputPath = outputPath
        )
    }

    private fun computeRecordingPath(file: VirtualFile): Path? =
        try {
            val source = Paths.get(file.path)
            val baseName = file.nameWithoutExtension.ifEmpty { file.name }
            val recordingPath = source.resolveSibling("$baseName.recording.jsonl.gz")
            logger.debug("Computed recording path for ${formatVirtualFile(file)}: $recordingPath")
            recordingPath
        } catch (ipe: InvalidPathException) {
            logger.warn("Unable to resolve recording path for ${file.path}; events will only be logged.", ipe)
            null
        }

    private fun notifyRecordingStateChanged(isRecording: Boolean) {
        logger.debug("Publishing recording state change: isRecording=$isRecording")
        ApplicationManager.getApplication().messageBus
            .syncPublisher(RECORDING_STATE_TOPIC)
            .recordingStateChanged(isRecording)
    }

    private fun notifyDocumentRecorded() {
        logger.debug("Publishing document recorded notification")
        ApplicationManager.getApplication().messageBus
            .syncPublisher(DOCUMENT_RECORDED_TOPIC)
            .documentChangeRecorded()
    }
}

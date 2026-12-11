# Changelog

## 2026-12-11.1

- Replace the manual plugin-disable requirement with a settings-only fallback on all supported IDE versions before 2026.3, including 2026.2.x, so a non-disableable Full Line plugin no longer prevents recording. No plugin prompt or restart is required on this path.
- Try to disable and read back the inline-completion setting before registering the recording listener. Leave already disabled settings off, monitor available settings during recording, and restore the original preference on stop.
- Support the older public `FullLineSettings.settingsState.enable` preference when the newer `MLCompletionSettings` boolean accessors are unavailable, resolving the current state after IDE settings changes.
- Silently continue on legacy lookup, read, write, verification, monitoring, or restoration failures. Retain a saved original preference after failed restoration so a later session can recover it.
- Preserve the 2026.3+ Air and Full Line permission prompts, plugin disabling, restart/resume behavior, and warning behavior.
- Update plugin and recorded-event metadata versions to `2026-12-11.1`.

## 2026-11-30.1

- Remove the internal plugin API usages reported by JetBrains Marketplace. Use version-specific public metadata and disabled-state APIs while retaining support for IDEs starting at 2025.1.
- On IDEs 2026.3 and newer, request JetBrains' plugin-disable permission and wait for the IDE to apply each change before restarting and resuming recording.
- On IDEs 2025.1 through 2026.2, show a centered modal with Open Plugins Settings and Cancel. Users disable Air and Full Line Code Completion manually when enabled, restart the IDE, and start recording again.
- Preserve cancellation, already disabled plugin handling, and protection against starting recording while changes or restart are pending.
- Resolve available public inline-completion setting accessors through the declared optional Full Line dependency; silently skip unavailable settings. Retain periodic enforcement and preference restoration without accessing the internal update-flow property.
- Fail plugin verification on internal API usage, compatibility problems, missing dependencies, or invalid plugin structure.
- Update plugin and recorded-event metadata versions to `2026-11-30.1`.

## 2026-11-23.2

- Check Air (`com.intellij.air`) and Full Line Code Completion (`org.jetbrains.completion.full.line`) before every manual or automatic recording start; absent or disabled plugins do not block recording.
- Show a modal listing enabled plugins with Cancel and Disable and Restart buttons. Cancel leaves recording stopped; Disable and Restart persists plugin changes and resumes recording after relaunch.
- Respect saved disabled plugin state even when PyCharm still includes the plugin in its loaded plugin list, preventing repeated restart prompts for already disabled plugins on 2026.2.
- Keep recording stopped until restart after the recorder disables plugins, including when IDE shutdown is canceled, and ignore duplicate startup requests while the modal is open.
- Continue turning off and monitoring available inline-completion settings independently of whether Full Line is already disabled, restoring the previous preference when recording stops.
- Silently skip inline-completion settings lookup when the plugin, service, or setting API is unavailable; continue recording without displaying the settings warning.
- Retain one warning per recording session for failures controlling or verifying an available inline-completion setting.
- Set the plugin and recorded-event metadata versions to `2026-11-23.2`.

## 2026-11-04.1

- Serialize completion checks with shutdown, ignore stale callbacks, and verify one warning per recording session; retain periodic enforcement when an IDE does not expose setting-change notifications.
- Resolve completion-setting methods from the actual service instance to handle separate plugin and content-module class loaders in PyCharm.
- Temporarily disable JetBrains language-model inline completion while recording and restore the previous preference on stop, retaining the original preference across restarts.
- Record inline completion changes as `recorderSettingChanged` for automatic changes and `userSettingChanged` for observed external changes, including changes before a file's first edit.
- Show a warning with an Inline Completion Settings button when automatic control or verification is unavailable.
- Updated plugin and recorder metadata versions to `2026-11-04.1`.

## 2026-04-30.1

- Added detailed diagnostic logging for recorder startup, workspace root detection, document event queuing, recording file writes, resume prompts, focus status events, and status widget toggles.
- Improved recording write failure diagnostics, including permission errors and fallback logging behavior.
- Updated plugin and recorder metadata versions to `2026-04-30.1`.

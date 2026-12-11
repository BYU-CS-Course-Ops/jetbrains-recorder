# Design

## Doc listener

DocChangedEvent -> queue
Other thread: queue -> batcher -> writer

Batch by:
- Document (flush if different document)
- Timestamp (flush after idle for 1 second)

The writer opens a new GZIP stream to write the provided batch.

The output location should be adjacent to the observed file:
and event in `program.py` should be written to `program.recording.jsonl.gz`

## Strategy

Avoid class variables when reasonable. Try to maintain a more functional design.

The goal is to keep the code simple and easy to reason about.

## Inline completion during recording

On IDEs 2026.3 and newer, before registering recording listeners or starting a writer,
`RecordingPluginGuard` checks Air (`com.intellij.air`) and Full Line Code Completion
(`org.jetbrains.completion.full.line`). Missing or already disabled plugins do not
block recording. Enabled plugins trigger a centered IDE modal listing the plugins
that must be disabled. Cancel leaves recording stopped. The same check applies to
manual starts and automatic resume. Duplicate start requests are ignored while
the modal or a permission/disable operation is pending.

`PublicPluginApi` uses the public `PluginDetailsService` for the newer plugin
checks. The settings-only fallback does not need plugin metadata. Reflection
allows this single plugin to keep a 2025.1 minimum while using newer public APIs
when available. It does not access `PluginManagerCore`, `PluginEnabler`,
`DisabledPluginsState`, or any other private API.

On 2026.3+, Disable and Restart invokes the public `PluginPermissionJavaShim`
with a `DisablePluginRequest` for each plugin. JetBrains displays its permission
dialog and applies the change only if permission is granted. The public action
schedules the operation asynchronously, so the recorder polls the public
disabled-state API before moving to the next plugin or requesting a restart.
Permission denial, failure, or a 30-second operation timeout leaves recording
stopped. Only a successful operation preserves automatic recording resume and
requests restart.

Before 2026.3, the plugin guard returns immediately without querying or requiring
plugin disablement. Full Line may be bundled and non-disableable in these IDEs.
Instead, the manager starts `InlineCompletionGuard` before registering its document
listener. The guard reads the preference, saves its original value, disables it if
necessary, and reads it back to verify the change. It keeps the existing periodic
monitor and restoration behavior. All legacy lookup, control, verification,
monitoring, and restoration failures are silent and do not block recording. No
plugin modal, permission request, or restart is needed for this fallback.

The 2026.3+ check respects the saved disabled plugin state even when an IDE still
includes disabled Full Line in its loaded plugin list. Plugins for which
the recorder requested changes in the current process remain blocked until that
process exits, preventing a canceled restart from allowing recording too early.
These pending restart IDs are kept only in memory so they do not cause another restart prompt
after relaunch. Plugin disabling persists until the user re-enables the plugin;
it is independent of the temporary inline-completion preference described below.

`InlineCompletionGuard` accesses the Full Line plugin's public boolean
`MLCompletionSettings` accessors through the declared optional plugin dependency
and the recorder's own class loader. It does not obtain another plugin's class
loader through private descriptor lookup. Reflection keeps the recorder loadable
when the optional plugin or its public setting accessors are unavailable. Methods
are resolved from the actual service instance: the lookup class can come from a
different class loader than the service in modular IDE builds, even when both
have the same class name.
On IDEs before 2026.3, if those accessors are missing, it falls back to the older
public `FullLineSettings.getSettingsState()` and the state's `getEnable()` /
`setEnable(boolean)` methods. The current state is resolved on each operation so
an IDE settings Apply or migration cannot leave the recorder reading a stale
state object. This older API is never used on 2026.3+.
It verifies the setting every second as a safeguard against startup migrations
and attempts to re-enable completion. It does not access the internal update-flow
property. Checks and shutdown are serialized so a pending check cannot disable
completion after the original preference has been restored. Session identifiers
reject stale timer callbacks and queued warning popups.

`InlineCompletionPolicy` saves the initial enable value before disabling it,
reverts observed attempts to enable completion, and restores the initial value on
stop. The original value is included in the recorder's persistent state so a
resumed session does not mistake a temporary disabled preference for the original.
Disposal restores the preference too, while preserving the recorder's existing
resume preference. A failed restoration retains the original value for recovery.

Observed value changes use the `recorderSettingChanged` and `userSettingChanged` schemas documented in
`RECORDING_FORMAT.md`. If the plugin, service, or reflective settings API cannot
be found, the guard silently skips the lookup and retries on later periodic
checks. On 2026.3+, once a setting is available, failures controlling or verifying it produce
one sticky warning per recording session with a button opening the Inline
Completion settings page. These failures do not stop code recording. Setting
control runs independently of the plugin check so an available preference is
still enforced when Full Line is already disabled. Third-party completion
plugins are outside the scope of these checks.

Validation includes headless tests against IntelliJ 2025.1 and regression
coverage for the settings-only fallback, both original preference values, legacy
read/write/verification/restoration failures, replaced setting state objects,
delayed and denied permission requests, cancellation, restart, and already disabled
but loaded plugins.
Plugin verification treats internal API usage as a failure, alongside compatibility
problems, missing dependencies, and invalid plugin structure. Local binary
verification reports Compatible with no API-usage notices on IntelliJ 2025.1
(IC-251.23774.435) and PyCharm 2026.3.1 (PY-263.8311.194). The reflected public API
signatures and their Internal annotations were also checked against the installed
PyCharm build; Plugin Verifier cannot validate reflective calls itself. The
permission and restart flow still requires manual verification in PyCharm 2026.3;
the settings-only fallback should be checked in PyCharm 2026.2.1 and 2025.x.
The full recommended IDE verification matrix runs in CI.

Public API migration references:

- [Internal API migration](https://plugins.jetbrains.com/docs/intellij/api-internal.html)
- [Public permission API in 2026.3](https://plugins.jetbrains.com/docs/intellij/api-notable-list-2026.html)
- [Plugin management changes in 2026.2](https://plugins.jetbrains.com/docs/intellij/api-changes-list-2026.html)

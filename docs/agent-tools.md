# Agent tools for development builds

Use `overdub dev --tools` to see which code reached a running app and check UI changes in parallel. The local CLI has two kinds of sessions.

- **App** is read-only. Inspect a paired Android, iOS, JVM or native macOS process, including its last observations while suspended.
- **Scene** is interactive. Each fixture runs in its own JVM with a private working directory and a pinned desktop build. It has its own navigation and remembered state. Use [agent-device](https://github.com/callstackincubator/agent-device) for native views, device input, permissions, keyboards and system UI.

The host needs Java 21 and the same [iroh support as hot reload](decisions/0013-hot-reload-over-iroh.md). Neither feature needs a virtual display. Mobile projects without a desktop target can use app sessions. The experimental DotKt runtime has no hot reload host.

## Try the counter

Build the CLI from this checkout. Run these commands on a development computer with the [counter](../samples/counter) prerequisites. Keep the Gradle property set in the terminal running the host so the normal and continuous builds use the same sources.

```sh
./gradlew :overdub-cli:installDist
export PATH="$PWD/modules/cli/build/install/overdub/bin:$PATH"
cd samples/counter
export ORG_GRADLE_PROJECT_agentTools=true
./gradlew overdubSceneDesktop
overdub dev --tools --target desktop
```

From another terminal with the CLI on PATH in the same project, run `overdub agent revisions --json`. This works without a connected app. Choose the ID of the desktop entry with `base: true` and `scene: true`. The unpatched base and subsequent updates each have an ID. A publication lists its build, target, attempt and up to 100 changed functions. The host keeps the 32 most recent updates and the base builds in memory. An active scene keeps its selected update. Restart the host after preparing a new base.

For the desktop app run `./gradlew run -PagentTools=true`. For mobile, build the target first with the same property, for example `./gradlew :androidApp:installDebug -PagentTools=true` or `./gradlew iosSimulatorApp -PagentTools=true`. Run the host without `--target desktop` to serve all built targets. In the app, choose **Pair diagnostics** and enter the code from `overdub agent pair --json`. The computer must be the one selected for hot reload. The code is good for one pairing for two minutes. Keep it private.

## Inspect a process

All commands accept `--project <folder>` (default current directory). Responses are JSON. Use `--json` for compact output. An operation that returns an `error` exits unsuccessfully. Use IDs from the responses in place of the examples below.

```sh
overdub agent list --json
overdub agent status --session "$phone" --json
overdub agent events --json
overdub agent events --session "$phone" --after 42 --json
overdub agent query lifecycle --session "$phone" --json
overdub agent wait --session "$phone" --revision "$revision" --phase rendered --timeout 5s --json
overdub agent revoke --session "$phone" --json
```

**Status.** The checkout, session, platform, build and rendering root identify the process being observed. Starting another process or pairing again gives a new session. Multiple agents can read it. `offered` means the app received the update. `installed` means the loader accepted it. `rendered` means the app reported a draw of its root. Wait for any of these phases, with a timeout between 1 ms and 60 s. A draw says nothing about whether the user saw it. An app with a stopped frame clock can install a revision before the screen changes.

**History.** Without a session, `events` reports Gradle attempts, errors and publications, including builds that never produced an update. A `cached` event at attempt zero identifies an update left by a previous build. The new Gradle run starts at attempt one. Then `shown`, `refused`, `requires_build` or `crashed` says what became of the update in each app that got it, also without pairing. It has the revision, the build of the app and the reason. After a crash, `restored` says whether an earlier version is back. `shown` means that Compose has run the change, not that it was drawn. If it has `notes`, they name [what the running app does not show](proposals/hot-reload.md#what-a-running-app-does-not-show). With a session it reports that session's lifecycle, reload outcomes and application events. Keep a separate cursor for each stream. Each retains 256 entries. A gap means some events are missing. The app buffers up to 32 events in memory between reports. A process killed before delivery loses those events. Restarting the host clears all sessions and history.

**Background.** Diagnostics run independently of Compose. They work while the OS lets the process run and reach its host. [Android can freeze a cached app](https://source.android.com/docs/core/perf/cached-apps-freezer) or [suspend networking](https://developer.android.com/training/monitoring-device-state/doze-standby). [UIKit normally suspends background apps](https://developer.apple.com/documentation/uikit/preparing-your-ui-to-run-in-the-background). The library starts no keepalive service. After four seconds without a report, status shows `live: false` and the age of the last observation. Queries require a live process. No response alone proves a crash. A returning process reconnects during the one-hour pairing lifetime.

### In a debug app

Use `overdub-dev` only in development builds. Keep a single `DevTools` per observed process, outside the UI. Create it after the developer chooses to pair. The example uses the embedded checkout key. For another trusted checkout, pass the same approved `server` as for hot reload.

```kotlin
val tools = DevTools(
    OverdubApp, pairingCode, platform = "android",
    queries = mapOf("playback" to { JsonPrimitive(player.state.value.name) }),
)
```

Use `at.quickme.overdub.dev.DevTools` and `kotlinx.serialization.json.JsonPrimitive`. Register short, thread-safe, read-only queries that return small values. Call `tools.lifecycle("background")` from lifecycle callbacks, `tools.event("sync.started")` for fixed diagnostic names and `tools.failure(exception)` for a caught failure. The trace omits exception messages and includes interpreted frames when available. Avoid personal data in names, logs and results. Call `tools.close()` to stop reporting. Revoking on the host also forgets the session.

```kotlin
Box(Modifier.drawWithContent {
    drawContent()
    tools.rendered()
}) {
    OverdubDev(tools) { App() }
}
```

Attach only one hot reload loop. For optional pairing without replacing the UI see the [shared example](../samples/counter/src/paired/kotlin/Preview.kt). A preview link or build ID alone does not pair a process. Preview code still has the app's permissions, including any [Shizuku grant](android-apk.md#optional-shizuku-installer). Use trusted code and test accounts.

## Run scenes in parallel

For each agent, start from an explicit revision and a new private control file. These examples use shell variables for IDs. Pass absolute paths across separate invocations. The CLI creates new files and refuses to overwrite an existing one.

```sh
run_dir="$(mktemp -d)"
overdub agent scene start --fixture counter --revision "$base" --control "$run_dir/control" --json
overdub agent snapshot --session "$scene" --png "$run_dir/before.png" --json
overdub agent press --session "$scene" --snapshot "$snapshot" --node "$button" \
    --request-id tap-1 --control "$run_dir/control" --settle --json
overdub agent wait --session "$scene" --text "One tap" --timeout 5s --json
overdub agent scene apply --session "$scene" --revision "$next" --control "$run_dir/control" --json
overdub agent scene stop --session "$scene" --control "$run_dir/control" --json
```

The optional PNG and semantics tree come from the same frame. Check the revision, frame and cursor. A node is valid within a snapshot. Re-read after `stale_snapshot` and treat `incomplete_tree` as inconclusive. Use a unique `--tag` instead of a snapshot and node. With `--settle`, check both `dispatched` and `settled`, then use the returned nodes and diff. Wait for a specific postcondition when a quiet frame is insufficient. The wait timeout includes time spent behind another command and reading the scene.

The [form fixture](../samples/counter/src/agent/kotlin/Fixtures.kt) also supports `set-text --tag name --text hello`, `scroll --tag list --dy 200` (pixels), `query length` and `invoke fail --args '{}'`. Only registered actions run. Test text replacement in the scene and actual keyboard behavior on the device.

**Ownership.** One writer holds a five-minute lease. Use `renew` or `release` with the session and control file. Another agent can `claim` with the session and a fresh control file after release or expiry. `session_busy` includes the remaining lease time. Reads do not require control. Pass the same request ID and arguments to recover an action result after a lost reply. The last 32 outcomes are retained, older spent IDs never dispatch again. On `unknown_outcome` inspect before acting. Stop finished scenes. An unleased scene idle for ten minutes is reaped. The host permits up to twelve active scenes subject to resources.

**Isolation.** Scenes use frozen copies of desktop classes, dependencies, fixtures and resources. A new scene installs its selected revision before the first composition and stays there across saves. Use `scene apply` to hot reload a compatible revision while keeping reusable state. Use separate worktrees and dev hosts for independent source edits. A separate process is not a security sandbox. Fixtures must use synthetic data, separate accounts or fake services. Declare a shared resource name to reject simultaneous use. Never put production credentials in a fixture.

### Add a fixture

Add `at.quickme.overdub:overdub-scene` at the plugin version to your development desktop source set alongside Compose Desktop and `overdub-dev`. Set `overdub { sceneMain = "fixtures.FixturesKt" }` and build `overdubSceneDesktop` (or substitute your JVM target name for `Desktop`). The [counter build](../samples/counter/build.gradle.kts) keeps fixtures behind a property.

```kotlin
package fixtures

import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.scene.SceneFixture
import at.quickme.overdub.scene.runScene

fun main(args: Array<String>) = runScene(
    args, OverdubApp,
    SceneFixture("example", allowCapture = { testScreenIsSafe() }) { TestApp() },
)
```

The fixture owns its capture policy. Return false on sensitive screens. Password nodes in the unmerged semantics tree also block capture, even if a parent clears child semantics. Do not wrap fixture content with another `OverdubDev` or release startup effects. See [ADR 0018](decisions/0018-agent-sessions.md) for the architecture and [testing](testing.md#agent-tools) for the end-to-end check.

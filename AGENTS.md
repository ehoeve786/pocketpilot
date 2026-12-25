# PocketPilot agent guide

Read this file, then [CLAUDE.md](CLAUDE.md) and [README.md](README.md), before editing.

- [README.md](README.md) is the public product and build overview. Do not treat this file as a second copy of it.
- [HANDOFF.md](HANDOFF.md) is the current state, what is on the owner's phone, the ordered to-do list with acceptance criteria, and open questions for the owner. Any agent (Claude, Codex, Grok or another) should be able to pick up a to-do from it cold. Its [PocketPilot Bot work log](HANDOFF.md#pocketpilot-bot-work-log) is the dated record of that assistant's changes; the same table is [below](#pocketpilot-bot-work-log).
- [CLAUDE.md](CLAUDE.md) holds the repository notes: module rules, build limits, resource prefixes, the privileged process, and where tests live. Follow it; do not rewrite it from here.
- Product and technical detail lives in the Claude Doc linked from [CLAUDE.md](CLAUDE.md) ("PocketPilot: Repository and Technical Specification"), not in this repo.
- Older product history is in [CHANGELOG.md](CHANGELOG.md).

## Conventions

- Update `AGENTS.md` in the same commit as any change to the repo.
- Keep [CHANGELOG.md](CHANGELOG.md) "## Unreleased" current in that same commit.
- When a pull request is merged, the next change renames its "Unmerged — …" heading in `AGENTS.md` to the merged form: ``### [#N](…) — title (`sha`)``.

The non-negotiables are in [CLAUDE.md](CLAUDE.md). Short form:

- Package root `app.pocketpilot`. Gradle paths mirror folders. New modules apply a `pocketpilot.*` convention plugin from `build-logic`, never the Android Gradle Plugin or Kotlin plugins directly.
- No product flavors. The app is the OSS distribution (`app.pocketpilot.oss`). There is no per-distribution gating: every tool, trigger and action is in the one build.
- Versions live only in `gradle/libs.versions.toml`. AGP, Kotlin, and KSP are bumped together.
- Style is ktlint (`ktlint_official`, see `.editorconfig`). Run `./gradlew ktlintFormat` before committing.
- Library modules prefix string and drawable resources with the module path (`feature_agent_`, `core_designsystem_`). Lint fails otherwise.
- Prefer short, accurate commit messages and pull request descriptions.
- When forcing a transitive dependency version, also record checksums in `gradle/verification-metadata.xml`, including `.module` files when verification rejects them.
- Do not turn Automatic dependency submission back on. Fix the repo-owned workflow in `.github/workflows/dependency-submission.yml` instead.
- Maven Central is reached only through Google's mirror (`MavenCentralMirror` in both settings files), never `mavenCentral()`: the real host rate-limits CI with HTTP 429, which Gradle treats as fatal.
- Battery: reduce always-on accessibility and polling work. Leave the app Unrestricted. Battery optimization stays off because automations, MCP, and overlays need the process to keep running.

## Purpose

PocketPilot is an Android app (`app.pocketpilot.oss`) that turns a phone into an MCP server AI clients can drive (Claude, ChatGPT, Gemini, and others) without root and without a tethered PC after setup. Access is Wireless debugging / Shizuku, Accessibility, and MediaProjection. Status is beta. License is Apache-2.0.

There are no product flavors. Debug builds add `.debug` and install beside release. Build requirements and Gradle tasks are in [README.md](README.md).

Shizuku and Accessibility control, remote access (Tailscale and WireGuard), the MCP server, Agent mode, and the automation engine are built. Remaining product work is tracked in the technical specification.

## Key layout

Gradle paths mirror folders (`core/policy` is `:core:policy`). The table is the short map from [README.md](README.md). [Repository structure](#repository-structure) names each module and the files agents open most often.

| Path | What lives there |
|---|---|
| `app/` | Android app shell, DI, automation host |
| `core/` | Domain and engine: `model`, `common` (pure Kotlin), `orchestrator`, `capabilities`, `policy`, `tools`, `automation`, `audit`, `imaging`, `designsystem` |
| `capability/` | Phone access: `shizuku`, `accessibility`, `screencapture`, `files`, `notifications`, `apps`, `device`, `api` |
| `server/` | MCP over HTTP (`mcp`, `http`) and OAuth (`oauth`) |
| `network/` | Tailscale, WireGuard, public access, certificates, and `api`. Also `ssh` and `gonet` (see [CLAUDE.md](CLAUDE.md)) |
| `agent/` | Agent mode: `providers-api`, adapters under `providers/` (`anthropic`, `gemini`, `openai`, `openai-compatible`), `runtime`, `model-registry` |
| `feature/` | UI screens: `agent`, `automations`, `approvals`, `clients`, `network`, `onboarding` |
| `build-logic/` | Convention plugins and `checkModuleGraph` |
| `.github/workflows/` | `ci.yml`, `dependency-submission.yml`, `release-build.yml`, `verification-metadata.yml` |
| `gradle/libs.versions.toml` | The only place dependency versions are declared |
| `gradle/verification-metadata.xml` | Dependency verification checksums |
| `gradle/force-patched-versions.settings.gradle.kts` | Forced minimums for transitive Dependabot alerts ([#227](https://github.com/ehoeve786/pocketpilot/pull/227)), applied from `settings.gradle.kts` |

## Repository structure

Module level, plus notable files. Source packages under `src/main/kotlin` are omitted except those files. Build output, `.gradle`, and the wrapper jar's contents are omitted. Every path below is in the tree.

```text
.
├── AGENTS.md                          # this file; update it in the same commit as any other change
├── CLAUDE.md                          # module rules, build limits, resource prefixes, test targets
├── README.md                          # public product and build overview
├── CHANGELOG.md                       # product history, including work older than Recent work
├── LICENSE                            # Apache-2.0
├── .editorconfig                      # ktlint_official
├── .gitignore
├── settings.gradle.kts                # includes every module; applies gradle/force-patched-versions.settings.gradle.kts
├── build.gradle.kts                   # root plugin classpath, including pocketpilot.module.graph
├── gradle.properties                  # configuration cache on and failing; AndroidX
├── gradlew
├── gradlew.bat
├── app/                               # :app — activity, Hilt graph, MCP foreground service, automation host
│   ├── src/androidTest/               # emulator tests (CI job "Emulator tests"); @DeviceOnly marks phone-only ones
│   ├── build.gradle.kts
│   ├── src/main/AndroidManifest.xml
│   └── src/main/kotlin/app/pocketpilot/
│       ├── MainActivity.kt            # single activity
│       ├── PocketPilotApplication.kt  # Hilt application; starts Shizuku and the privileged process
│       ├── automation/AndroidAutomationHost.kt  # phone side of the rules engine (tools, speech, flashlight)
│       └── server/PocketPilotService.kt         # foreground service for the MCP server, Tailscale, and WireGuard
├── core/                              # domain and engine; Gradle path :core:<name>
│   ├── model/                         # pure Kotlin types: tools, sessions, scopes
│   ├── common/                        # pure Kotlin helpers: clock, ULID, accessibility listen plan
│   ├── orchestrator/                  # tool registry and call dispatcher
│   ├── capabilities/                  # picks Accessibility or Shizuku per call
│   ├── policy/                        # rate limits, Allow/Ask/Block, app deny list
│   ├── tools/                         # MCP tool handlers (screen, UI, apps, settings, files, shell, home)
│   ├── automation/                    # rules engine: catalog, triggers, conditions, actions; main unit-test target
│   ├── audit/                         # tool-call audit events and redaction
│   ├── imaging/                       # crop, redact, scale, dHash
│   └── designsystem/                  # shared Compose theme, bento cards, status tiles
├── capability/                        # phone access; implementations depend only on api, model, and common
│   ├── api/                           # interfaces: screen, apps, files, notifications, settings, shell, home, termux
│   ├── accessibility/                 # Accessibility service: snapshots, gestures, overlays, floating text
│   ├── screencapture/                 # bitmap encoder (WebP, JPEG, PNG)
│   ├── files/                         # Storage Access Framework file store
│   ├── notifications/                 # notification listener
│   ├── apps/                          # package-manager launch and listing
│   ├── device/                        # device info, location, sensors, audio
│   └── shizuku/                       # shell-user process, wireless-debugging client, native pairing
│       ├── src/main/kotlin/app/pocketpilot/capability/shizuku/PrivilegedMain.kt     # entry of PocketPilot's own shell process
│       ├── src/main/kotlin/app/pocketpilot/capability/shizuku/PrivilegedStarter.kt  # pairs wireless debugging and starts PrivilegedMain
│       ├── src/main/kotlin/app/pocketpilot/capability/shizuku/adb/AdbClient.kt      # adb client used to start that process
│       └── src/main/cpp/
│           ├── CMakeLists.txt         # builds libpocketpilot_adb against BoringSSL and libc++
│           └── adb_pairing.cpp        # SPAKE2 pairing
├── server/
│   ├── mcp/                           # MCP SDK mapping of tool calls
│   ├── http/                          # Streamable HTTP server, bearer auth, session binding
│   │   └── src/main/kotlin/app/pocketpilot/server/http/McpSessionBindings.kt
│   └── oauth/                         # OAuth 2.1 server for remote clients (PKCE, refresh, lockout)
├── network/
│   ├── api/                           # provider interface, secret store, healthy-link poll interval
│   ├── tailscale/                     # embedded Tailscale (tsnet via gonet)
│   ├── wireguard/                     # userspace WireGuard (via gonet)
│   ├── certificates/                  # Let's Encrypt certificates through Cloudflare DNS
│   ├── public-access/                 # relay setups for GL.iNet, nginx, and Caddy
│   ├── ssh/                           # SSH servers rules can run; the client is Go
│   │   └── src/main/kotlin/app/pocketpilot/network/ssh/SshServers.kt
│   └── gonet/                         # one gomobile AAR; a process holds a single Go runtime
│       ├── build.gradle.kts           # gomobileBind task; the AAR stays inside this module
│       └── go/                        # Go sources; `go test ./...` runs here
│           ├── go.mod
│           ├── go.sum
│           └── ssh.go                 # SSH client for the "Run an SSH command" action
├── agent/                             # Agent mode
│   ├── providers-api/                 # ModelProvider contract
│   ├── model-registry/                # bundled model descriptors and user overrides
│   ├── runtime/                       # plan, act, observe loop, budgets, transcripts; main unit-test target
│   └── providers/
│       ├── anthropic/
│       ├── gemini/
│       ├── openai/
│       └── openai-compatible/         # DeepSeek, Qwen, OpenRouter, Groq, Mistral, Ollama, LM Studio, llama.cpp
├── feature/                           # Compose screens; feature modules do not depend on each other
│   ├── agent/                         # Agent mode card (the Chat tab was removed)
│   ├── automations/                   # rule list, builder, share, SSH settings
│   ├── approvals/                     # confirmation prompts
│   ├── clients/                       # connected apps and the kill switch
│   ├── network/                       # "your own network" card
│   └── onboarding/                    # first-run setup guide
├── build-logic/                       # included build of convention plugins
│   ├── settings.gradle.kts
│   └── convention/
│       ├── src/main/kotlin/ModuleGraphConventionPlugin.kt   # registers checkModuleGraph on the root project
│       ├── src/main/kotlin/app/pocketpilot/buildlogic/ModuleGraphRules.kt  # spec section 2 dependency rules
│       └── src/test/kotlin/app/pocketpilot/buildlogic/ModuleGraphRulesTest.kt
├── .github/
│   ├── actions/setup-build/action.yml # JDK, Go, gomobile, pinned NDK and CMake, SDK licences
│   └── workflows/
│       ├── ci.yml                     # lint, tests, module graph, debug APK; release APK on pull requests
│       ├── dependency-submission.yml  # Gradle graph after setup-build (#225)
│       ├── release-build.yml          # manual signed release APK
│       └── verification-metadata.yml  # manual rewrite of gradle/verification-metadata.xml
└── gradle/
    ├── libs.versions.toml             # the only version catalog; AGP, Kotlin, and KSP move together
    ├── verification-metadata.xml      # dependency checksums, including .module files
    ├── force-patched-versions.settings.gradle.kts  # transitive Dependabot pins (#227)
    └── wrapper/
        ├── gradle-wrapper.properties  # Gradle 9.9.4
        └── gradle-wrapper.jar
```

Convention plugin sources (`AndroidApplicationConventionPlugin`, `AndroidLibraryConventionPlugin`, `JvmLibraryConventionPlugin`, `HiltConventionPlugin`, `KotlinSerializationConventionPlugin`, and the Compose variants) live next to `ModuleGraphConventionPlugin.kt`. Other `.go` files under `network/gonet/go/` are the Tailscale, WireGuard, certificate, and proxy bindings that `ssh.go` sits beside.

## PocketPilot Bot work log

Dated log of work the owner's assistant PocketPilot Bot drove through cloud agents. The same table, with the notes on how the times were taken, is in [HANDOFF.md](HANDOFF.md#pocketpilot-bot-work-log). This log is those items. #229 and later stay under Recent work.

Times are Pacific Standard Time (UTC−8). The UTC instant is in parentheses. Merge times are GitHub `merged_at`. The release time is GitHub `published_at`.

| Date/time (PT) | PR or item | Summary | SHA |
|---|---|---|---|
| Nov 30, 2026, 6:02 PM PT (2026-12-01T02:02:58Z) | [Release `pr-224`](https://github.com/ehoeve786/pocketpilot/releases/tag/pr-224) | Signed release APK of [#224](https://github.com/ehoeve786/pocketpilot/pull/224)'s head, `PocketPilot-597.apk`, for an on-device check. | `44ca7ef53edd206fd1a9c1af6810937959091e58` |
| Nov 30, 2026, 7:29 PM PT (2026-12-01T03:29:25Z) | [#225](https://github.com/ehoeve786/pocketpilot/pull/225) | Repo-owned `.github/workflows/dependency-submission.yml`, replacing GitHub's managed Automatic Dependency Submission job, which fails on the NDK licence. | `826f393771b13f2fdbc47f61ff6ba8c089a018ee` |
| Nov 30, 2026, 7:29 PM PT (2026-12-01T03:29:33Z) | [#224](https://github.com/ehoeve786/pocketpilot/pull/224) | Idle battery fix. The app stays on Unrestricted battery. | `6de465bfd4eb5ddf965c42836635bfd7a9495500` |
| Nov 30, 2026, 8:07 PM PT (2026-12-01T04:07:33Z) | [#227](https://github.com/ehoeve786/pocketpilot/pull/227) | Transitive dependency pins for security alerts. `logback-core` left unfixed because ktlint pulls it in. | `b0e18ca3dd23a609e4f2dd1269f4b903d39f7803` |
| Dec 1, 2026, 9:03 AM PT (2026-12-01T17:03:50Z) | [#228](https://github.com/ehoeve786/pocketpilot/pull/228) Repository structure | Repository Structure section, a commit on the pull request, included in the squash merge `7a73542d4bbcc2327631d67d0db9a230201142e7`. | `c8fcbb1a7190b1db6a06c4ec9116d92c88e208f5` |
| Dec 1, 2026, 9:11 AM PT (2026-12-01T17:11:04Z) | [#228](https://github.com/ehoeve786/pocketpilot/pull/228) | Added `AGENTS.md`, the rule that every repo change updates `AGENTS.md`, and the Repository Structure section (commit above). | `7a73542d4bbcc2327631d67d0db9a230201142e7` |
| Dec 7, 2026, ~10:30 AM PT (≈2026-12-07T18:30:00Z) | Read-only review | Reviewed `HANDOFF.md` and open pull requests. The only open PR is [#226](https://github.com/ehoeve786/pocketpilot/pull/226) (Dependabot, Kotlin 2.3.0 to 2.4.21). CI is red: `gradle/verification-metadata.xml` has no Kotlin Compose plugin 2.4.21 entries, and the signed-release job reports `RELEASE_KEYSTORE_BASE64` is not set, so Dependabot runs cannot read the release keystore secret. The branch is behind `main` (its base is still `6de465b`). Keep on HOLD. `main` at `077741c` had lint, the debug APK, and dependency submission succeeding; the signed release job was skipped on the push. GitHub-managed Automatic Dependency Submission is still enabled; its latest runs failed (newest 2026-12-01T03:29:35Z). No code changed. | — |

## Recent work

The pull requests below are the write-ups; this section is the short form. Dates and merge SHAs for PocketPilot Bot are in the work log above.

### #285–#290 and the pairing notification — connecting apps, service notifications (2026-12-25)

- **Service notifications (#285).** Android posts a `startForeground` notification a moment later, so a `notify()` right after it can be replaced by the older text. `PocketPilotService.showForeground` posts every change through `startForeground`; `AutomationService` sets its rule count before it starts.
- **Callbacks (#287).** `AuthorizationServer.HTTPS_CALLBACKS` maps a host to an app and an exact path pattern for Claude, Grok and Gemini; a port, user or query is refused. Gemini signs in through Google's OAuth relay, which also serves other projects, so only paths with `user_bound_custom-mcp-` ids are allowed. It registers six callbacks at once, and all must pass.
- **Grants (#288).** An approval ends every earlier grant of the same client first (`endGrants`), whatever address it names. `dropSupersededGrants` cleans up older saves at start. A client that registers again for another address keeps its earlier entry, by design.
- **Revocations (#289).** `revoke` adopts the change in memory, then saves. If saving fails it deletes the saved state (`OAuthStore.clear`), or the access would come back at the next start, and tries to save again. "Disconnect everything" closes the networks before it ends access. Open: with full storage Android may not save that public access and WireGuard are off.
- **Pairing (#290 and after).** `ApprovalCenter` posts one notification per sign-in waiting for its code. It names the app and the callback host, never the code, because notification history and apps with notification access can read it. `CopyCodeReceiver` looks the code up by request id and refuses while `ControlOverlay.actedRecently`. At most 4 pop up a minute; the rest go to the quiet channel. `ApprovalActivity` (`FLAG_SECURE`) shows the code on a tap, and opens by itself once the browser has sent it, or at once when approval notifications cannot pop up. `cardToShow` keeps the card on screen until it is answered.
- Known limit: an accepted rule can still tap "Copy code", since rules do not count as an app acting. The owner's Allow is needed after that.

### #281–#284 — Accessibility restored by the privileged process

- Found on the owner's Samsung (Android 17): after a force-stop, `enabled_accessibility_services` still lists PocketPilot's service, but AccessibilityManagerService drops it from its in-memory enabled set (`dumpsys accessibility`, "Enabled services:{...}"), so it is never bound again; the package is not stopped once the privileged process restarts the app. On a force-stop or an update the system also removes the service from the setting altogether: `dumpsys settings` keeps a history per key in each user's section (`SECURE SETTINGS (user N)`, then "History (enabled_accessibility_services)", oldest first, one `time:MM-dd HH:mm:ss.SSS` line per write in device local time with no year, `oldValue:`/`newValue:` cut to exactly 100 characters with no `...` marker on this Samsung (other builds may add `...`), each line ending in `package:<writer>`), and that removal shows `package:android`; the owner turning it off in Settings shows `package:com.android.settings` (or `com.android.settings.intelligence`), PocketPilot's own writes `package:com.android.shell`. The writer `android` alone is not proof: the system also writes as `android` when another Accessibility app is force-stopped and when the owner turns a service off with the Accessibility shortcut, the Quick Settings tile or the volume keys. #280's `A11yRecovery` never made an attempt on the device (no log line). Writing the setting once with PocketPilot's entry moved to the other end makes the manager read it again; the service connects within about 3 s (with the built-in process, without the app being opened).
- `capability/shizuku/AccessibilityList` (pure, JVM-tested in `AccessibilityListTest`): `entries`, `contains` (full or short form), `enabledInManager` (the "User state" block whose `id=` is the user, one regex for its "Enabled services:{{...}, ...}" entry, which can span lines, then `findAll` on component tokens; null when that user has no entry), `componentOf(pkg)` (`<pkg>/SERVICE_CLASS`, used by `PrivilegedService`'s check, `PrivilegedMain` and `ShizukuConnection`), `moved` (PocketPilot's entry moved first, or, when it is already first, the last other entry moved up behind it, so it stays inside the history's visible part; with fewer than two other entries a trailing ":" is toggled; null when not listed), `added` (PocketPilot's entry put first, others in order after it, so a later removal's cut old value still shows it), `plan` (from the enabled set and the setting: `Write(list)`, `NotListed`, `NoManagerEntry` or `AlreadyEnabled`; `RateLimited` comes from the service), `historyBlock(lines, userId)` (from the lines of `dumpsys settings`, the first "History (enabled_accessibility_services)" block inside a `... SETTINGS (user <userId>)` section, never one of another user or outside any section: header plus its `time:` lines, capped at 16,000 characters dropping the oldest; reads every line so the pipe drains), `lastChange` (its last `time:` line as `HistoryLine(time, oldValue, writer)`, each null when the line was cut before the field whole; never an earlier line; `lastWriter` is its writer), `historyTimeMs` (`MM-dd HH:mm:ss.SSS` in a given `TimeZone`, the year of the evidence, the one before or after, whichever is nearest, so 12-31 against 01-01 works; null for a bad or impossible date), `withinEvidenceWindow` (±`EVIDENCE_WINDOW_MS`, 15 s), `oldValueNamesUs` (in the visible part, before a closing `...`, or a value of 100 characters or more, which counts as cut: an entry of PocketPilot's package `app.pocketpilot.oss/`, or, for a cut value, a last partial entry of at least 8 characters that is a prefix of the component, `app.pock`; a cut value without either is not ours and gives `NOT_OURS`, never remembered) and `planNotListed(setting, component, ownerRequested, last, stopEvidenceMs, zone)` (`Add(list)` when `ownerRequested`; for an automatic run only when `stopEvidenceMs` > 0 and the last line was written by exactly `android` (`SYSTEM_WRITER`) within the window with an old value whose visible part names PocketPilot; else `LeftOff(why)`, `Why` being `NO_EVIDENCE`, `UNREADABLE` (writer, time or old value not readable), `NOT_SYSTEM`, `OUTSIDE_WINDOW`, `NOT_OURS`, plus the service's `EVIDENCE_USED`, `CHANGED` and `NOW_LISTED`; only `NOT_SYSTEM` is `definite`). `plan` returns a `Restore.ListedPlan` and `planNotListed` a `Restore.NotListedPlan`, so each `when` is exhaustive without the other's cases. `RestoreRateLimit` (max runs per sliding window, clock passed in) limits automatic reorder writes; `AddEvidence` (per user, the last `stopEvidenceMs` that produced an add, recorded only after the add's `settings put` calls succeeded) limits automatic adds to one per force-stop or update. Limit: the history cuts old values to about 100 characters, so when PocketPilot's entry sits beyond the visible part (the owner turned it on in Settings after several other services), an automatic re-add after a force-stop does not happen; the button still works. Tests use realistic history samples (writers `android`, `com.android.settings`, `com.android.settings.intelligence`, `com.android.shell`, a missing block, a cut last line, two user sections), the time parsing with the year boundary and a leap day, the window inside and outside, the old value (names us, cut inside our entry at 8 characters or more, cut without us, whole without us), the not-listed decision table, the once-per-evidence rule and the rate limit. `SERVICE_CLASS` names `PocketPilotA11yService`; an app test checks it matches.
- `IPocketPilotPrivileged.restoreAccessibility(component, ownerRequested, stopEvidenceMs)` (`oneway`, code 28, `PrivilegedService.VERSION` 11), so the built-in process and Shizuku share one path. `PrivilegedService` accepts only `<pkg>/SERVICE_CLASS`, takes the user from the calling uid (`PrivilegedService.userOf`, the one place for the per-user uid range), and returns at once. One run at a time on a `pp-a11y-restore` thread (`restoreLock`); a call while one runs returns false and is kept as the one pending request when it is owner-requested or automatic with evidence (an automatic one never replaces a pending owner request), which the running thread runs before it exits; an automatic call without evidence is dropped (logged). Each step reads `settings --user N get secure enabled_accessibility_services`. When it does not list the service (first step only): an owner-requested run adds it (no evidence needed); an automatic one leaves it off, logged with why, without `dumpsys settings` when `stopEvidenceMs` is 0, when `AddEvidence` says it already produced an add for this user, or when the user, setting string and `stopEvidenceMs` all equal those remembered for a definite `NOT_SYSTEM` (new evidence reads the history again); else it runs `dumpsys settings` (through `run` with an `extract` that keeps only `historyBlock(lines, userId)`) and applies `planNotListed` to `lastChange` with the current zone (`TimeZone.setDefault(null)` then `getDefault()` on each run, since this long-lived process would otherwise keep the zone it first read). On `LeftOff` it logs why and the line, and remembers the user, setting string and evidence only for `NOT_SYSTEM` (never for an unreadable writer or time, a timeout or a cut line); any run that reads a different string clears it. On `Add` it reads the setting again: if it now lists the service it stops (`NOW_LISTED`); if it changed it decides again once from the new value (then `CHANGED`); else it puts the list built from that fresh value with PocketPilot first and `accessibility_enabled` 1, then (automatic) records the evidence, so a failed write leaves it unused, then re-checks as below. When it lists the service, it runs `dumpsys accessibility` and reads the setting again, all through its own `run` (output caps, timeout, kill), and on `Write` puts the list it just read with the entry moved, so the write is never based on a stale list. An automatic run takes a `RestoreRateLimit` token only right before its first reorder write (at most 5 per 10 minutes with `SystemClock.elapsedRealtime`, kept for the life of the privileged process; else `RateLimited`, logged, nothing written), so `NotListed`, `NoManagerEntry` and `AlreadyEnabled` cost none; owner requests and adds are not limited by it. It re-checks after 5 s and writes at most twice. `AlreadyEnabled` (the manager has it but the app is not bound) writes nothing, since a reorder does not change the enabled set; it is logged and the button's settings fallback covers it. Logs under tag `PocketPilotA11yRestore`.
- Trigger: `ShizukuConnection` (given `A11yBridge.connected` as a `StateFlow` and the app scope by `AppModule`) calls `restoreAccessibility` (1) 3 s after a binder of either source attaches (Shizuku's `onServiceConnected` or the built-in process's `attach`; a newer attach replaces a pending check) and (2) when `connected` turns false and stays false for 3 s (`drop(1)` + `debounce`) while a binder is attached; in both, only if Accessibility is still not connected, with `ownerRequested` false and `stopEvidenceMs` from `ActivityManager.getHistoricalProcessExitReasons(packageName, 0, 5)`: the newest timestamp among exits with `REASON_USER_REQUESTED` (force-stop; API 30 = minSdk) or, from API 33, `REASON_PACKAGE_UPDATED`; 0 when none or unreadable. Each is logged under tag `A11yRestore`. With Shizuku alone nothing restarts the app after a force-stop, so the attach check runs at its next start. `PrivilegedMain` also triggers it itself: after every successful delivery of the binder (`BinderSender`'s `afterDelivery`: the first one of a fresh process and each one after an app death; not failed retries), it posts one runnable that calls `PrivilegedService.restoreAccessibilityFor(componentOf(pkg), userOf(appUid), ownerRequested = false, stopEvidenceMs = 0)` in-process (no binder hop; the binder method shares it) `RESTORE_DELAY_MS` (4 s) later, removing a pending one first so redeliveries coalesce. It has no evidence, so it only ever reorders; after a force-stop the add comes from the app's check 3 s after the built-in binder attaches (if that arrives while PrivilegedMain's run is going, it is kept and runs after it). Idempotent (`AlreadyEnabled`/`NotListed`/`LeftOff`/`RateLimited` write nothing, at most one add per force-stop or update and 2 writes per run with a re-check 5 s after each, one run at a time); a healthy delivery costs one `settings get`, plus `dumpsys accessibility` while the service is listed, and `dumpsys settings` only for an automatic run with fresh evidence while it is not. Device finding (Samsung, Android 17): the button's restore worked within about 1 s, but after a force-stop with the app not opened the app-side trigger alone did not restore it (the manager's enabled set still lacked PocketPilot while the setting listed it); the app-side trigger for an attach and for a drop while connected stay. Samsung hides app log lines by default, so diagnose with `dumpsys accessibility` ("Enabled services") and `settings get secure enabled_accessibility_services`, not logcat. Recovery needs PocketPilot's process: the built-in process restarts it on its own after a force-stop; with Shizuku alone nothing restarts it, so recovery happens when the app next starts (opening it, or anything else that starts its process).
- App: `A11yRebinder.turnOn()` (the "Turn on Accessibility" button), whenever a privileged service is attached (`ShizukuConnection.privilegedAttached`), calls `ShizukuConnection.restoreAccessibility()` (`ownerRequested` true, `stopEvidenceMs` 0: not rate-limited, needs no evidence; the service re-reads the list itself and adds the service when it is not listed; if a run is going, the service runs this request after it rather than dropping it) and waits up to 10 s for `A11yBridge.connected`; still not connected, or the call failed, returns false and `MainActivity` opens Accessibility settings. With no privileged service attached it falls back to adding the service through the shell (owner-initiated), first in the list like the privileged add. The remove/pause/re-add, the restore command, `A11yRecovery` and its start in `PocketPilotApplication`, and HardwareWatch's `rebinding()` window are removed. `HardwareWatch` compares package sets (`A11yServiceList.packages`), so a reorder fires no "Accessibility service" event; a test checks it.
- Gotcha: `Settings.Secure` and `dumpsys accessibility` can disagree. Check "Enabled services" in dumpsys, not the setting, to tell whether the service is really on; writing the same string back changes nothing (no change notification), a reordered string does.
- The app-side owner-intent flag tried before (`A11yIntent`, `addIfMissing`) is gone: the app's own exit records (force-stop or update) and the system's history line for that user, matched in time and old value, decide an automatic add; nothing is kept in the app. A first version trusted the writer `android` alone, which also re-added the service after the owner turned it off with the shortcut, the Quick Settings tile or the volume keys, or after another Accessibility app was force-stopped.
- Needs an on-device check: force-stop PocketPilot, then (built-in process) wait for it to restart or (Shizuku alone) open the app; Accessibility should connect and `dumpsys settings` should show PocketPilot's re-add by `package:com.android.shell` after the system's removal; force-stop it again at once and it is added again (new evidence). Turn it off in Settings, with the Accessibility shortcut or the Quick Settings tile, or force-stop another Accessibility app while PocketPilot is off; restarting PocketPilot (not a force-stop) must leave it off. Check `A11yRestore` and `PocketPilotA11yRestore` in logcat (the evidence, the history line, why it was left off); with Accessibility connected, an attach logs only "nothing to restore". Check that the device's history times are local time and that the force-stop's exit timestamp falls within 15 s of the system's write.

### [#280](https://github.com/ehoeve786/pocketpilot/pull/280) — Accessibility rebind after a force-stop (`863af9e`)

- Superseded by the entry above (the remove/re-add and `A11yRecovery` are gone). `onboarding/A11yServiceList` (pure, unit-tested): shell commands to remove the service from `enabled_accessibility_services` (full or short form, other services keep their order) and to append it unless listed (plus `accessibility_enabled` 1); `restoreCommand` (one `settings put` of the original list plus the service, only when the service is missing afterwards); `keepPackage` for HardwareWatch.
- `onboarding/A11yRebinder` is the only writer of PocketPilot's own entry, behind one `Mutex`. A rebind records the list, runs the remove (10 s timeout), waits 1 s, runs the add (30 s timeout), then always reads the list back and runs the restore if the service is missing, whatever the exit code, timeout or exception. `rebinding()` is true during a rebind and for 2 s after; `HardwareWatch` then ignores changes for PocketPilot's own package, so no "Accessibility service off/on" trigger fires for it.
- `MainActivity.turnOnAccessibility()`: nothing is written when `A11yBridge` is connected; otherwise `A11yRebinder.turnOn()` adds the service if it is not listed and rebinds it if it is. Shell down or command failed: opens Accessibility settings.
- `onboarding/A11yRecovery`, started from `PocketPilotApplication`: from 5 s after process start, while the service is listed, when the privileged shell (`ShizukuShellRunner`, own process or Shizuku) is up and the service stays unbound for 2 s, it rebinds (re-checking `connected` and "listed" inside the mutex), waits 10 s for the connection and, if still unbound, rebinds once more. At most 2 automatic rebinds per process; the count does not reset when the shell goes away and comes back. It never adds an unlisted service. Logs under tags `A11yRecovery` and `A11yRebinder`. Needs an on-device check: force-stop, reopen, check Accessibility connects and no accessibility rule fires.

### [#279](https://github.com/ehoeve786/pocketpilot/pull/279) — Dependabot Gradle bumps #274–#278 (`ac59f3e`)

- One branch merging Dependabot's five Gradle groups: Kotlin 2.4.21 → 2.5.0 and KSP 2.3.15 → 2.3.16 (no newer AGP, stays 9.5.3), Compose BOM 2025.09.00 → 2026.12.00, androidx.core 1.15.0 → 1.20.0, Ktor 3.5.1 → 3.6.3, Hilt 2.59 → 2.61, kotlinx-serialization 1.11.0 → 1.13.0, HiddenApiBypass 6.1 → 6.2, Gradle wrapper 9.7.1 → 9.9.4 (checksum matches services.gradle.org). Both verification-metadata files regenerated as `verification-metadata.yml` does.
- libc++ prefab stays 27.0.12077973: 30.0.16248370 is built with LLVM 21 and NDK 29's `ld.lld` (LLVM 20) cannot read it ("Unknown attribute kind (102)"). `.github/dependabot.yml` ignores its major versions; bump it by hand with the NDK.
- `compileSdk` is 37.1 (`PocketPilotSdk.COMPILE` 37, `COMPILE_MINOR` 1): Compose BOM 2026.12.00, androidx.core 1.20.0 and HiddenApiBypass 6.2 require it in their AAR metadata. `targetSdk` stays 36. AGP installs platform 37.1 when it is missing.
- The MCP Kotlin SDK stays 0.15.0, which asks for Ktor 3.5.1; Gradle resolves Ktor 3.6.3 for it. SDK 0.17.0 (Ktor 3.6.1) is out but was not part of these PRs.

### [#273](https://github.com/ehoeve786/pocketpilot/pull/273) — agent review fixes (`99613af`)

- Anthropic requests mark the tools, system prompt and newest user turn for prompt caching; newly loaded tools are appended (`tools_load` goes first) so the cached prefix stays; cache writes are priced at 1.25x input and cache reads at 0.1x (`Usage.billedInputTokens`).
- A native model's system prompt holds no definitions, so it stays byte-identical. A JSON-mode model's system prompt lists every loaded tool, later ones last, so only its end grows and definitions survive history trimming, chat turns and tools called straight from the catalog. `TextBudget` cuts the stored history in batches (more than `TRIM_SLACK` = 3 messages waiting), so the history is unchanged between cuts. `ImageBudget` still runs per request, so a screenshot message changes once when it drops out of the last two (left as is: screenshots are rare).
- A failed connection (`NETWORK`) or outage (`SERVER`) is retried on the same model before falling over; a request timeout (new `TIMEOUT` code) falls over at once, and with no other model is asked again only once, so a slow reply is not billed three times. Each chat turn starts on the primary model unless every key of a `KeyRotatingProvider` primary is cooling down or refused (`available()`); the cost limit counts per turn like steps and time.
- `KeyRotatingProvider` only cools a key for rate limits, quota and refused keys, and keeps the collector's exceptions its own.
- An OpenAI-style reply whose tool calls all lack a name is a `SERVER` error, so the runner asks again; beside valid calls, nameless ones are dropped with a note.
- A failed run-store save adds one run note per streak of failures; the run goes on.
- Shared adapter helpers live in `providers-api` (`Wire`); `ModelDescriptor.contextTokens` and `maxImageEdge` are removed. Every provider uses the shared client's 180 s request timeout, since a non-streamed reply of 4096 output tokens can take over a minute.

### TODO 2: isolated uids in `device.battery_usage` (closed 2026-12-11, no code change)

Checked read-only on the phone (Android 17, stats since the 2026-12-11 charge). `ps -A` showed 8 isolated WebView renderers (`u0_i9001`…`u0_i9045`, uids 99001–99045). `dumpsys batterystats --charged` had no `UID u0i…` line, and `--checkin` `,l,pwi,uid,` had no uid in 99000–99999. Batterystats already charges isolated processes to their host app (the owner mapping ActivityManager registers), so the host's line includes them. Folding the leftover `u0iN` lines would double count. `BatteryUsage.uid()` still drops any that appear. Its comment ("the dump does not say which app each belongs to") is accurate for such a leftover line, which has no owner mapping.

### TODO 9: memory spike (closed 2026-12-11, no code change)

Read-only check on 0.1.655 (pid 3288). Baseline `dumpsys meminfo`: TOTAL RSS 230 MB, PSS 131 MB, Java heap 18 MB allocated, Code RSS 114 MB. After two rounds of the largest calls (`adb.logs` 2000 lines over 24 h at level V, `dumpsys batterystats --charged` and `--checkin`, each about 60,000 characters), `top` showed RES 176 MB and SHR 98 MB, and meminfo showed RSS 195 MB. Nothing grew.

- **Most of the 2026-12-07 spike was shared memory:** SHR rose 345 MB of RES's 379 MB, while the Java heap stayed at 41 MB. That is mostly file-backed pages (framework `.jar`/`.oat`/`.art`, `.so` and the APK) paged in. It is not app allocation. Command output can't explain it either: the privileged process caps it (`MAX_SHELL_OUTPUT` 60,000; `run()` collector 1,000,000, #253), and the tool cuts it to `maxChars` ≤ 60,000.
- **Likely cause:** the spike came from pid 30881, the process found a day later with about 17 Default/IO threads spinning on the Ktor CIO selector (TODO 11, fixed in #243). Busy threads running broad code paths fault in shared code pages, and the kernel reclaims them under memory pressure (the phone runs with about 100 MB free and 5.7 GB in swap), which fits RES dropping back within minutes. Confidence: medium. `adb.query` cannot read `/proc/<pid>/smaps`, so the per-mapping split was not checked.
- **If it comes back:** at the spike, read `dumpsys meminfo app.pocketpilot.oss` (its per-mapping rows: `.so`/`.jar`/`.oat`/`.apk mmap` against Dalvik/Native heap) and `debug.threads`. With the owner's approval, `shell.exec` `cat /proc/<pid>/smaps_rollup` gives RssFile, RssShmem and RssAnon.

### [#259](https://github.com/ehoeve786/pocketpilot/pull/259) — CI: no signed APK on Dependabot PRs (`82b6cce`)

Merged 2026-12-11. Dependabot runs get no repository secrets, so "Signed release APK" always failed on its PRs (#258: `RELEASE_KEYSTORE_BASE64 is not set`). #258 (`klauspost/compress` in `network/gonet/go`) was merged after it as `9b26363`. The `release` job now also requires `github.actor != 'dependabot[bot]'` and is skipped there (a skipped check counts as passing). A Dependabot bump gets no `pr-N` APK; the next PR's APK includes it. A run started by the owner (a pushed fix) still signs. Owner chose this over merging red or giving Dependabot the signing secrets.

### [#257](https://github.com/ehoeve786/pocketpilot/pull/257) — agent relay removed (`78d6a39`)

The owner asked to remove the AI agent relay completely ("I won't use it anymore"). Removed: the `server/relay` module (`agent.post`, `agent.read`, `RelayQueue`), `RelayTokenStore` and the Settings relay card, the `agent:relay` scope, relay bearers and relay-only OAuth grants in `McpAuth`, the relay MCP instructions, `SessionFactory.relaySession`, the **Allow relay only** consent button and `ConsentRequest.verifiedApp`. Kept: the audit redactor's `context` key (added for relay posts, harmless to keep), MCP session binding (`McpSessionBindings`, now tested with the local token against an OAuth token) and the tool list filtered by the session's scopes.

Cleanup on start: `RemovedRelayData` deletes the Keystore secrets `relay_claude_dispatcher` / `relay_grok_entry` and `relay-queue.json` (on `appScope`, IO); `AuthorizationServer` drops grants holding `agent:relay` with their tokens, and a client left with no grant (a client that also holds a phone grant keeps it; a failed save keeps the old state). Tests: `RemovedRelayDataTest`, "connections approved for the removed agent relay are dropped on start". The #241 relay questions and the relay-token-revoke on-device check are closed. The owner should remove the claude.ai "Relay" connector; it gets 401 now. The network "relay" (WireGuard, public-access setups) is unrelated and unchanged.

### [#256](https://github.com/ehoeve786/pocketpilot/pull/256) — `app.set_appop` hint for permission-backed ops (`6a8ee7f`)

For an op backed by a runtime permission (`BLUETOOTH_SCAN`, `CAMERA`, location, …) Android re-syncs the package mode from the grant, so `appops set <pkg> OP ignore` reports success and then reverts. Behaviour is unchanged; `app.set_appop` now adds a hint to revoke or grant the permission instead (`app.set_permission`), after reading the app's grant. `AppAdminArgs.permissionBehind(op)` maps an op to its permission (storage, `ADD_VOICEMAIL` and op-less permissions left out); no hint for `default` or unrequested permissions. Found during the screen-off drain analysis below (Life360 `BLUETOOTH_SCAN`). Tests in `AppAdminAndShellToolsTest`.

### [#255](https://github.com/ehoeve786/pocketpilot/pull/255) — rule shell steps save stdout apart (`9b714a4`)

The owner's rule "Restrict battery-draining apps in background" (`01M8FHYR4ERG7Q8FAKXQ2BZKG8`) failed on 2026-12-10 03:37 Z although all 5 apps were restricted: its "Run a shell command" step saved `{restrictedAppCount}` = "Exit code 0\nstdout:\n5", and its check `is not "5"` held. Reported by the Dispatcher as a #253 regression; it is not one. The engine's `shell.exec` step has saved the tool's whole reply text since #206 (2026-11-18), the rule dates from 2026-11-27, and that run is the only one recorded, so it most likely never passed. #253/#254 touched only `PrivilegedService.run()`, which rule shell steps do not use.

- `AutomationEngine.shellExec` reads the tool's structured result and saves `{into}` = stdout (trailing whitespace trimmed), `{into.exit}` and `{into.stderr}`, also when the command fails, as "Run a Termux command" and "Run an SSH command" do. A timed-out command adds "Timed out" to `{into.stderr}`. When the tool gives no structured result (Shell switch off, refused), the three are cleared and the reason goes in `{into.stderr}`, so a loop never reads an earlier pass's values. The catalog text says so.
- `saveAll` is now one engine helper shared with Native steps; `rawCall` holds the session lookup for `callTool` and `shellExec`.
- **Behaviour change:** a rule that read the "Exit code N" text from a shell step's `{into}` must use `{into.exit}`. On the owner's phone only the battery rule compared exactly; "Unknown missed caller", "Who's calling?" and the two CANLens rules use "contains" on the printed output and keep working. The generic `tool.call` step is unchanged: its `{into}` is still the tool's reply text.
- Test: "a shell command saves only what it printed, with its exit code and errors apart" (success, failure, and a refused call clearing old values).
- Reviews before push: `/simplify` (4 passes) led to the shared `saveAll`/`rawCall` and a smaller test fake; skipped making every tool step return a dictionary and adding structured fields to `tool.call` (wider than this fix). `/code-review` found stale values on a refused call and an unmarked timeout (both fixed), the missing catalog text (fixed), and the behaviour change (intended, documented here and in CHANGELOG).

### [#254](https://github.com/ehoeve786/pocketpilot/pull/254) — Settings' runtime permissions (`de1f743`)

On 0.1.644 `app.permissions` for Settings returned no runtime permissions (Uber's were fine). `dumpsys package com.android.settings` on the owner's phone is 727,488 characters, and its first "runtime permissions:" block starts 362,258 characters into the "Packages:" section, while `trimDump` and #253's `Collector` keep only the first 100,000 of that section. So this predates #253. `AppAdminParsers.Collector` now takes `keepBlock`: every block under a line reading exactly "runtime permissions:" is kept whole (within a quarter of the budget) when the section is cut, and a block the cut would split is moved after the cut instead. `PrivilegedService.dumpPackage` passes it. Tests: the Settings-like dump (CAMERA and READ_CONTACTS for User 0 survive a 400,000-character section) and a block straddling the cut.

On the phone (0.1.646, 2026-12-10): `app.permissions` for Settings lists 33 runtime permissions, where 0.1.644 listed none.

### [#253](https://github.com/ehoeve786/pocketpilot/pull/253) — battery_usage stats age, capped privileged output, Kotlin plugin pin (`9951fa5`)

Owner's picks from the 2026-12-09 docs audit (HANDOFF TODOs 7, 8, 12):

- **Alert #48 (TODO 12).** GitHub's dependency graph still listed `kotlin-gradle-plugin` 2.4.0 after #250: Gradle 9.7.1's bundled `kotlin-dsl` plugin 6.7.3 (build-logic) asks for the Kotlin it embeds. `gradle/force-patched-versions.settings.gradle.kts` now moves every `org.jetbrains.kotlin:kotlin-gradle-plugin*` request to `kotlin` from `libs.versions.toml`, read from the file so the version stays in one place (the script is applied from the root and from build-logic). AGP 9.5.3's 2.2.10 request was already resolved to 2.4.21. Checksums added. Checked: build-logic tests, full build, unit tests, lint, ktlint.
- **`device.battery_usage` (TODO 8).** Under an hour on battery since the last full charge (`BatteryUsage.FRESH_STATS_MS`), the result ends with "Note: the stats were reset N min ago, at the last full charge, so the per-app figures are unreliable this soon…". The time-on-battery read (`,l,bt,`) now runs once and feeds both the note and the CPU check. Test: "battery usage says when the stats are too new to trust" (20 min gets the note, 60 min does not).
- **Privileged output (TODO 7).** `PrivilegedService.run()` read a command's whole output with `readText()`. It now feeds lines to `AppAdminParsers.Collector`, which keeps at most `max` characters (1,000,000 by default; 200,000 for `dumpsys package` and `appops get`) and drains the rest; for `dumpsys package` it keeps the "Packages:" section exactly as `trimDump` would. Tests in `AppAdminParsersTest` compare the collector with `trimDump` on large and small dumps. On device: `app.permissions` and `app.activities` for Settings and one ordinary app should still work.
- TODO 6 (screen-off drain) could not be measured: the phone was charging with no screen-off time on battery.

### Screen-off drain analysis (2026-12-10, read-only, on 0.1.650)

Relayed by the Dispatcher at 10:48 Z. 730 mAh over 7 h 43 m screen off (≈94.6 mAh/h, baseline 65). `device.battery_usage` estimates are ≈3.9× the real drain, so use them only to rank.

- **Alignment:** the per-uid "(on battery, screen off/doze)" lines in `dumpsys batterystats --charged` follow the order of the "UID" headers; checked on the first nine (1000, 0, claude, canlens, GMS, Uber, systemui/AOD, DoorDash, Courier). `cpu=1133` bg with 5 m 20 s wakelock is **UID 1000 (Android system)**.
- **Awake time:** uptime 3 h 06 m of 7 h 43 m screen off (40%). Kernel wakelocks since charge: `PowerManagerService.WakeLocks` 2 h 12 m, `qup_uart` 1 h 17 m, `hal_bluetooth_lock` 1 h 15 m (3005 times). Bluetooth controller: scan 8 h 53 m, Rx 50 m, Tx 59 m.
- **Bluetooth scans** (`--checkin` grep `,blem,`): Life360 (10356) 8 h 53 m continuous, 51 starts, 195 results; GMS (10272) 2 h 04 m, 11978 results; uid 5025 1 h 11 m; 10130 21 m; 10500 30 m. Life360 is in standby bucket 5 (exempt) with `BLUETOOTH_SCAN: allow`. `ble_scan_always_enabled` is 0.
- **Partial wakelocks:** `com.nll.cb` PeriodicPurchaseRefreshWorker 11 m 38 s (6), Life360 SigCollector 8 m (234) + Location_MovementStrategy 1 m, Courier HeadlessJsTaskService 5 m, Samsung apps PollJobService 3 m 27 s, Thunderbird IMAP push 2 m 44 s.
- **Cached CPU screen off:** DoorDash 146, Claude 122, Courier 106, CANLens 44 (+ wifi 16, gnss 1 m 38 s).
- **Proposed fixes (not applied):** Life360 `BLUETOOTH_SCAN` app op to ignore, or drop its battery exemption; restrict DoorDash, Courier, Claude and `com.nll.cb` in background off shift; then re-measure one night.
- **Owner decisions (relayed 11:14 Z):** Life360 Bluetooth scanning off; no off-shift rule for now; no re-measure requested. Done by revoking runtime `BLUETOOTH_SCAN` ("Nearby devices"); `appops get` shows uid mode `BLUETOOTH_SCAN: ignore` (checked ≈11:18 Z). Revert by granting the permission again.
- **Lesson, `app.set_appop`:** for an op backed by a runtime permission (`BLUETOOTH_SCAN`, `CAMERA`, location, …) the package mode is re-synced from the grant, so `appops set <pkg> OP ignore` reports success and reverts to `allow`. Revoke the permission (`app.set_permission`) or set the uid mode instead. Done in [#256](https://github.com/ehoeve786/pocketpilot/pull/256) (`6a8ee7f`): `AppAdminArgs.permissionBehind(op)` maps the op to its permission (storage, `ADD_VOICEMAIL` and op-less permissions left out), and `app.set_appop` adds a revoke/grant hint after reading the app's grant; no hint for `default` or unrequested permissions. Setting the uid mode was rejected because the permission sync would reset it too. Reviews: `/simplify` removed a duplicate `OPENING_MODES` and shortened the test; `/code-review` led to the grant check, the grant hint for opening modes and the exclusions.

### [#252](https://github.com/ehoeve786/pocketpilot/pull/252) — emulator tests in CI (`b09bebb`)

Asked by the owner through the Dispatcher session on 2026-12-09. Plan approved by the owner: API 35, a fifth CI check on every PR, and the on-device list in the same PR.

- `app/src/androidTest`, run with AndroidX Test Orchestrator and `clearPackageData`, so each test starts as a fresh install. `TestDevice` holds the shell (`UiAutomation`, no root), launching, UiAutomator waits and `McpClient` (streamable HTTP to `127.0.0.1:8765` with the local token). The tests reach the app's singletons through `InstrumentationAccess`, a Hilt entry point in `app/src/main/.../di` (local token, `RuleStore`, `OnboardingStore`).
- Tests: `LaunchAndOnboardingTest` (fresh install shows setup; "Finish later" leads Home; afterwards the app opens on Home), `McpServerTest` (tool list; `device.info`, `automation.catalog`, `automation.list` answer; 401 without the token), `RulesEngineTest` (`automation.propose` → pending → Accept tapped on the Automations tab → `dumpsys battery set level` 50 then 20 fires it → run OK and in `automation.history`), `FloatingButtonTest` (Accessibility on through `settings put secure`, a `floating_button` rule's button shows over the launcher, a tap runs it, turning the rule off hides it).
- `@DeviceOnly(reason)` marks tests that need the real phone; CI passes `notAnnotation=app.pocketpilot.DeviceOnly`. None exist yet; the phone-only checks are the HANDOFF list "On-device tests (PocketPilot)", run through the PocketPilot connector ([read] any time, [screen] only when the owner is free and never while driving, [owner] by hand).
- CI job "Emulator tests" in `ci.yml`: KVM on `ubuntu-latest`, `reactivecircus/android-emulator-runner` v2.38.0 (pinned by commit), API 35 `google_apis` x86_64, the AVD and a booted snapshot cached with `actions/cache` (key `avd-35-google_apis-x86_64-v1`; bump the suffix to rebuild it). On failure it uploads the test reports and a logcat.
- New versions in `libs.versions.toml`: AndroidX Test runner 1.7.0, orchestrator 1.6.1, ext-junit 1.3.0, test-services 1.6.0, UiAutomator 2.4.1; checksums in `verification-metadata.xml`. The plan's Compose UI test was not needed: UiAutomator covers setup and overlays.
- Cloud sessions have no KVM, so these tests compile locally (`:app:assembleDebugAndroidTest`) but run only in CI.
- First on-device [read] run, 2026-12-09 on 0.1.637: all pass except the CPU pace (process just restarted; re-run later). Results are in HANDOFF.md.
- First [screen] run the same day: steps 10 and 11 pass (step 11 is #251's check: Uber → DoorDash runs one deny); a clean re-run of step 14 (Home) also passes.
- The first CI run failed three tests, fixed in the same PR: UiAutomator's default `UiAutomation` connection suppresses every other Accessibility service, so `TestDevice` sets `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` before the first `UiDevice`; proposals are on the Automations tab's "Proposals" sub-tab; `device.info` returns its JSON as `structuredContent` (the first text block is prose), read with `McpClient.callJson`. The debug build's package is `app.pocketpilot.oss.debug`. On the green run the emulator job took about 11 minutes, the tests themselves about 1.5.

### [#251](https://github.com/ehoeve786/pocketpilot/pull/251) — front app from application windows (`b270355`)

The "Uber Overlay: allow when open, deny when closed" rule left Uber Driver's bubble allowed over DoorDash (owner's screenshot, 2026-12-09 ≈11:42 local). The `app.opened`/`app.closed` triggers followed `A11yBridge.frontPackage`, which took any other app's window-state event as the front app, while the rule's `app.foreground` check reads the real application window (`frontAppPackage()`). A DoorDash popup over Uber sent "Uber closes" while Uber was still on screen, so the check said Uber was in front and re-allowed the overlay; the real switch to DoorDash then sent nothing. The run history shows "Uber Driver closes … in front: yes" at 11:40:55 and 11:42:09. Floating Buttons had the same mismatch.

Now a window-state event from any app moves the front app only to the package of the active, focused or top application window (`FrontApp.afterStateChange` in `core/common`); popups, bubbles and toasts do not. With no window list, other apps' events still name the front app, as before. Cost: one window-list read per state event from another app (it was already done for ours). Tests: `FrontAppTest` (popup over the app in front, the real switch after a popup, a bubble over another app, our overlay, our activity, no window list). On device: with Uber's bubble up over DoorDash, Uber should not "open"; switching from Uber to DoorDash should run the deny branch once.

### [#250](https://github.com/ehoeve786/pocketpilot/pull/250) — Kotlin 2.4.21, KSP 2.3.15, AGP 9.5.3 (`540326e`)

Replaces Dependabot's [#226](https://github.com/ehoeve786/pocketpilot/pull/226), which bumped Kotlin alone and failed dependency verification. Clears Dependabot alert #48 (medium, GHSA-r937-wjx7-w2jp, Kotlin build cache deserialization). `gradle/libs.versions.toml` moves AGP 9.3.2 → 9.5.3, Kotlin 2.3.0 → 2.4.21 (also the Compose compiler plugin, which follows `kotlin`) and KSP 2.3.4 → 2.3.15; `gradle/verification-metadata.xml` has the new checksums. Checked locally on the Builds environment: `checkModuleGraph :app:assembleDebug test :app:lintDebug`, `ktlintCheck` and `-p build-logic :convention:test` pass, and `buildEnvironment` resolves AGP 9.5.3, Kotlin 2.4.21 and KSP 2.3.15. On-device smoke check passed 2026-12-09 on 0.1.632: app and privileged processes start (Hilt 2.59 injection OK), MCP and Relay answer, a rule runs.

CI's "Android lint and debug APK" job failed twice on this PR with HTTP 429 from Maven Central (`repo.maven.apache.org`, also reached through the Gradle Plugin Portal's redirects) while downloading the new plugins. `settings.gradle.kts` and `build-logic/settings.gradle.kts` now resolve Maven Central through Google's mirror (`maven-central.storage-download.googleapis.com/maven2/`, repository name `MavenCentralMirror`) instead of `mavenCentral()`, listed before the Plugin Portal. `verification-metadata.xml` still checks every artifact. A new Maven Central release can take a little while to reach the mirror.
### [#249](https://github.com/ehoeve786/pocketpilot/pull/249) — Guava pin (`d3c5fd3`)

Dependabot alert #57 (high, GHSA-xxph-c9ww-hj94): AGP 9.3.2's build classpath resolved `com.google.guava:guava` 33.4.0-jre. `gradle/force-patched-versions.settings.gradle.kts` now forces 33.7.2-jre (the first fixed release) and `gradle/verification-metadata.xml` has its checksums. Build-time only; the APK bundles just `guava:listenablefuture`. Checked locally: `checkModuleGraph :app:assembleDebug test :app:lintDebug` and `ktlintCheck` pass, and `buildEnvironment` shows every Guava request resolved to 33.7.2-jre. Remaining alerts: #48 (Kotlin build cache, medium) is fixed by #250; #15, #36, #37 (logback-core via ktlint, low) were dismissed as not used.

### [#248](https://github.com/ehoeve786/pocketpilot/pull/248) — local Android builds noted (`cdce720`)

Docs only. `CLAUDE.md`, Known issues and How agents should work here now say the Builds cloud environment builds Android modules locally (`./gradlew :app:assembleDebug` passed) once `ANDROID_HOME=/opt/android-sdk` is set; other environments still build them only in CI.

### [#247](https://github.com/ehoeve786/pocketpilot/pull/247) — review follow-ups (`219bc92`)

Three of the seven larger findings left by the #245 review:

- `RuleStore.update` reuses the protected and opened rules when a change leaves the rule list as it was (a run, a variable or a stopwatch), instead of mapping every rule's credentials twice and copying every rule to compare history. Removed secrets are looked for only when rules or variables changed. Plaintext credentials in an old file are still moved out at start (`update(reuseRules = false)`). Tests in `RuleSecretsTest`.
- The front-app watch (`app.opened`/`app.closed`) runs only while an on rule uses one of those triggers; window changes were debounced, checked against the keyboard setting and sent to the engine all day.
- `core/model` `JsonArgs.kt` has `JsonObject.string/int/long/boolean`, replacing copies in `core/tools` `ToolSupport`, `server/relay`, `AutomationTools` and `SshTools`. Test: `JsonArgsTest`.

Not done, by choice:
- One shared screen-on state: `A11yBridge` gets screen on/off from `TriggerSources`' receiver, and `FloatingTexts` registers a receiver only while it waits for the screen. Merging them saves no wakeup.
- Front app from application windows only: changes what `frontPackage` reports for other apps' dialogs and toasts, and costs a window walk per state event. It needs an on-device check first, like #229. (Done since in [#251](https://github.com/ehoeve786/pocketpilot/pull/251), after the Uber overlay rule failed on the phone.)
- A policy-filtered notification source: each user needs a different view (the tools count what was withheld, `ScreenPrivacy` needs the hidden texts), so one filter would not remove the checks.
- `RuleStore` load off the main thread: `AutomationRuntime.init()` needs the store on the main thread at start, so loading elsewhere would still block it; doing it properly means making the runtime start asynchronously.

### [#246](https://github.com/ehoeve786/pocketpilot/pull/246) — flavor machinery removed (`ff0b4ff`)

The owner asked for the full flavor cleanup, since this is a personal app that only ever ships the OSS build:

- Deleted `core/model` `PolicyProfile`, `Phase`, `Flavor` and `ToolSpec.availability` (`Availability`), `FlavorModule` and `FlavorModuleTest`. `ToolRegistry(handlers)` no longer filters by flavor. `PlaceAlerts` is now bound in `AutomationModule`.
- Removed the always-true `sideload` flag and `sideloadOnly` catalog field: `RuleValidator.problems(rule)`, `checkSharedRule`, `AutomationCatalogTool()`, `AutomationProposeTool`/`AutomationUpdateTool`, `AutomationHost`, `AutomationRuntime` (`SIDELOAD_PERMISSIONS`), `TriggerSources`, the rule editor's `Sheets`, `AutomationsState`.
- Removed `shellExecAvailable`/`PLAY` checks: the shell card always shows in the Tools tab, and the shell switch alone gates rule shell steps. Settings shows "Version x" instead of "oss build · version x".
- Tests that only covered the Play profile were dropped; the rest no longer pass a profile.

### [#245](https://github.com/ehoeve786/pocketpilot/pull/245) — repo-wide cleanup (`ddc7be7`)

Small, behaviour-preserving fixes from a repo-wide /simplify review (reuse, simplification, efficiency, altitude):

- `core/common` `writeAtomically(file, text)` replaces three identical temp-file-and-atomic-move copies in `FileOAuthStore`, `FileRelayStore` and `AgentProfile`. `RuleStore` keeps its own write, which syncs to disk. Test: `AtomicFileTest`.
- `PolicyEngine` takes `Clock` like the rest of `core/policy` instead of a raw `() -> Long`.
- `HomeAssistant.available` recomputes only when the Home Assistant address or token changes, not on every rule-store change (each recompute read and decrypted the token through the Keystore twice).
- The "text on screen" watch checks, then waits a period, instead of `sample(period)`: `sample` kept a ticker waking the process every period all day, screen off included, while any text rule was on.
- `RuleStore.secretKey` uses a compiled `Regex` constant; `SettingCommands.isSet` replaces three copies of the "set and not 0" test; `A11yOverlay` uses one `Context.dp`; `DeviceInfoTool` uses `schema()`.

Larger findings from the same review are handled under "review follow-ups" above.

### [#243](https://github.com/ehoeve786/pocketpilot/pull/243) — MCP server selector spin (`f171119`)

The background CPU drain (about 1.5 cores on `DefaultDispatcher` workers) was Ktor's CIO selector loop spinning in the MCP server: `ActorSelectorManager.select` → `yield()` → re-dispatch on `Dispatchers.IO`, found with `debug.threads` and the R8 mapping, confirmed by restarting only the server (CPU 164% → idle). See HANDOFF.md TODO 11.

- `McpAuth`: an authenticated GET on `/mcp` gets 405 (`Allow: POST, DELETE`). No server-initiated messages are sent, so the optional GET stream only sat open, and a half-closed one kept the selector busy. A GET without a token still gets 401.
- `McpHttpServer.requestCount()` (authenticated requests served; a refused GET is not counted) and `restart()` (same ports).
- `SpinWatchdog` (`server/http`), run by `PocketPilotService` while `serverState` is Running, checking every 5 minutes: restarts the server engine after 10 minutes at 0.5 core or more with no automation run and no MCP request. Runs call tools through the dispatcher, not HTTP, so a restart never touches them, and the watchdog does not count during one.
- Tests: `McpSessionBindingTest`, `SpinWatchdogTest`.

[#244](https://github.com/ehoeve786/pocketpilot/pull/244) (`a945311`) simplified it: the watchdog checks every 5 minutes, counts served requests (`requestCount()`) instead of keeping a timestamp, ignores refused GETs, and follows `serverState`.

Needs an on-device check: AI clients (Claude, Grok) still connect and call tools; CPU stays low over a day. The CPU check passed 2026-12-09 (HANDOFF.md TODO 11); the relay was later removed in #257.

### [#242](https://github.com/ehoeve786/pocketpilot/pull/242) — R8 mapping artifact (`60d424c`)

`ci.yml`'s release job uploads `app/build/outputs/mapping/release/mapping.txt` as `pocketpilot-release-mapping` (90 days). Release stacks, from `debug.threads` or a crash report, show R8 names such as `m6.K` and an `r8-map-id-…`; decode them with R8's `retrace` and the mapping whose id matches. The version code is the commit count, so a rebuild of other commits can give another map id.

### [#241](https://github.com/ehoeve786/pocketpilot/pull/241) — relay review fixes (`885d220`)

Fixes from the 2026-12-08 review of [#238](https://github.com/ehoeve786/pocketpilot/pull/238):

- **Read positions per stream.** `RelayQueue` keeps a position per credential and stream (its mailbox, and each channel, as `principal#channel`). A read moves only the streams it named, so reading the mailbox no longer skips unread `bridge` messages. claude.ai allows one connector per URL, so the relay connector uses `…/mcp?relay=1` (the query is ignored by routing); tested live between Claude and Grok on 2026-12-08. A position or `since` above every seq the queue has issued (a reset queue) starts from 0 instead of skipping new messages. A waiting read wakes for any message posted after it began.
- **Only relay credentials post**, on channels too. Channel names are trimmed on read as on post.
- **Session bindings.** `McpAuth` binds an id only when a request without one opens a session, so a DELETE or a made-up id no longer adds an entry. `McpSessionBindings` keeps at most 512 entries and drops the oldest. A request with another credential's session id gets 404 (start a new session) instead of 401 (sign in again).
- **OAuth.** `replaceOlderConnections` leaves a relay-only grant and a phone grant alone when the other is approved. `ConsentRequest.verifiedApp` carries the app the callback proves, and "Allow relay only" shows only for verified Claude or Grok.
- Not changed, for the owner to decide: OAuth still drops a requested `agent:relay` scope, and both relay tokens are minted on first start.

Tests: `RelayQueueTest` (mailbox vs channel positions, reset queue, non-relay sender, trimmed channel), `McpSessionBindingTest` (404, no binding for DELETE or unknown ids, capacity), `AuthorizationServerTest` (relay and phone grants kept, `verifiedApp`).

### [#238](https://github.com/ehoeve786/pocketpilot/pull/238) — agent relay (`agent.post` / `agent.read`) (`9144cf4`)

Claude (the owner's dispatcher, Claude Code on a Claude Max subscription) and one Grok entry credential can leave messages for each other through the phone. The queue is a JSON file in app-private storage (`relay-queue.json`), the same kind of store as the OAuth records. There is no database in the app yet, and the queue is capped, so a new SQLite stack was not added.

- `agent.post` and `agent.read` require scope `agent:relay` only. The sender is the authenticated credential (`claude-dispatcher` or `grok-entry`). Each side reads its own mailbox plus named shared channels. `bridge` is the default channel. A cursor moves forward so a poll does not repeat messages. `wait_ms` waits on that request only, at most 20 seconds. Nothing is scheduled while the queue is idle. Webhook delivery is not built.
- Two bearer tokens, kept in the Keystore-backed secret store and revocable from Settings. They are accepted on the local port and on the remote port. The local phone token still does not work from outside. A Grok or Claude OAuth sign-in can be approved as "Allow relay only", which grants `agent:relay` and no phone scopes, and acts as `grok-entry` or `claude-dispatcher`.
- An MCP session is bound to the credential that opened it. A later request with a different valid token and that `Mcp-Session-Id` is rejected. The Kotlin SDK 0.15.0 builds the server when the session is initialized and reuses it for later requests.
- Kepler (GitKraken's Agentic Development Environment) is not part of this repo and is not called. Claude Code `--scope local` is stored per project directory in the user profile, so one git worktree does not receive another's MCP entry. `.mcp.json` and `.claude/settings.local.json` are gitignored so a token is not committed into a worktree.
- The first CI run failed ktlint on import order in the app module, and the release compile because the relay card was not passed into the Settings section. A second run still failed ktlint: `FileOAuthStore` was imported after the relay imports. That order is corrected. On `16e56b6`, Android lint and the release APK passed, and the unit-test job failed because `RelayTokenStoreTest` expected `authenticate` to return the token rather than the credential name. The assertion is corrected.

### [#224](https://github.com/ehoeve786/pocketpilot/pull/224) — idle battery drain (`6de465b`)

The app stays Unrestricted. Accessibility was the drain: content-change, focus, and scroll events all day, with 100 ms batching, plus key filtering on every key. A scrolling app woke the process even when no rule was reading the screen.

- Content-change events are on only while a text-on-screen rule is watching and the screen is on, or briefly around a tap, type, or screen wait. Focus and scroll events are dropped. Key filtering is on only for volume and media rules.
- Screen text and selected-tab checks search for that text instead of walking the whole window. A gesture still reads the full tree.
- Live floating text waits for the screen to turn on.
- Notification posted/removed is listened to only when a rule needs it. Named apps are the only ones read. An ongoing notification whose title and text did not change is ignored. `notify.list` still returns the full list.
- A Tailscale or WireGuard link that stays up is read at most every 3 minutes. The tunnel is unchanged.

Trade-offs, from that pull request: a text watch can notice new text up to about one check period later; an ongoing notification that updates without changing its title or text no longer retriggers; hint text that is not exposed as text or a content description is no longer seen; battery optimization stays off.

A signed release APK was published from that pull request's head for an on-device check: [release `pr-224`](https://github.com/ehoeve786/pocketpilot/releases/tag/pr-224) (`PocketPilot-597.apk`).

### [#225](https://github.com/ehoeve786/pocketpilot/pull/225) — Gradle dependency submission (`826f393`)

Added [`.github/workflows/dependency-submission.yml`](.github/workflows/dependency-submission.yml). It runs [`.github/actions/setup-build`](.github/actions/setup-build) (SDK licences, the pinned NDK and CMake), then `gradle/actions/dependency-submission`. GitHub's managed Automatic dependency submission runs `./gradlew help` without accepting the NDK licence, so configuring `:capability:shizuku` throws `LicenceNotAcceptedException` and Dependabot never sees the Gradle graph.

`main` moved forward after `826f393`: [#224](https://github.com/ehoeve786/pocketpilot/pull/224) (`6de465b`), then [#227](https://github.com/ehoeve786/pocketpilot/pull/227) (`b0e18ca`).

### [#227](https://github.com/ehoeve786/pocketpilot/pull/227) — forced transitive versions (`b0e18ca`)

Dependabot's Gradle updater edits direct dependencies only, so these transitive alerts return `dependency_not_found`. [`gradle/force-patched-versions.settings.gradle.kts`](gradle/force-patched-versions.settings.gradle.kts) forces the patched minimums. Checksums for those artifacts are in [`gradle/verification-metadata.xml`](gradle/verification-metadata.xml), including the `junit-bom` 5.13.1 `.module` file that verification rejected. These coordinates are Android Gradle Plugin, lint, bundletool, jetifier, or the emulator test host, not the app or MCP classpath.

| Package | Forced version |
|---|---|
| Netty 4.1 (`io.netty`) | 4.1.137.Final |
| Bouncy Castle (`*-jdk18on`) | 1.85 |
| `commons-lang3` | 3.18.0 |
| `httpclient` | 4.5.14 |
| `jose4j` | 0.9.6 |
| `jdom2` | 2.0.6.1 |

Left unfixed: `logback-core` 1.3.16. Only ktlint-cli uses it, via logback-classic 1.3.16. The advisories that still include 1.3.16 are patched on the 1.5 line, and classic 1.3.x cannot take core 1.5.x.

### [#229](https://github.com/ehoeve786/pocketpilot/pull/229) — overlay front-app loop (`7ef8ac6`)

`A11yBridge.onEvent` set the front package from a `TYPE_WINDOW_STATE_CHANGED` raised by PocketPilot's own overlay windows. With a rule that shows floating buttons when an app opens and hides them when it closes, that made `app.closed` / `app.opened` fire every 1–6 s while the app stayed in front (on device: ~1.1 Ah, 35% of battery, ~1.7 cores busy). Own-package state events now resolve the front app from application windows (`appPackage`). Checked on device after install: the dispatcher threads were idle and Uber Driver opened once per visit.

### [#230](https://github.com/ehoeve786/pocketpilot/pull/230) — background battery follow-ups (`e0cfd37`)

From a review of `7ef8ac6`:

- `RuleStore` saves rule and settings changes at once, but runs and global variables wait up to 2 s (`historyDelayMs`, set in `AutomationModule`) and are saved together. `flush()` runs on memory trims and when the last rule turns off. Credential values are cached by secret name, so a change no longer decrypts and re-encrypts every credential through the Keystore.
- The "text on screen" trigger searches for each wanted text (`A11yBridge.frontWindowMatches`, `findAccessibilityNodeInfosByText`) instead of walking up to 600 views each check. Hint text is now left out, as the condition already does.
- The notification-shade timer for floating buttons runs every 750 ms instead of 250 ms and stops while the screen is off; screen-on or the next window event starts it again.
- App opened/closed triggers wait until the front app has held for 400 ms (`FRONT_SETTLE_MS`), and a switch away and back inside that time sends nothing.

Needs an on-device check: floating buttons step aside when the shade is pulled down; Courier and Uber text rules still fire; app open/close rules fire once per visit, about 0.4 s later than before.

### [#231](https://github.com/ehoeve786/pocketpilot/pull/231) — battery usage cross-check (`c5d54de`)

`device.battery_usage` reads the real drain since the last charge (the `actual drain` of `dumpsys batterystats --charged`, a second read filtered to "drain") and says it beside the per-app estimates. It marks an app whose estimate is above the whole drain and warns when the estimates add up to more than 1.5 times the drain. On the owner's S23 Ultra (Android 17) the estimates summed to 32,499 mAh against 2,966 mAh drained, with PocketPilot's uid CPU time jumping by about 300,000 s in minutes while its process CPU stayed small: the per-uid accounting on that build overcounts. Isolated uids (`u0iNN`) stay left out; the comment now says so.

### [#232](https://github.com/ehoeve786/pocketpilot/pull/232) — battery usage CPU counter check (`165ec87`)

`device.battery_usage` also checks the CPU time batterystats counts for each listed uid (`l,cpu` from `--checkin`), beside the time on battery (`l,bt`) and `nproc`. Above cores × time on battery it says the figure is wrong. For an app whose CPU count is at least 300 s, it also adds up what the app's running processes use at their current pace (`top -u <uids> -o PID,ETIME,TIME+,NAME`, processes at least 60 s old, TIME+ ÷ ELAPSED × time on battery). Above 10 times that, it says the figure is likely overcounted: an app that was busy earlier and has since calmed down can trip this, so the wording says "likely". On the owner's phone: PocketPilot counted 925 s against about 46 s at its pace (flagged), and DoorDash 186 s against about 238 s (not flagged). The drain read and these checks run side by side, each within 18 s, and the list is still shown when they fail. Kernel and shared uids get only the cores × time check.

### [#233](https://github.com/ehoeve786/pocketpilot/pull/233) — remaining background wakeups (`f4176d8`)

From a review of the paths #224 and #230 left alone:

- `StatusPoll` slows down for a link that stays down: after 30 unchanged reads the wait doubles from the starting wait (1 s Tailscale, 3 s WireGuard) up to 30 s. A change or a `poke()` goes back to the short wait. `PocketPilotService` pokes both providers (`readSoon`) when the default network comes up, and `MainActivity.onResume` does when the app is opened.
- The "text on screen" watch asks `A11yBridge.screenTextMayHaveChanged` before it fetches the window in front. It skips the fetch when everything since the last check was content changing in packages no rule can fire in. A window event, or an event without a package, still makes it look.
- `Calendars` waits 1.5 s after the last calendar change before it looks up the next event, so a sync burst costs one query.
- `ACTION_BATTERY_CHANGED` is registered only while a rule has a battery level or temperature trigger (`TriggerSources.watchBattery`). Starting the watch sends a `battery.level` event without a level, which replaces a stale level in the engine and fires nothing.
- `PrivilegedMain` looks for the APK before each binder send (start, the app's process ended, each retry) and 10 s, 60 s and 5 min after, instead of every 10 s.
- A `TYPE_WINDOWS_CHANGED` event reads the front app only for added, removed, active, focused or layer changes, or when it does not say what changed.
- A floating text whose live parts all stand still (`LiveText.moving`: finished countdown, paused or unknown stopwatch) is drawn once, then the ticker waits for a stopwatch change or a text shown or hidden.
- `PrivilegedStarter` schedules no retry after a failed start while the phone has no Wi-Fi and TCP mode is off. Wi-Fi coming back and an unlock still start it.

Needs an on-device check: Tailscale login and reconnect after airplane mode; a text rule that names its apps still fires after leaving the app and coming back; a battery level rule fires on its next crossing; the privileged process exits after an update; a countdown restarts when its stopwatch does; app opened/closed rules still fire.

### [#237](https://github.com/ehoeve786/pocketpilot/pull/237) — background CPU small fixes (`cd39f27`)

From the 2026-12-08 investigation of about 1.65 cores busy on `DefaultDispatcher-worker` threads (see [HANDOFF.md](HANDOFF.md#finding-busy-default-pool-threads-2026-12-08)). Neither change is the main cause, which is still unconfirmed:

- `RuleStore.onlyHistoryChanged` treats `stopwatches` like runs and variables, so a stopwatch step waits for the 2 s write-behind instead of writing the rules file at once. Test: `RuleStoreSaveTest` "a stopwatch change waits for a flush like a variable".
- `SshLiveWindow.stop()` cancels the redraw ticker. `AndroidAutomationHost.sshExec` calls it when the SSH run is cancelled or fails with anything other than `SshFailure`; before, the ticker on `speechScope` redrew every 250 ms forever.

Needs an on-device check: a stopwatch floating text still starts, pauses and resets; an SSH rule with Live output that is stopped mid-command leaves no redraw running.

### [#240](https://github.com/ehoeve786/pocketpilot/pull/240) — relay launch crash (`d541639`)

After [#238](https://github.com/ehoeve786/pocketpilot/pull/238) the app crashed on every launch. `RelayTokenStore` saved its tokens as `relay_claude-dispatcher` and `relay_grok-entry`, but `KeystoreSecretStore` accepts only `[a-z0-9_]+`. The first `put` threw while Hilt built the store for `MainActivity` and the MCP server. The unit test's in-memory store accepted any name, so CI did not catch it.

- `secretName` maps hyphens to underscores. Nothing was ever saved under the bad names, so no migration is needed.
- A write the store refuses at startup leaves that relay credential revoked instead of throwing.
- `RelayTokenStoreTest`'s fake store now enforces the same name rule, and a new test covers a store that refuses writes.

Needs an on-device check: the app starts; Settings → Token and security shows both relay tokens.

### [#239](https://github.com/ehoeve786/pocketpilot/pull/239) — `debug.threads` (`9670bde`)

A read-only MCP tool to find what keeps the coroutine pool busy (HANDOFF.md TODO 11). The busy-thread load came back on the #237 build without the MCP `CLOSE_WAIT` sockets, and this phone gives no thread dump of the release app.

- `core/tools/.../ThreadStacksTool.kt`: samples `Thread.getAllStackTraces()` (default 8 samples, 400 ms apart), keeps threads whose name starts with `prefix` (default `DefaultDispatcher`), and groups the RUNNABLE ones by their first `frames` frames, most seen first. `all` also groups waiting threads. Only this app's process; class and method names, no screen or personal data. READ tier, `device:read`.
- Registered in `AppModule`; shown under Diagnostics in the Tools tab (`ToolsTab.toolGroup`).
- Tests: `ThreadStacksToolTest` (grouping, prefix, frame limit, quiet pool).

Needs an on-device check: `debug.threads` answers within about 5 s with the defaults, and names stacks while the load is high.

### Earlier reviews (2026-11, #143–#146, #170, #190, #192, #194)

Older than this log; what changed is in [CHANGELOG.md](CHANGELOG.md). Rules and decisions from them that still hold:

- **Auth on the routed path.** `McpAuth` must check the path routing resolves, not the raw one: `//mcp`, `/%6Dcp` and dot segments all reach `/mcp` (#143, with a test).
- **Redact before scaling.** Accessibility screenshots stay full resolution until redaction, or the black-out boxes miss (#143 reverted `14e2b2f`; about 18 MB per capture while processed).
- **`adb.query` refuses options where a service name goes** (`dumpsys --skip`, `--proto`), and `pm dump` (#143, #145).
- **Exported trigger receivers.** The Bluetooth, NFC and SMS trigger receivers must stay exported: those protected broadcasts come from system apps, which a not-exported receiver never hears (#144).
- **`automation.update` review.** A change that adds a way to run another rule (`flow.run_rule`, `flow.set_rule`, a floating text's `tap_rule`/`long_rule`), moves a sensitive step out of its If, or changes an agent rule's task or variables waits for the owner (#143, #144, #190). A run pre-approves only rules it names outright, that are on and accepted (#146).
- **Session confirmations** are dropped when an MCP session closes or after 12 hours without a call (#145, #146).
- **Decided, do not re-raise:** rules started by phone events run as the owner's own rules (#183, #184; finding 1 of the #190 review).

## Known issues

As of 2026-12-11:

- Repo setting still required: Settings → Advanced Security → Dependency graph → **Automatic dependency submission → Disabled**. Leave Dependency graph and Dependabot on. The Go dependency-graph job is separate and stays enabled. Until that Gradle toggle is off, GitHub's managed `submit-gradle` job keeps failing with `LicenceNotAcceptedException` for the NDK, even though the repo-owned workflow succeeds.
- Dependabot alerts: #57 Guava is fixed by the 33.7.2-jre pin (#249) and #48 `kotlin-gradle-plugin` by the Kotlin 2.4.21 bump (#250). #15, #36, #37 (`logback-core` 1.3.16, only on ktlint-cli's classpath; see [#227](https://github.com/ehoeve786/pocketpilot/pull/227)) were dismissed by the owner on 2026-12-09 as "vulnerable code not used".
- Remaining product work is tracked in the technical specification (Claude Doc linked from [CLAUDE.md](CLAUDE.md)), not in GitHub issues.
- Cloud sessions on the owner's **Builds** environment have the Android SDK (`/opt/android-sdk`, NDK 29), Java 17/21, Go 1.27.1 (fetched by `GOTOOLCHAIN` from `go.mod`) and gomobile/gobind, and can reach `dl.google.com`, so `./gradlew :app:assembleDebug` builds locally. `ANDROID_HOME` must be set or `:network:gonet:gomobileBind` fails with "could not locate Android SDK" (Gradle itself uses `local.properties`). The environment sets it for new sessions; in an older container run `export ANDROID_HOME=/opt/android-sdk` first. Other cloud environments cannot reach `dl.google.com`: there, Android modules build in CI only and pure Kotlin modules can be tested locally (see [CLAUDE.md](CLAUDE.md)).
- The CI checks job is named "Lint, tests, module graph" (it dropped "all flavors", left over from before [#246](https://github.com/ehoeve786/pocketpilot/pull/246), once no branch protection or ruleset was found to require it by name). It runs ktlint, unit tests and the module graph. When "Emulator tests" becomes a required check (owner decision, see HANDOFF.md Current state), note it here.
- Branches: `origin` has only `main`. The stale `ccr-577f8b98-wy3xi6` (its work reached `main` through [#220](https://github.com/ehoeve786/pocketpilot/pull/220)) and `ccr-5abe285a-ejuv0w` were deleted on GitHub 2026-12-11 with the owner's approval. Some cloud sessions cannot delete branches through their git proxy; see HANDOFF.md gotchas.
- Accessibility after a force-stop: `enabled_accessibility_services` can list PocketPilot while `dumpsys accessibility` "Enabled services" does not, and then the service is never bound. Trust dumpsys. The privileged service (`restoreAccessibility`, called by `ShizukuConnection` and the "Turn on Accessibility" button) fixes it with one reordered write of the setting it reads in the same step; an identical write does nothing. When the system removed the service from the setting on a force-stop or update, an automatic restore adds it back (and sets `accessibility_enabled` 1) only with evidence: the app passes the timestamp of its newest force-stop or update exit record, and the last line of that user's "History (enabled_accessibility_services)" in `dumpsys settings` must be by `package:android`, within 15 s of it, with an old value whose visible part (before `...`) names PocketPilot; each piece of evidence adds once. Adds put PocketPilot first so that stays visible; if the entry sits beyond the cut, only the button re-adds it. `package:android` alone is not enough (the shortcut, the Quick Settings tile, the volume keys and another app's force-stop write as `android` too). The button always adds. The built-in process runs a reorder-only restore itself about 4 s after each delivery of its binder (it has no evidence); the app checks 3 s after either binder attaches and passes its evidence. Automatic reorder writes are limited to 5 per 10 minutes in the privileged process. Samsung hides app logs, so check with dumpsys. It runs only while PocketPilot's process runs: the built-in process restarts the app after a force-stop, Shizuku alone does not (recovery waits until the app next starts).
- Shizuku, Samsung behaviour and real delivery apps are checked on the phone through PocketPilot with HANDOFF.md "On-device tests (PocketPilot)"; launch, the MCP server, rules and floating buttons also run on CI's emulator (#252).
- Optional, after installing a battery-fix build: Samsung Device care / the app's battery share over a new charge cycle (the "battery issue" count moves only after that cycle); Courier Open Runs and Uber text or tap rules; MCP with the server notification up. [#224](https://github.com/ehoeve786/pocketpilot/pull/224) also calls out a tap that waits for the screen to settle, pairing that reads the wireless-debugging code, and a countdown overlay that freezes with the screen off and catches up.

## How agents should work here

- **Claude Code subagents** (project `.claude/`, same setup as CANLens and SecureRemote): `explorer` (haiku; Read/Grep/Glob; read-only search, a summary under 200 words with `path:line`), `fixer` (sonnet; Read/Edit/Bash; the smallest patch with the module's unit tests; never commits, pushes or touches secrets; under 150 words) and `checker` (sonnet; Read/Grep/Glob/Bash; checks a diff against its callers and runs the module tests and ktlint; never edits; under 200 words). The main session plans, delegates only on the owner's word, reads the summaries and signs off on the change.
- **Test hook:** `.claude/settings.json` runs `.claude/hooks/test-after-edit.sh` after every Edit/Write (timeout 300 s). For Kotlin under `src/main` or `src/test` it runs that module's unit tests (`:<module>:test`, or `:<module>:testDebugUnitTest` for an Android module), but only where an Android SDK is present, since Gradle cannot configure this build without one. For Go under `network/gonet/go` it runs `go test ./...`. Docs, build files, `build-logic` and `androidTest` (emulator) are skipped. On a failure it prints the last 40 lines to stderr and exits 2, which shows the failure to Claude.
- Refresh recent work, key files, the repository structure, features, known issues, and conventions in that same `AGENTS.md` update, so this file still matches the tree. The same-commit rules are in [Conventions](#conventions).
- After every piece of work, also update [HANDOFF.md](HANDOFF.md): current state, what is installed on the phone and how to check it, the ordered to-do list with acceptance criteria, and open questions for the owner. Keep both files about this repo only.
- Pushes, pull requests and merges need the owner's go-ahead in the session doing the work. A request relayed from another session or agent does not count. Merge with a squash after CI is green.
- **Review before every code push** (owner's rule, 2026-12-10): run a simplification pass (Claude Code: `/simplify`), then a code review of the diff (Claude Code: `/code-review`), and fix what they find or note why not. Then push, still with the owner's go-ahead. Say what the reviews found in the push or PR summary. Docs-only pushes (`.md` files only) are exempt. Agents without those commands do the same two passes by hand.
- Read `AGENTS.md`, `CLAUDE.md`, and `README.md` before editing.
- Prefer unit tests in pure Kotlin modules (`core/automation`, `agent/runtime`, and the others named in [CLAUDE.md](CLAUDE.md)). Android modules build locally only on the Builds environment (see [Known issues](#known-issues)); otherwise leave them to CI. `go test ./...` in `network/gonet/go` runs locally.
- Dependabot does not update `gradle/verification-metadata.xml`, so its Gradle PRs fail dependency verification. Run the "Dependency verification metadata" workflow on the PR's branch (`gh workflow run verification-metadata.yml --ref <branch>`), check the diff, then commit the regenerated files (also `build-logic/gradle/verification-metadata.xml`) to the PR branch.
- For dependency graph and Dependabot work, use the repo-owned submission workflow. When the Gradle updater cannot edit a transitive coordinate, force the patched version and add verification checksums, as in [#227](https://github.com/ehoeve786/pocketpilot/pull/227).

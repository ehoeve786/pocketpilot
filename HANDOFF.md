# Handoff

For any agent or model that picks up this repo without the earlier conversations. Read [AGENTS.md](AGENTS.md) (layout, conventions, the per-PR "Recent work" log) and [CLAUDE.md](CLAUDE.md) (hard rules) first. This file is the short state-of-play and to-do list; it links to AGENTS.md instead of repeating it. The PocketPilot Bot work log below is the dated record of that assistant's changes.

**Last updated: 2026-12-25 ≈23:30 Z**, with the change that takes the pairing code out of its notification, on top of `main` at `8d1e4bf`.

Times are UTC (YYYY-MM-DD HH:MM Z). PR times are GitHub's opened and merged times. "≈" marks a time taken from a session log or relayed by the Dispatcher session rather than read from GitHub.

## PocketPilot Bot work log

Dated log of work the owner's assistant PocketPilot Bot drove through cloud agents. The same table is in [AGENTS.md](AGENTS.md#pocketpilot-bot-work-log). This log is those items. #229 and later stay in the Done table and in [AGENTS.md](AGENTS.md#recent-work).

Times in this table are Pacific Standard Time (UTC−8). The UTC instant is in parentheses. Merge times are GitHub `merged_at`. The release time is GitHub `published_at`.

| Date/time (PT) | PR or item | Summary | SHA |
|---|---|---|---|
| Nov 30, 2026, 6:02 PM PT (2026-12-01T02:02:58Z) | [Release `pr-224`](https://github.com/ehoeve786/pocketpilot/releases/tag/pr-224) | Signed release APK of [#224](https://github.com/ehoeve786/pocketpilot/pull/224)'s head, `PocketPilot-597.apk`, for an on-device check. | `44ca7ef53edd206fd1a9c1af6810937959091e58` |
| Nov 30, 2026, 7:29 PM PT (2026-12-01T03:29:25Z) | [#225](https://github.com/ehoeve786/pocketpilot/pull/225) | Repo-owned `.github/workflows/dependency-submission.yml`, replacing GitHub's managed Automatic Dependency Submission job, which fails on the NDK licence. | `826f393771b13f2fdbc47f61ff6ba8c089a018ee` |
| Nov 30, 2026, 7:29 PM PT (2026-12-01T03:29:33Z) | [#224](https://github.com/ehoeve786/pocketpilot/pull/224) | Idle battery fix. The app stays on Unrestricted battery. | `6de465bfd4eb5ddf965c42836635bfd7a9495500` |
| Nov 30, 2026, 8:07 PM PT (2026-12-01T04:07:33Z) | [#227](https://github.com/ehoeve786/pocketpilot/pull/227) | Transitive dependency pins for security alerts. `logback-core` left unfixed because ktlint pulls it in. | `b0e18ca3dd23a609e4f2dd1269f4b903d39f7803` |
| Dec 1, 2026, 9:03 AM PT (2026-12-01T17:03:50Z) | [#228](https://github.com/ehoeve786/pocketpilot/pull/228) Repository structure | Repository Structure section, a commit on the pull request, included in the squash merge `7a73542d4bbcc2327631d67d0db9a230201142e7`. | `c8fcbb1a7190b1db6a06c4ec9116d92c88e208f5` |
| Dec 1, 2026, 9:11 AM PT (2026-12-01T17:11:04Z) | [#228](https://github.com/ehoeve786/pocketpilot/pull/228) | Added `AGENTS.md`, the rule that every repo change updates `AGENTS.md`, and the Repository Structure section (commit above). | `7a73542d4bbcc2327631d67d0db9a230201142e7` |
| Dec 7, 2026, ~10:30 AM PT (≈2026-12-07T18:30:00Z) | Read-only review | Reviewed `HANDOFF.md` and open pull requests. The only open PR is [#226](https://github.com/ehoeve786/pocketpilot/pull/226) (Dependabot, Kotlin 2.3.0 to 2.4.21). CI is red: `gradle/verification-metadata.xml` has no Kotlin Compose plugin 2.4.21 entries, and the signed-release job reports `RELEASE_KEYSTORE_BASE64` is not set, so Dependabot runs cannot read the release keystore secret. The branch is behind `main` (its base is still `6de465b`). Keep on HOLD. `main` at `077741c` had lint, the debug APK, and dependency submission succeeding; the signed release job was skipped on the push. GitHub-managed Automatic Dependency Submission is still enabled; its latest runs failed (newest 2026-12-01T03:29:35Z). No code changed. | — |

## PocketPilot

PocketPilot is an Android app (`app.pocketpilot.oss`) that serves an MCP server for the phone it runs on. It also runs automations ("rules") and an on-phone agent. The owner's phone is a Samsung S23 Ultra (SM-S918W) on Android 17 (SDK 37).

### Done

The full write-up of each change is in [AGENTS.md → Recent work](AGENTS.md#recent-work).

| PR | Commit | Opened → merged | What and why |
|---|---|---|---|
| [#229](https://github.com/ehoeve786/pocketpilot/pull/229) | `7ef8ac6` | 2026-12-04 13:40 Z → 13:48 Z | **Uber automation loop.** PocketPilot was the phone's top battery drain: about 35% of the battery (about 1.1 Ah) and about 1.7 cores busy. A rule showed floating buttons when Uber Driver opened and hid them when it closed. The overlay's own `TYPE_WINDOW_STATE_CHANGED` was taken as a new front app. That made Uber "close", the rule hid the overlay, Uber "opened" again, and the loop ran every 1–6 s. Now `A11yBridge` resolves the front app from application windows when the event comes from our own package. Owner reported the drain ≈2026-12-04 13:36 Z. Verified on device: threads idle. |
| [#230](https://github.com/ehoeve786/pocketpilot/pull/230) | `e0cfd37` | 2026-12-04 17:20 Z → 17:33 Z | **Background follow-ups.** `RuleStore` saves runs and variables with a 2 s write-behind, adds `flush()`, and caches credentials by name. This also fixed a stale view after a change to only a credential's value. "Text on screen" uses `findAccessibilityNodeInfosByText` instead of a 600-node walk. The shade check runs every 750 ms instead of 250 ms and stops with the screen off. App open and close triggers debounce for 400 ms. |
| [#231](https://github.com/ehoeve786/pocketpilot/pull/231) | `c5d54de` | 2026-12-05 20:40 Z → 20:48 Z | **`device.battery_usage` vs the real drain.** It reads `actual drain` from `dumpsys batterystats --charged`, marks an app above the whole drain, and warns when the estimates add up to more than 1.5× the drain. |
| [#232](https://github.com/ehoeve786/pocketpilot/pull/232) | `165ec87` | 2026-12-05 22:29 Z → 22:43 Z | **`device.battery_usage` CPU counter check.** It flags a listed uid whose counted CPU is impossible or likely overcounted. See the design below. |
| [#233](https://github.com/ehoeve786/pocketpilot/pull/233) | `f4176d8` | 2026-12-06 21:52 Z → 22:00 Z | **Remaining background wakeups.** It adds status-poll backoff, a cheaper text-on-screen pre-check, a calendar debounce, an on-demand battery receiver, and fewer APK checks and retries in the privileged process. |
| [#237](https://github.com/ehoeve786/pocketpilot/pull/237) | `cd39f27` | 2026-12-08 15:48 Z → 15:59 Z | **Small background fixes.** Stopwatch changes wait for the 2 s write-behind. An SSH Live output window stops redrawing when its step is stopped or fails. Not the cause of the busy-thread drain; see the finding below. |
| [#238](https://github.com/ehoeve786/pocketpilot/pull/238) | `9144cf4` | → 2026-12-08 20:19 Z | **Agent relay.** `agent.post` / `agent.read` for the `claude-dispatcher` and `grok-entry` credentials, and MCP sessions bound to the credential that opened them. Open review findings are listed under Current state. |
| [#240](https://github.com/ehoeve786/pocketpilot/pull/240) | `d541639` | 2026-12-08 20:32 Z → 20:39 Z | **Relay launch crash.** Relay token secret names are valid for the Keystore store; a refused write leaves the relay off. |
| [#239](https://github.com/ehoeve786/pocketpilot/pull/239) | `9670bde` | 2026-12-08 19:58 Z → 20:45 Z | **`debug.threads`.** Read-only MCP tool that samples PocketPilot's own busy threads (TODO 11). |
| [#241](https://github.com/ehoeve786/pocketpilot/pull/241) | `885d220` | 2026-12-08 20:38 Z → 20:51 Z | **Relay review fixes.** Per-stream read positions, stale positions after a reset start over, session bindings only on initialize, 404 on a credential mismatch, relay and phone grants kept apart. |
| [#242](https://github.com/ehoeve786/pocketpilot/pull/242) | `60d424c` | 2026-12-08 20:56 Z → 21:02 Z | **R8 mapping artifact.** CI uploads `mapping.txt` with the release APK, so release stacks can be decoded. |
| [#243](https://github.com/ehoeve786/pocketpilot/pull/243) | `f171119` | 2026-12-08 23:00 Z → 23:08 Z | **MCP server selector spin (the background drain).** GET `/mcp` gets 405; `SpinWatchdog` restarts the server engine after 10 busy minutes with no request and no automation run. |
| [#244](https://github.com/ehoeve786/pocketpilot/pull/244) | `a945311` | 2026-12-09 00:06 Z → 00:14 Z | **Watchdog cleanup.** 5-minute checks, a served-request counter, refused GETs not counted, follows the server state. |
| [#245](https://github.com/ehoeve786/pocketpilot/pull/245) | `ddc7be7` | 2026-12-09 02:15 Z → 02:23 Z | **Repo-wide cleanup.** Shared `writeAtomically`, text-on-screen watch without a ticker, Home Assistant token read only on change, small dedups. |
| [#246](https://github.com/ehoeve786/pocketpilot/pull/246) | `ff0b4ff` | 2026-12-09 02:19 Z → 02:32 Z | **Flavor machinery removed.** `PolicyProfile`, `Flavor`, `Phase`, `Availability`, `FlavorModule` and the `sideload` flag deleted; Settings shows only the version. |
| [#247](https://github.com/ehoeve786/pocketpilot/pull/247) | `219bc92` | 2026-12-09 03:48 Z → 03:56 Z | **Review follow-ups.** Cheaper `RuleStore.update`, front-app watch only while an app open/close rule is on, shared JSON argument readers. |
| [#248](https://github.com/ehoeve786/pocketpilot/pull/248) | `cdce720` | 2026-12-09 11:28 Z → 11:38 Z | **Local Android builds noted.** Docs only: the Builds environment builds Android modules locally once `ANDROID_HOME=/opt/android-sdk` is set. |
| [#249](https://github.com/ehoeve786/pocketpilot/pull/249) | `d3c5fd3` | 2026-12-09 11:48 Z → 11:59 Z | **Guava pin.** Build classpath Guava forced to 33.7.2-jre (Dependabot #57, high); build-time only. |
| [#250](https://github.com/ehoeve786/pocketpilot/pull/250) | `540326e` | 2026-12-09 11:55 Z → 12:59 Z | **Kotlin 2.4.21, KSP 2.3.15, AGP 9.5.3** (Dependabot #48, replaces #226), and Maven Central read through Google's mirror after CI hit HTTP 429. Hilt stays 2.59. On the phone as 0.1.632, smoke check passed. |
| [#251](https://github.com/ehoeve786/pocketpilot/pull/251) | `b270355` | 2026-12-09 18:51 Z → 18:58 Z | **Front app from application windows.** App open/close triggers ignore other apps' popups and bubbles, so the Uber Overlay rule denies Uber's bubble when DoorDash comes to the front. On the phone as 0.1.635; on-device check pending. |
| [#252](https://github.com/ehoeve786/pocketpilot/pull/252) | `b09bebb` | 2026-12-09 20:38 Z → 21:03 Z | **Emulator tests in CI.** `app/src/androidTest` on an API 35 emulator (launch and setup, MCP server, a rule proposed, accepted and fired, a floating button); fifth CI check "Emulator tests"; the "On-device tests (PocketPilot)" list for the rest. Test-only; nothing to install. |
| [#253](https://github.com/ehoeve786/pocketpilot/pull/253) | `9951fa5` | 2026-12-10 00:07 Z → 00:18 Z | **Audit picks.** `device.battery_usage` notes stats under an hour old; the privileged process caps command output while reading it; the Kotlin Gradle plugin follows the catalog everywhere (alert #48). Installed 2026-12-10 ≈00:30 Z: battery note, Uber permissions and activities, Settings activities pass; Settings runtime permissions came back empty (an older limit, fixed in #254). |
| [#254](https://github.com/ehoeve786/pocketpilot/pull/254) | `de1f743` | 2026-12-10 00:33 Z → 00:43 Z | **Settings' runtime permissions.** The capped `dumpsys package` read keeps "runtime permissions:" blocks whole even 360,000 characters into the Packages section. Installed 2026-12-10 ≈00:55 Z as 0.1.646: `app.permissions` for Settings lists 33 runtime permissions (was none); Uber's still read fully. |
| [#255](https://github.com/ehoeve786/pocketpilot/pull/255) | `9b714a4` | 2026-12-10 04:02 Z → 04:09 Z | **Rule shell steps save stdout apart.** `{into}` = what the command printed, with `{into.exit}` and `{into.stderr}`; fixes the battery rule's false "Battery rule failed". First PR under the review-before-push rule. APK 0.1.650 sent; check the battery rule's next run after install. |
| [#256](https://github.com/ehoeve786/pocketpilot/pull/256) | `6a8ee7f` | 2026-12-10 11:24 Z → 11:31 Z | **`app.set_appop` hint for permission-backed ops.** Behaviour unchanged; the result says when Android will sync the op back from its runtime permission (revoke if granted, grant if denied). Follows the Life360 `BLUETOOTH_SCAN` case. Release APK 0.1.653 (`pr-256`), not sent yet. |
| [#257](https://github.com/ehoeve786/pocketpilot/pull/257) | `78d6a39` | 2026-12-10 17:44 Z → 17:54 Z | **Agent relay removed.** At the owner's request: `server/relay` (`agent.post`, `agent.read`), relay tokens, the `agent:relay` scope and relay-only grants are gone; `RemovedRelayData` deletes the old relay secrets and queue file on start. On the phone as 0.1.655. Details in AGENTS.md. |
| [#259](https://github.com/ehoeve786/pocketpilot/pull/259) | `82b6cce` | → 2026-12-11 | **CI: no signed APK on Dependabot PRs.** The release job is skipped for `dependabot[bot]`, which gets no secrets. CI only. |
| [#258](https://github.com/ehoeve786/pocketpilot/pull/258) | `9b26363` | → 2026-12-11 | **Dependabot: `klauspost/compress`** in `network/gonet/go`. Not on the phone yet. |
| [#260](https://github.com/ehoeve786/pocketpilot/pull/260) | `2931357` | 2026-12-24 16:27 Z → 16:38 Z | **Faster `app.launch`.** Looks up one app by package instead of listing all. |
| [#261](https://github.com/ehoeve786/pocketpilot/pull/261) | `29123f0` | 2026-12-24 17:12 Z → 17:25 Z | **Review: rule engine.** Shell placeholders are quoted by default; a "stopped" outcome. |
| [#262](https://github.com/ehoeve786/pocketpilot/pull/262) | `a41f953` | 2026-12-24 17:16 Z → 17:35 Z | **Review: build and CI.** Left `main` red on missing checksums until #272. |
| [#263](https://github.com/ehoeve786/pocketpilot/pull/263) | `5779877` | 2026-12-24 17:25 Z → 17:35 Z | **Review: privileged process and Shizuku.** |
| [#264](https://github.com/ehoeve786/pocketpilot/pull/264) | `55503d8` | 2026-12-24 17:30 Z → 18:01 Z | **Review: screen reading and capabilities.** |
| [#265](https://github.com/ehoeve786/pocketpilot/pull/265) | `3c4da92` | 2026-12-24 17:35 Z → 18:01 Z | **Review: tools, policy, audit.** |
| [#266](https://github.com/ehoeve786/pocketpilot/pull/266), [#267](https://github.com/ehoeve786/pocketpilot/pull/267), [#268](https://github.com/ehoeve786/pocketpilot/pull/268), [#269](https://github.com/ehoeve786/pocketpilot/pull/269) | `a35d684`, `b2727f4`, `e2f6686`, `e9581a2` | 2026-12-24 17:36 Z → 18:40 Z | **Dependabot.** `x/net`, `tailscale.com`, `x/crypto` in `network/gonet/go`, and GitHub Actions. |
| [#270](https://github.com/ehoeve786/pocketpilot/pull/270) | `d27e20c` | 2026-12-24 17:52 Z → 18:15 Z | **Review: network proxy, OAuth server, SSH client.** |
| [#271](https://github.com/ehoeve786/pocketpilot/pull/271) | `63ff97a` | 2026-12-24 17:52 Z → 18:02 Z | **Review: app.** Services, triggers, recomposition, TTS. |
| [#272](https://github.com/ehoeve786/pocketpilot/pull/272) | `e4f90b3` | 2026-12-24 17:53 Z → 18:01 Z | **Build-logic checksums.** Fixes `main` after #262. |
| [#273](https://github.com/ehoeve786/pocketpilot/pull/273) | `99613af` | 2026-12-24 17:56 Z → 18:14 Z | **Review: agent.** Prompt caching, retries, key cooldowns. |
| [#279](https://github.com/ehoeve786/pocketpilot/pull/279) | `ac59f3e` | 2026-12-24 19:30 Z → 19:41 Z | **Gradle bumps** (Dependabot #274–#278): Kotlin 2.5.0, compileSdk 37.1, MCP SDK 0.17. |
| [#280](https://github.com/ehoeve786/pocketpilot/pull/280), [#281](https://github.com/ehoeve786/pocketpilot/pull/281), [#282](https://github.com/ehoeve786/pocketpilot/pull/282) | `863af9e`, `87285b8`, `96c19e3` | 2026-12-24 20:18 Z → 21:42 Z | **Accessibility after a force-stop,** first attempts; not enough on the owner's phone, see #283. |
| [#283](https://github.com/ehoeve786/pocketpilot/pull/283) | `63e7127` | 2026-12-24 22:40 Z → 22:47 Z | **Accessibility re-added after a force-stop** when the exit record and settings history show the system removed it. |
| [#284](https://github.com/ehoeve786/pocketpilot/pull/284) | `e3fdd4a` | 2026-12-24 22:56 Z → 23:02 Z | **Samsung's history cut** at 100 characters without "..." counts as cut. |
| [#285](https://github.com/ehoeve786/pocketpilot/pull/285) | `5cbafed` | 2026-12-24 23:25 Z → 23:32 Z | **Service notifications** start with their real text (were stuck on "Stopped" or without the rule count). |
| [#287](https://github.com/ehoeve786/pocketpilot/pull/287) | `2dbc5d2` | 2026-12-25 21:26 Z → 21:33 Z | **Google Gemini can connect** as a custom app. |
| [#288](https://github.com/ehoeve786/pocketpilot/pull/288) | `4abf2c7` | 2026-12-25 22:05 Z → 22:12 Z | **Approving a client again replaces** its earlier permissions. |
| [#289](https://github.com/ehoeve786/pocketpilot/pull/289) | `d81d5c1` | 2026-12-25 22:30 Z → 22:38 Z | **"Disconnect everything" with full storage** closes the networks first; ended access stays ended. |
| [#290](https://github.com/ehoeve786/pocketpilot/pull/290) | `8d1e4bf` | 2026-12-25 23:03 Z → 23:09 Z | **Pairing code no longer covers the browser.** Notification with "Copy code"; approval opens after the code. |
| This change | – | 2026-12-25 | **Pairing code left out of the notification.** Names the app and its site instead; at most 4 pop up a minute. |

Closed TODOs: **TODO 1** (Kotlin bump, done in #250 2026-12-09 12:59 Z; Hilt stayed 2.59); **TODO 7**, **TODO 8** and **TODO 12** (capped privileged output, battery stats age, Kotlin plugin pin; all in #253 2026-12-10 00:18 Z); **TODO 10** (agent relay, added in #238/#240/#241, live 2026-12-08 21:05 Z, **removed in #257** 2026-12-10 17:54 Z); TODO 11 (MCP selector spin, passed 2026-12-09).

Earlier battery work, #224 (idle drain, 2026-12-01 01:58 Z → 03:29 Z), and the dependency work, #225 (2026-12-01 02:49 Z → 03:29 Z) and #227 (2026-12-01 03:50 Z → 04:07 Z), are also in AGENTS.md. Pacific times and merge SHAs for PocketPilot Bot are in the work log above. `HANDOFF.md` itself was first pushed to `main` on 2026-12-07 14:48 Z (`0f4b45d`).

### Current state

- **On the phone (2026-12-25):** 688 (#285) installed 2026-12-24 ≈23:33 Z and confirmed. 692 (#290) was sent on 2026-12-25; it is not confirmed as installed.
- **Confirmed by the owner on 2026-12-24:** Accessibility came back 4 s after a force-stop without opening PocketPilot (686, #283); both service notifications show the right text (688, #285).
- **Checks after the review fixes (2026-12-24):**
  - Pass: CANLens start/stop on the hotspot, quick toggles of "Pause all automations", shell step timeout, coming back after a force-stop, SSH host-key fingerprints. Partly: `device.battery_usage` (per-app CPU needs more drain).
  - Skipped: turning automations on from the background; there is no way to do that.
  - Open: Uber unassign time (should be about 1 s), Courier extend/start and Uber accept, "Who's calling?" and unknown missed caller, pausing while a rule speaks, place rules after Location off and on, overlays hidden during an approval, SSH live window after the screen was off, a wrong wireless debugging code, public access turning itself off when idle, a banking app's notification action.
- **Not tried on the phone yet:** connecting Gemini (#287), approving with fewer permissions (#288), "Disconnect everything" with full storage (#289, simulated in tests only), the new pairing (#290 and this change).
- **Gemini, open:** its app may refuse some of PocketPilot's tool schemas, as Agent mode saw before `GeminiSchema`. Check with a real prompt first. The callback format comes from other projects, not from Google's guide.
- **Battery rule false failure (2026-12-10):** fixed in [#255](https://github.com/ehoeve786/pocketpilot/pull/255) (`9b714a4`). **Passed on 0.1.650:** run `01M9FQ9HJXYAT1A360N0NZXYKS` (trigger "Phone started", 03:16) saved `restrictedAppCount="5"`, `.exit="0"`, `.stderr=""`, passed on the first loop and sent no notification (relayed by the Dispatcher 2026-12-10 10:48 Z).
- `main` is green in CI. **On the phone on 2026-12-10: 0.1.655** (release APK of #257, relay removed, `main` at `78d6a39`), installed ≈2026-12-10 18:00 Z (0.1.653 of #256 before it). The [read] and some [screen] steps of "On-device tests (PocketPilot)" were run on 0.1.637 (#252) on 2026-12-09 ≈21:05–21:10 Z (see Results there). Steps 12, 13, 16, 18 and the step 7 re-check passed on 0.1.655 on 2026-12-11 (results under each step). Still open: step 17 (needs a battery crossing) and the "Pending checks from earlier PRs" not covered by those steps.
- **Emulator tests → required check (owner decision, relayed 2026-12-10 18:10 Z):** make "Emulator tests" a required status check on `main` once it has been green for 7 days without flakes. Counting from #252's merge (2026-12-09): every run since is green (cancelled runs were superseded pushes). Due **2026-12-16**; re-check the runs then and change the branch protection only with the owner's OK.
- **Install history:** 0.1.605 (#233, confirmed 2026-12-07) → #237 build ≈2026-12-08 16:15 Z → #240 ≈20:42 Z → #243 (`f171119`) ≈23:12 Z → 0.1.632 (#250) ≈2026-12-09 13:50 Z, smoke check passed → 0.1.635 (#251) ≈19:05 Z → 0.1.637 (#252) → 0.1.646 (#254) ≈2026-12-10 00:55 Z → 0.1.650 (#255) → 0.1.653 (#256) → 0.1.655 (#257) ≈18:00 Z. Pids for some are in the git history of this file.
- Dependabot's [#226](https://github.com/ehoeve786/pocketpilot/pull/226) was closed 2026-12-09, replaced by [#250](https://github.com/ehoeve786/pocketpilot/pull/250) (TODO 1).
- **Agent relay removed** in [#257](https://github.com/ehoeve786/pocketpilot/pull/257) (`78d6a39`, merged 2026-12-10 17:54 Z) at the owner's request; on the phone since 0.1.655. **Owner:** remove the claude.ai "Relay" connector if it is still listed. History: Agent relay (reference) below.
- The agent relay was added in #238/#240/#241 (2026-12-08) and removed in #257; see the Done table.
- The review follow-ups are merged in [#247](https://github.com/ehoeve786/pocketpilot/pull/247) (`219bc92`); the four findings left by choice are listed with reasons in AGENTS.md.
- **Local Android builds (2026-12-09):** this session's Builds environment builds `:app:assembleDebug` locally once `ANDROID_HOME=/opt/android-sdk` is set; see [AGENTS.md → Known issues](AGENTS.md#known-issues).
- **Kotlin 2.4.21 (2026-12-09):** merged in [#250](https://github.com/ehoeve786/pocketpilot/pull/250) (`540326e`) with KSP 2.3.15 and AGP 9.5.3; Dependabot alert #48 was still open on 2026-12-09 ≈23:45 Z after the merge (see TODO 12). Smoke check passed on 0.1.632.
- **Dependabot (2026-12-09):** #57 Guava (high) fixed by [#249](https://github.com/ehoeve786/pocketpilot/pull/249) (`d3c5fd3`); #48 Kotlin (medium) fixed by [#250](https://github.com/ehoeve786/pocketpilot/pull/250) (`540326e`); #15, #36, #37 logback via ktlint (low) dismissed by the owner as "vulnerable code not used".
- **Front-app fix (2026-12-09):** merged in [#251](https://github.com/ehoeve786/pocketpilot/pull/251) (`b270355`) and installed as 0.1.635; the on-device check is listed under On the phone. Cause and change: AGENTS.md Recent work.
- **Emulator tests (2026-12-09):** merged in [#252](https://github.com/ehoeve786/pocketpilot/pull/252) (`b09bebb`); all seven pass on CI's API 35 emulator. The phone-only list "On-device tests (PocketPilot)" was run on 0.1.637 on 2026-12-09 (steps 1–11, 14, 15 pass; see Results); the [owner] steps followed on 0.1.655 (see the line above).
- Earlier PRs' on-device checks (#230, #232, #233, #237) are in "On-device tests (PocketPilot)" → "Pending checks from earlier PRs".

### `device.battery_usage` design

The code is `BatteryUsageTool` and `BatteryUsage` in `core/tools/src/main/kotlin/app/pocketpilot/core/tools/AdbTools.kt`, and the tests are in `core/tools/src/test/.../AppAdminAndShellToolsTest.kt`. Every read goes through `SystemReader`, which uses the Shizuku or privileged process. Only commands that `AdbQuery.allowed` accepts can run.

1. **Estimates.** `dumpsys batterystats --charged` filtered to `uid` gives the "UID u0aNNN: <mAh>" lines, highest first. `cmd package list packages -U` maps uids to package names. Shared system uids get fixed names. Isolated uids (`u0iNN`) are skipped; see TODO 2.
2. **Real drain.** A second read filtered to `drain` gives `actual drain: X` (older builds give a range `X-Y`, and the middle is used). If an app's mAh is above the drain, it gets ", more than the whole drain, so not plausible". If the sum is above 1.5× the drain, a warning line is added.
3. **CPU counters** (#232):
   - From `dumpsys batterystats --charged --checkin`, it reads `9,<uid>,l,cpu,<userMs>,<sysMs>,…` (per-uid CPU) and `9,0,l,bt,<startCount>,<batteryRealtimeMs>,…` (time on battery). Cores come from `nproc`.
   - **Impossible:** counted CPU is more than cores × time on battery, which applies to any uid.
   - **Likely overcounted:** for app uids only. The count must be at least 300 s and more than 10× the "pace" of the app's running processes. The pace is the sum of TIME+ ÷ ELAPSED × time on battery, over processes at least 60 s old, from `top -b -n 1 -u <uid,…> -o PID,ETIME,TIME+,NAME`. An app that was busy earlier and has calmed down can trip this, so the wording says "likely".
4. Steps 2 and 3 run in parallel, each wrapped in `optional {}` with an 18 s budget. If they fail, the plain list is still returned. The tool timeout is 65 s, and the first stats read can take up to 45 s.

### Finding: broken per-uid CPU counters on the owner's phone (Samsung, Android 17)

Found ≈2026-12-05 20:00 Z, while building #231. The evidence that this is a platform accounting bug, not a PocketPilot bug:

- Battery estimates added up to **32,499 mAh against 2,966 mAh actually drained**. PocketPilot's uid alone was listed at tens of thousands of mAh.
- PocketPilot's uid CPU counter (`l,cpu`) **jumped by about 300,000 s (about 83 h) within minutes**, and **did not reset at a full charge**.
- At ≈2026-12-05 22:26 Z, about 21 min after a reset:
  - uid 10285 `l,cpu` was 321,103 + 604,492 ms (about 925 s).
  - The `l,pr` "app.pocketpilot.oss" line was about 1,104 s, with 2 starts.
  - The live process (`top`) had **TIME+ 0:14 over 6 min elapsed**, with all 62 threads sleeping.
  - Both batterystats figures were about 70–150× what the process really used.
- PocketPilot can't be inflating the counter itself:
  - Its privileged processes run as the shell uid (2000): `pocketpilot_privileged` showed 160 + 100 ms.
  - It has no isolated or app-zygote processes.
- Other apps looked consistent. DoorDash counted 186 s against about 238 s at its current pace.

So read per-app mAh on this phone with care. Compare apps with each other, and confirm a suspect app with `top` or `dumpsys cpuinfo`. An optional Samsung bug report is in TODO 5.

**Update 2026-12-11 (TODO 5, read-only, 0.1.655):** the counters are accurate now. Two `--checkin` `l,cpu` + `top` pairs, taken 4 min 20 s apart (259 s on battery), grew by the same amount:

| uid | `l,cpu` delta | TIME+ delta |
|---|---|---|
| PocketPilot (10285) | 8.38 s | 8.40 s |
| DoorDash (10552) | 15.44 s | 15.43 s |
| Discord (10498) | 4.35 s | 4.36 s |
| Claude (10520) | 0 | 0 |

They also reset at the 2026-12-11 full charge: PocketPilot read 17.0 s after 9.8 min on battery, against 17.7 s at its pace. The 2026-12-05 jump could not be reproduced, so no Samsung report was filed. If it comes back, repeat the same pair and record the jump's size and time.

### Finding: busy Default-pool threads (2026-12-08)

Reported on build 605: PocketPilot was the top battery user (36% since charge) at about 1.2 cores all the time.

- Measured ≈2026-12-08 15:30 Z with `adb.query`: pid 30881 had 2,259 CPU-minutes over 29 h of uptime and used 149 s of CPU in 90 s (≈1.65 cores). `top -H` showed about 17 `DefaultDispatcher-worker` threads at about 125 min each, and high system-wide sys%. That is more threads than the 8-worker Default pool, so the IO part of the shared pool was busy too.
- Ruled out on device: the privileged process and Shizuku were idle (no uiautomator or shell work). No rule run was in progress, and recent runs (Courier's Open Runs loop included) ended when their app left the front. The owner's rules were not changed.
- Ruled out by a code audit: the text-on-screen watch, app open/close debounce, log watch, Home Assistant, Tailscale and WireGuard polling, floating-text ticker, `flow.wait_until`, `RuleStore` write-behind, notification listener, Accessibility and shade checks, and the sensor, media and calendar watchers all wait properly.
- Main suspect, not confirmed: the Ktor CIO MCP server (`server/http/.../McpHttpServer.kt`, MCP SDK 0.15.0, Ktor 3.5.1). `netstat -tn` showed two server sockets on 8766 in `CLOSE_WAIT` (the client hung up, PocketPilot never closed its side) that persisted across reads. Our code has no session cap or idle reaping.
- After the owner restarted the app, it idled at about 3.5% with no `CLOSE_WAIT` sockets. The restart reset the whole process, so this does not separate the MCP server from other built-up state.
- **The load came back without `CLOSE_WAIT` sockets.** On the #237 build (installed ≈16:15 Z, pid 11312), at 19:55 Z the app had 224.7 CPU-minutes in 3 h 46 min (≈1 core on average, ≈1.5 then), on the same ~16 `DefaultDispatcher` threads. Port 8766 had only live connections and one `TIME_WAIT`. That reading wrongly ruled out the MCP server (see below).
- **Cause, confirmed 2026-12-08 ≈22:45 Z.** On `main` at `885d220` (pid 7162) the load was back at 164% after about 1.5 h. `debug.threads`, decoded with the #242 mapping, showed only Ktor's selector loop running: `ActorSelectorManager.select` / `.process` → `yield()` → `LimitedDispatcher.dispatchYield` on `Dispatchers.IO`. The loop never blocked in `select`; each pass yielded and was re-dispatched to another IO worker, which is why the load spread evenly over ~16 threads. `top -H`: each thread 7–14%, about 9.5 CPU-min each. Two `CLOSE_WAIT` sockets on 8766 again. The only `ActorSelectorManager` in the app is the CIO server engine (HTTP clients use OkHttp).
- **Test:** the owner stopped and started only the MCP server (pid unchanged). CPU went from 164% to about 13% while answering, every pool thread then idle at 0.0%, no `CLOSE_WAIT`.
- **Likely mechanism (not proven):** a client's optional GET stream on `/mcp` was left half-closed. PocketPilot never writes on it (no server-initiated messages), so it never noticed, and the selector kept reporting the socket ready. The fix (TODO 11) refuses that stream and adds a watchdog for any other trigger. The earlier 19:55 Z reading without `CLOSE_WAIT` means the spin can outlive the socket state seen in `netstat`.

### Shizuku and the privileged process

All of this is in `capability/shizuku/src/main/kotlin/app/pocketpilot/capability/shizuku/`:

- **`PrivilegedService`**: the AIDL service (`IPocketPilotPrivileged`) that runs as the **shell user**.
  - Every method runs one fixed argv with no shell, and checks its inputs first.
  - `runReadOnly` runs only what `AdbQuery` (in `capability/api/.../shell/AdbQuery.kt`) allows. It takes a single substring filter and caps output at 60,000 characters.
  - `runShell` backs `shell.exec`. It is off by default, and the owner confirms every command.
- The service is hosted in one of two ways:
  1. **PocketPilot's own privileged process**, which is preferred:
     - `PrivilegedStarter` pairs once with wireless debugging (SPAKE2 in `libpocketpilot_adb`, built with CMake against BoringSSL). The adb client lives in `adb/`.
     - It then launches `PrivilegedMain` through adb as `app_process` with the APK on the class path, and restarts it on app start, when Wi-Fi returns, and with backoff after a failure.
     - An optional TCP mode keeps adb listening until the next reboot, on every interface: any device on the same network can ask to connect, and the phone still has to allow its key.
     - After a start it sets `adb_allowed_connection_time` to 0, which turns off the 7-day expiry for every paired adb key, not only PocketPilot's. It is not restored, because the process can run longer than a week without a new adb connection and the next start would then need pairing again.
     - About 1 s after the app's process dies, `PrivilegedMain` brings it back on purpose, to keep automation rules running after a low-memory kill; so a manual force-stop does not stick while the privileged process runs.
     - `PrivilegedMain` hands its binder to the app through `PrivilegedBinderProvider`. The caller must hold INTERACT_ACROSS_USERS_FULL (shell or root only) and present `PrivilegedToken`.
     - It exits when the APK is updated or removed.
  2. **A Shizuku user service.** Shizuku restarts it when `PrivilegedService.VERSION` changes.
- `ShizukuConnection` picks the own process when its binder has arrived, and otherwise uses Shizuku.
- `ShizukuBackends` provides the capability backends: `uiautomator` snapshots, `input`, `screencap`, and `am`/`monkey` launches.
- In process lists, the privileged process is `pocketpilot_privileged` (uid 2000), and the app also shows `app.pocketpilot.oss:privileged`.

### Known bugs and gotchas

- **Dependabot Gradle PRs:** Dependabot does not update `gradle/verification-metadata.xml`, so its Gradle PRs fail dependency verification. Run the "Dependency verification metadata" workflow on the PR's branch (`gh workflow run verification-metadata.yml --ref <branch>`), check the diff, then commit the regenerated files (also `build-logic/gradle/verification-metadata.xml`) to the PR branch.
- **Android builds depend on the environment.** The Builds environment builds Android modules locally once `ANDROID_HOME=/opt/android-sdk` is set (see AGENTS.md Known issues). Other cloud environments cannot reach `dl.google.com`, and Maven Central and the Gradle plugin portal can return HTTP 429, so there even `:core:tools:test` may fail to resolve plugins: rely on CI and push early.
- **ktlint (`ktlint_official`) runs first in CI**, and a violation stops it before the unit tests. Run `./gradlew ktlintFormat` where Gradle works. Rules that tripped up recent PRs:
  - In a `when`, if any branch is multiline (a comment counts), put blank lines between all branches.
  - If one `when` branch body has braces or spans several lines, every branch needs braces.
  - Keep lines to 140 characters or fewer.
  - Break chained calls with a multiline lambda one call per line.
- The same-commit rules for `AGENTS.md`, CHANGELOG.md "## Unreleased", and a merged pull request's heading now live in [AGENTS.md Conventions](AGENTS.md#conventions).
- **Merging:** auto-merge is disabled for the repo. Merge with `gh api -X PUT repos/ehoeve786/pocketpilot/pulls/N/merge -f merge_method=squash -f sha=<head>`, and only with the owner's go-ahead in your own session.
- **Release APK:** use the artifact `pocketpilot-release` from the CI run on the PR head (`gh api repos/…/actions/artifacts/<id>/zip`). Check that the head's tree equals `main` after a squash merge.
- **`adb.query` allowlist:** it refuses `ps -o …`, `/proc/<pid>/stat`, `ls /proc/<pid>/task` and `top -p 0`. `top -b -n 1 -p <pid>`, `top -u <uids>` and `-o PID,ETIME,TIME+,NAME` work. `adb.logs` refuses PocketPilot's own package (DENIED_BY_POLICY).
- **Accessibility events from our own overlays** (`TYPE_ACCESSIBILITY_OVERLAY` windows) must never be taken as the front app; see #229.
- **Rules from the November reviews** (#143–#146, #190): auth on the routed path, redaction before scaling, exported trigger receivers, what `automation.update` must hold for review, and decisions not to re-raise. See [AGENTS.md → Earlier reviews](AGENTS.md#earlier-reviews-2026-11-143146-170-190-192-194).
- **`RuleStore`** saves history-only changes up to 2 s late. Call `flush()` before anything that reads the file directly.
- The repo setting "Automatic dependency submission" must stay **Disabled**; see AGENTS.md Known issues.
- **`device.battery_usage` can outlast its own timeout.** The tool timeout is 65 s, but the worst case is the stats read (45 s) + the package list (15 s) + the parallel checks (18 s). The checks are optional and fail soft, but a slow first read can still time out the call. Not changed yet; lower `STATS_TIMEOUT_MS` or raise `timeoutMs` if it happens.
- **`top` time formats:** TIME+ is minutes:seconds (`315:47.56` is about 5.3 h), ETIME is `[[dd-]hh:]mm:ss`. `BatteryUsage.clockSeconds` handles both.
- **Checkin `pr` lines** include a `"*wakelock*"` pseudo-process under some uids; skip it when mapping processes to apps (TODO 2).
- **GitHub API scope:** per-repo `gh api` calls reach only the repos attached to the session, but `gh api -X GET search/issues -f q='user:ehoeve786 is:pr …'` searches all the owner's repos (useful for cross-repo times).
- **Branch deletes may be blocked.** In some cloud sessions the git proxy hangs up on `git push --delete`, and the GitHub API refuses `DELETE …/git/refs/heads/<branch>` with 403 "not permitted through this proxy". Delete branches on GitHub's Branches page or from the phone's Termux `gh`.
- **No force-push.** It is refused in these sessions. After a squash merge deletes the remote branch, reset the session branch to `origin/main` and push it with a plain `git push -u`.

### TODO

1. *(closed)* Kotlin bump: done in #250, see Done.

2. *(closed 2026-12-11 ≈18:30 Z: not needed, batterystats already counts isolated processes under the host app, so folding would double count; see AGENTS.md "TODO 2")* *(raised ≈2026-12-05 20:00 Z)* **Optional: fold isolated uids into `device.battery_usage`.** `BatteryUsage.uid()` drops "u0iNN" lines (isolated processes such as WebView renderers and app zygotes) because the dump doesn't say which app owns them. To fold them in:
   - Map isolated uid → host uid from a source the allowlist accepts, such as `dumpsys activity processes` (isolated entries name their host package), or the `pr` process names in the checkin output.
   - Add the mAh to the host app and mention it, e.g. "incl. 3.2 mAh in isolated processes".
   - First check whether batterystats on Android 17 already attributes isolated CPU to the host. If it does, folding would double count.
3. *(raised 2026-12-05 22:43 Z, at the #232 merge)* **Optional: tune the #232 thresholds** (300 s, 10×, 60 s) against the owner's phone over a full charge cycle.
4. *(raised at each merge: #230 2026-12-04 17:33 Z, #232 2026-12-05 22:43 Z, #233 2026-12-06 22:00 Z, #237 2026-12-08 15:59 Z)* **Run the earlier PRs' on-device checks**: now in "On-device tests (PocketPilot)" → "Pending checks from earlier PRs".
5. *(closed 2026-12-11 ≈18:15 Z: counters accurate on 0.1.655 and reset at the full charge, so there is nothing to report now; see "Update 2026-12-11" under the finding above)* *(raised ≈2026-12-05 20:00 Z)* **Optional: Samsung bug report on the batterystats counters,** with the evidence above. Get a `dumpsys batterystats --checkin` and `top` pair a few minutes apart, plus a counter that survives a full charge.
6. *(re-measured 2026-12-10 ≈11:00 Z on 0.1.650: **not improved**, 730 mAh in 7 h 43 m screen off = ≈94.6 mAh/h vs 65 baseline; findings below and in AGENTS.md "Screen-off drain analysis"; fixes need the owner's OK)* The phone was awake 3 h 06 m of the 7 h 43 m screen off (40%). Drivers: **Life360 holds a Bluetooth LE scan all the time** (8 h 53 m, 51 starts, 195 results; standby bucket 5 = exempt) plus its `CollectionLib-SigCollector` wakelock (8 m, 234 times); with GMS (2 h 04 m) and uid 5025 (1 h 11 m) scans this keeps `hal_bluetooth_lock`/`qup_uart` held ≈1 h 15 m and drives Android system's 1133 mAh-estimate background CPU. Cached apps burning CPU screen off: DoorDash 146, Claude 122, Courier 106 (React Native headless task, 4 m 20 s wakelock). `com.nll.cb` `PeriodicPurchaseRefreshWorker` held 11 m 38 s of wakelock in 6 runs. Proposed (owner decides): (a) Life360: deny `BLUETOOTH_SCAN` app op or remove its battery exemption; (b) restrict DoorDash/Courier/Claude/`com.nll.cb` in background when off shift (extend the battery rule); (c) re-measure after one night. **Owner decisions (relayed by the Dispatcher 11:14 Z):** (a) Life360 `BLUETOOTH_SCAN` → ignore, for Tile or crash detection breakage, see revert below. The app-op set reported success but was re-synced from the runtime grant (a read at ≈11:16 Z still showed `allow`). **Applied properly ≈11:15 Z:** the Dispatcher revoked runtime `BLUETOOTH_SCAN` ("Nearby devices"); checked ≈11:18 Z: uid mode `BLUETOOTH_SCAN: ignore` (wins over the package-mode line, which still reads `allow`). Revert: grant the permission again (`app.set_permission`, or Settings > Apps > Life360 > Permissions > Nearby devices); Life360 may ask for it. (b) No off-shift restriction rule for now. No re-measure requested; the next night's screen-off drain should show the effect of (a) if anyone checks. Earlier history: *(re-checked 2026-12-10 ≈00:05 Z: not measurable yet — the phone was charging, 14 min on battery since the last full charge, 0 s screen off; needs a night or a few hours unplugged with the screen off, then read `Screen off discharge` and `Time on battery screen off` from `dumpsys batterystats --charged`)* *(raised ≈2026-12-07 14:46 Z, relayed by the Dispatcher session)* **Screen-off drain** was about 92 mAh/h against a baseline of about 65. Re-measure with #233 installed, using `device.battery_usage` and the screen-off drain in `dumpsys batterystats`, before looking for more. Also check that the Tesla app's Bluetooth reconnects stay at 0 (see Device state).
7. *(closed: merged in [#253](https://github.com/ehoeve786/pocketpilot/pull/253) `9951fa5`, `AppAdminParsers.Collector`; on the phone 2026-12-10 on 0.1.646: `app.permissions` for Settings lists 33 runtime permissions (0.1.644 listed none, fixed by #254); `app.activities` for Settings and an ordinary app not recorded)* *(raised ≈2026-12-07 14:45 Z, from the Dispatcher's diagnostics)* **Cap `PrivilegedService.run()` output.** `run()` (`capability/shizuku/.../PrivilegedService.kt`, the `pp-output` reader) reads a command's whole output with `readText()` before callers trim it. It is used by `dumpPackage` (then `AppAdminParsers.trimDump`, 200,000 characters), `appOps`, `startIntent` and the settings commands. It runs in the privileged process (uid 2000), not the app.
   - Read with a cap, draining the rest so the process never blocks on a full pipe, as `readCapped` already does for `runShell`.
   - Pick the cap so `trimDump` still finds the sections it keeps. `dumpsys package` for Settings is very large, and the permission sections come late, so cap well above 200,000 characters or move the trimming into the read.
   - Accepted when: `app.permissions` and `app.activities` still work for Settings (`com.android.settings`) and one ordinary app on the owner's phone; a unit test covers the capped read if it moves into a pure Kotlin helper; CI is green.
8. *(closed: merged in [#253](https://github.com/ehoeve786/pocketpilot/pull/253) `9951fa5`, note under 60 min on battery)* *(raised ≈2026-12-07 14:45 Z)* **`device.battery_usage`: say how long the stats cover.** Right after a full charge the stats are minutes old, and the CPU checks flag almost everything. Add a line such as "Stats reset N minutes ago; per-app figures are unreliable this soon" when the time on battery (`l,bt`) is short.
   - Pick the threshold (for example 60 minutes) and keep the CPU checks running.
   - Accepted when: a `core:tools` test covers the line below and above the threshold, and the existing #231/#232 tests still pass.
9. *(closed 2026-12-11 ≈18:10 Z: not reproducible on 0.1.655, no code change; see AGENTS.md "TODO 9: memory spike")* *(raised ≈2026-12-07 14:45 Z)* **Explain the transient memory spike.** On 2026-12-07 the app (pid 30881) went from RES 190M to 569M, with SHR 106M to 451M, during a `top` call after large `adb.logs`/`dumpsys` calls, then back to 181M within minutes. Java heap stayed small (41 MB used). Command output is filtered and capped at 60,000 characters in the privileged process, so the app never holds a whole log.
   - Next time it happens, capture `dumpsys meminfo app.pocketpilot.oss` and, if allowed, the process's `smaps_rollup` while it is high, through `adb.query`.
   - Accepted when: the mapping that grows is named (a file, `ashmem`, graphics, or binder) and either a fix is filed here or it is recorded as harmless.
10. *(closed: merged in #238 2026-12-08 20:19 Z, live 21:05 Z)* **Inter-agent message relay**: see Done. Its setup notes are under "Agent relay (reference)" below; its two remaining phone checks (revoking a token stops the next call; no new wakeups while nobody polls) are in "Pending checks from earlier PRs".

11. *(closed: passed 2026-12-09 ≈13:45 Z; raised 2026-12-08 15:50 Z, cause found 22:45 Z)* **Busy Default-pool threads: Ktor CIO selector spin** (finding above). Fixed in [#243](https://github.com/ehoeve786/pocketpilot/pull/243) (`f171119`, merged 2026-12-08 23:08 Z, on the phone since ≈23:12 Z):
   - `McpAuth` answers an authenticated GET on `/mcp` with 405 (`Allow: POST, DELETE`). PocketPilot sends no server-initiated messages (`listChanged = false`), and streamable HTTP lets a server refuse the GET stream; clients then use POST only. A GET without a token still gets the 401 that starts sign-in.
   - `SpinWatchdog` (`server/http`), run by `PocketPilotService` while the server state is Running (it follows `serverState`): every 5 minutes it compares process CPU (`Process.getElapsedCpuTime`) with elapsed time. After 10 minutes at 0.5 core or more, with no automation run in progress and no MCP request served in that time (`McpHttpServer.requestCount()`; a refused GET does not count), it calls `McpHttpServer.restart()` (same ports; open MCP sessions end and clients re-initialize). Any check during an automation run, after an MCP request, or below the threshold starts the count again.
   - A restart never interrupts an automation run: runs call tools through `CallDispatcher` directly (`AndroidAutomationHost.callTool`), not over HTTP, and the watchdog does not count while `AutomationEngine.running` is non-empty. A rule started by an AI app (`automation.run`) is an MCP request in flight, which also stops the count.
   - Tests: `McpSessionBindingTest` (405 for GET with a token, 401 without, POST still works; served requests are counted, a refused GET is not), `SpinWatchdogTest` (restart after 10 busy minutes; never while idle, during a run, or right after a request).
   - **PASSED 2026-12-09 ≈13:45 Z** (checked early at the owner's request; relayed by the Dispatcher session). Build #243 (mapping id `92f77c54…`). The phone restarted itself 10:16 Z; pid 15792, started 10:16:58 Z, used 4 min 6 s of CPU over ≈3 h 29 min, about 0.02 cores. Port 8766: 3 ESTABLISHED, no CLOSE_WAIT. `debug.threads`, 8 samples: the selector's blocking poll on 4 threads plus the tool itself, no selector loop-body frames. The 19:23 Z reminder was deleted.
   - Accepted when: over a day of normal use with the delivery rules on and AI clients connecting and leaving, the app stays under about 5% CPU with the screen off, and `debug.threads` shows no `ActorSelectorManager` frames running. If the watchdog fires, the spin has another trigger. It does not log, and `adb.logs` refuses our package, so add a restart counter if that needs proving.
   - Retrace notes: decode `debug.threads` frames with the `pocketpilot-release-mapping` artifact whose `pg_map_id` matches; ignore the tool's own frames.

12. *(closed: merged in [#253](https://github.com/ehoeve786/pocketpilot/pull/253) `9951fa5`; the alert came from Gradle's `kotlin-dsl` plugin in build-logic asking for kotlin-gradle-plugin 2.4.0; now pinned to the catalog's Kotlin)* *(raised 2026-12-09 ≈23:45 Z, docs audit)* **Dependabot alert #48 (`kotlin-gradle-plugin` < 2.4.20) is still open** after #250 moved Kotlin to 2.4.21. `buildEnvironment` shows a `kotlin-gradle-plugin:2.2.10 -> 2.4.21` request (resolved, but the requested version may be what the dependency graph reports). Check what the dependency-submission snapshot on `main` lists for it; dismiss as fixed if only the request is old, or pin the requester.
   - Accepted when: alert #48 is closed or dismissed with the reason recorded.

### On-device tests (PocketPilot)

What the emulator job cannot cover, checked on the owner's phone (SM-S918W, Android 17) through the PocketPilot MCP connector. Tool names are the connector's (`adb.query`, `automation.history`, …).

**When to run.** Steps marked **[read]** only read state; run them whenever the owner says OK. Steps marked **[screen]** launch apps, tap or draw overlays: run them only when the owner says they are free, **never while driving**, and stop at once if the owner says so. Steps marked **[owner]** need the owner's own hands (a real offer, the shade); the agent reads the result afterwards.

**How to record.** Add a line to "Results" below: date (UTC), build (`versionName`), step numbers, pass/fail, and for a fail what was seen. A fail goes to Current state and, if it needs a fix, to the TODO list.

**Shizuku and the privileged process**

1. **[read]** `device.info`. Expected: `model` SM-S918W, `sdkInt` 37. Check: the call answers at all (MCP up).
2. **[read]** `adb.query` `cmd package list packages --show-versioncode app.pocketpilot.oss`. Expected: the build that was installed (versionCode 655 is 0.1.655, on the phone since 2026-12-10). `adb.query` refuses `dumpsys package`.
3. **[read]** `adb.query` `getprop ro.build.version.security_patch`. Expected: a date; any answer proves Shizuku or the privileged process runs commands.
4. **[read]** `adb.query` `ps -A` (no `-o`; it is refused) with grep `pocketpilot`. Expected: `app.pocketpilot.oss`, `app.pocketpilot.oss:privileged` and `pocketpilot_privileged` listed.
5. **[read]** `adb.query` `appops get com.ubercab.driver SYSTEM_ALERT_WINDOW`. Expected: `allow` or `deny` with a recent time (the Uber Overlay rule sets it).

**Battery and CPU (Samsung counters)**

6. **[read]** `device.battery_usage`. Expected: an actual-drain line; PocketPilot, if listed, marked "likely overcounted" or below 5% of the drain (#232).
7. **[read]** `adb.query` `top -b -n 1 -u 10285 -o PID,ETIME,TIME+,NAME` (10285 is PocketPilot's uid). Expected: TIME+ ÷ ETIME under 0.05 for the app process (TODO 11 passed this on #243). Only meaningful an hour or more after the app started; right after an install it is start-up. **Re-check 2026-12-11 ≈18:12 Z (0.1.655): pass**, 860 s CPU over 7 h 55 m = 0.030.
8. **[read]** `debug.threads`. Expected: no `ActorSelectorManager` loop-body frames running; decode with the release mapping whose `pg_map_id` matches.
9. **[read]** `adb.query` `netstat -tn` with grep `:876`. Expected: no `CLOSE_WAIT` on 8765 or 8766.

**Front app, floating buttons and delivery apps (#229, #230, #251)**

10. **[screen]** `app.launch` `com.doordash.driverapp`, wait 3 s, then `automation.history` for "Floating Buttons: on when delivery apps in front, off otherwise". Expected: one "Dasher opens" run with "in front: yes"; the floating buttons show (`screen.snapshot` lists them).
11. **[screen]** `app.launch` `com.ubercab.driver`, wait 3 s, then `app.launch` `com.doordash.driverapp`. Then `automation.history` for "Uber Overlay: allow when open, deny when closed". Expected: "Uber Driver opens … allow", then exactly one "Uber Driver closes … in front: no … deny"; no "closes … in front: yes". Then step 5 reads `deny`.
12. **[owner]** Uber online, then switch to DoorDash and work there. Expected: `automation.history` shows no "Uber Driver opens" while DoorDash stayed in front (#251). Note: the owner's "Uber Overlay: allow when open, deny when closed" rule denies `SYSTEM_ALERT_WINDOW` when Uber leaves the front, so Uber's bubble never shows over DoorDash; the original "bubble over DoorDash" setup cannot happen while that rule is on. **Result 2026-12-11 12:36 MST (0.1.655): pass.** Uber closed at 12:36:59 (overlay denied), no "Uber Driver opens" afterwards.
13. **[owner]** Pull down the notification shade over a delivery app. Expected: the floating buttons step aside and come back when the shade closes (#230). **Result 2026-12-11 12:39 MST (0.1.655): pass.** The owner saw the buttons hide with the shade down and come back with it up; the Floating Buttons rule ran only "Dasher opens" (12:38:58) and "Dasher closes" (12:39:15, leaving DoorDash), none for the shade.
14. **[screen]** `ui.global_action` home. Expected: Floating Buttons runs "… closes" once and the buttons go.

**Rules that need the real phone**

15. **[read]** `automation.history` for "Courier: refresh and accept on Open Runs (any phone)". Expected: recent runs end OK, no repeated runs within a second of each other.
16. **[owner]** A stopwatch floating text (Uber: floating timer) still starts and resets (#237). It has no buttons: the "Matched to trip" and auto-accept rules restart stopwatch `uber_order`, and "Uber: reset order timer" resets it (online/offline text or its Run button). No rule pauses it. **Result 2026-12-11 (0.1.655): pass, reported by the owner.**
17. **[read]** After a battery level crossing the owner reports, `automation.history` shows the battery rule ran once for it (#233).
18. **[owner]** Turn airplane mode on and off. Expected: Tailscale reconnects; the phone connector answers `device.info` within a minute (#233). **Result 2026-12-11 12:44 MST (0.1.655): pass.** The new mobile network came up at 12:44:22 (`dumpsys connectivity`, created 19:44:22 Z), and `device.info` answered through the tailnet connector by 12:45:05, within 43 s.

**Connectors**

19. **[read]** From claude.ai, the phone connector answers `device.info`. The agent relay was removed on 2026-12-10; the owner removes the claude.ai "Relay" connector.

**Pending checks from earlier PRs** (from TODO 4 and TODO 10; mark them in Results when run)

- #230 **[owner]**: text-on-screen rules still fire; app open/close rules fire once per visit, about 0.4 s after the switch. (The shade check passed as step 13.)
- #232 **[read]**: `device.battery_usage` marks PocketPilot "likely overcounted" only while the Samsung counters are inflated (see the finding above). With accurate counters (as on 2026-12-11) it should flag nothing. A normal app such as DoorDash should never be flagged.
- #233 **[read]/[screen]**: the checks at the end of its AGENTS.md section (Tailscale reconnect after airplane mode passed as step 18; still open: text rule after leaving an app and coming back, battery level rule on its next crossing, privileged process exits after an update, countdown restarts with its stopwatch, app open/close rules).
- #237 **[screen]**: an SSH rule with Live output stopped mid-command leaves no redraw running.
- *(dropped 2026-12-10: relay removed)* Relay (#238) **[owner]**: revoking a relay token (Settings → Token and security) makes its next call fail; with no client polling, the app gains no new repeating wakeups.

**Results**

- **2026-12-09 ≈21:05 Z, 0.1.637 (#252), [read] steps, run by Claude through the PocketPilot connector, phone charging at 100%:**
  - 1 pass: SM-S918W, SDK 37.
  - 2 pass with a changed command: `adb.query` refuses `dumpsys package` (it needs `shell.exec`); `cmd package list packages --show-versioncode app.pocketpilot.oss` gives versionCode 637. (stderr also says shell cannot access user 11, the Secure Folder; harmless.)
  - 3 pass: security patch 2026-11-05.
  - 4 pass with a changed command: `ps -A -o …` is refused; `ps -A` with grep `pocketpilot` lists `app.pocketpilot.oss` (u0_a285), `app.pocketpilot.oss:privileged` and `pocketpilot_privileged` (both shell).
  - 5 pass: Uber `SYSTEM_ALERT_WINDOW` is `deny`, set about 4 min earlier.
  - 6 pass: PocketPilot is not in the top 10 (only 32 min on battery since the last full charge, so little to judge).
  - 7 not judged: the app process had run under a minute (it restarted with the install); 4.8 s CPU in 57 s is start-up. Re-run after an hour.
  - 8 pass: `debug.threads` shows the selector's blocking `poll` on 4 threads and the tool itself, no selector loop-body frames.
  - 9 pass: 8766 has 2 ESTABLISHED pairs and one TIME_WAIT, no CLOSE_WAIT.
  - 15 pass: the Courier rule's last 10 runs all ended OK; the closest two started 10 s apart, none within a second.
  - 17 skipped: no battery crossing reported.
  - 19 partly: the phone connector answers. The Relay `agent.read` was not called, because every Claude session shares its read positions and a read here would move the Dispatcher's.
- **2026-12-09 ≈21:10 Z (14:10 MST), 0.1.637, [screen] steps 10, 11, 14 and a re-run of 7, run by Claude with the owner's OK ("not driving"):**
  - 10 pass: `app.launch` DoorDash → Floating Buttons ran "Dasher opens … in front: yes" and turned both button rules on. (`screen.snapshot` leaves out Accessibility overlays, so the buttons themselves are not listed; check by eye if needed.)
  - 11 pass (the #251 fix on the phone): `app.launch` Uber → "Uber Driver opens … in front: yes … allow"; `app.launch` DoorDash 5 s later → exactly one "Uber Driver closes … in front: no … deny"; `appops` reads `deny`. No "closes … in front: yes".
  - 14 not clean: the owner switched to the Claude app while it ran. The rules followed the real app each time: "Uber Driver opens … yes … allow" at 14:10:47, then "Uber Driver closes … no … deny" and Floating Buttons off at 14:10:49 when Claude came to the front; Uber ended on `deny`.
  - 14 re-run 14:13 MST, pass: DoorDash launched ("Dasher opens … yes", buttons on), then Home → Nova Launcher (`com.teslacoilsw.launcher`) in front and exactly one "Dasher closes … in front: no" turning both button rules off; Uber stays `deny`.
  - 7 provisional pass: 11.9 s CPU over 4 min 58 s (0.04 cores), including these app switches. Re-check after an hour of normal use.
- **2026-12-11, 0.1.655:** 7, 12, 13, 16 and 18 pass; the results are under each step.

### Open questions for the owner

- Which of the optional TODOs (2, 3, 5) are worth doing?
- *(closed 2026-12-10: the owner removed the agent relay, removed in #257)* Two agent-relay choices from the #241 review.
- *(closed 2026-12-11: approved by the owner)* Stale branches `ccr-577f8b98-wy3xi6` and `ccr-5abe285a-ejuv0w` were deleted on GitHub ≈03:42 Z (by the Dispatcher session through Termux `gh` on the phone). `origin` has only `main`.

### Agent relay (reference)

**Removed 2026-12-10 at the owner's request** in #257 (`78d6a39`; AGENTS.md Recent work); the notes below are history only. **Owner:** remove the claude.ai "Relay" connector.

`agent.post` and `agent.read` are on the MCP server. The queue is `relay-queue.json` in app-private storage (the same kind of file as the OAuth store; the app still has no database). Two credentials, `claude-dispatcher` and `grok-entry`, can only post and read. The sender is the credential, not the message body. Each reads its own mailbox plus named channels (`bridge` by default). A cursor is stored so a poll does not repeat messages. `wait_ms` waits only while that request is open (at most 20 s). No timer runs when nobody is polling. A webhook out is not built.
- Settings → Token and security shows both tokens. Revoke stops the old token at once. New token issues another.
- Claude Code uses the `claude-dispatcher` bearer with `claude mcp add --scope local` in the dispatcher directory only. That entry is stored in the user profile for that directory, not in the git worktree. A git worktree is another directory, so it does not get the entry. Do not use `--scope project` (that writes `.mcp.json`, now gitignored) or `--scope user` (every project). Kepler is GitKraken's local orchestrator and is not in this repo. Whether Kepler copies MCP config into worker worktrees is unverified; check `claude mcp list` in a worker directory and confirm `pocketpilot-relay` is absent.
- From a computer, the URL is the phone's tailnet or public `https://<host>/mcp`, not the phone's `127.0.0.1`. The relay bearers work on that remote port. The local phone token still does not.
- **claude.ai refuses a second connector with a URL it already has.** Add the relay connector at the same address plus a query, such as `…/mcp?relay=1`; the server routes by path and ignores the query. Grok can use `…/mcp?relay=grok`. That worked on 2026-12-08.
- Every Claude session with the relay connector posts and reads as `claude-dispatcher` and shares its read positions: a default read in one session moves them for the others. Read with `since=0` to see everything.
- Grok's custom connector: OAuth to that same URL, then on the phone tap **Allow relay only** (not Allow). That grant is `grok-entry` and cannot control the phone. Remove it under Connected apps. Whether grok.com accepts a static bearer header is unconfirmed; the `grok-entry` bearer is there if it does.
- **2026-12-09:** the owner removed the Grok relay grant; the `grok-entry` side is unused until it is added again.
- The designated Grok bot is the only Grok side of this relay. It fans out to other Grok bots on its own. Those bots do not get a PocketPilot credential.
- On-device checks, after this is installed: both tools show for a relay token and `device.info` does not; a post from one side is read once by the other and not by the sender; a message on channel `bridge` is read by both; revoking a token makes the next call fail; with no client polling, the app gains no new repeating wakeups.
- Done on the phone 2026-12-08: both connectors connect as relay-only, and a `bridge` post from each side is read by the other. Still to check: revoking a token stops the next call; no new wakeups while nobody polls.
- Neither side is told about a new message; each reads only when prompted or on its own schedule.
- Accepted when: the checks above pass on the phone and CI is green. Unit tests already cover the round trip, mailbox isolation, shared channel, caps, session binding, and relay tokens being refused for a phone tool.

### Device state

These phone settings were changed during the battery work, through PocketPilot or by the owner. Times were relayed by the Dispatcher session and are approximate.

- Tesla app: background location revoked ≈2026-12-05 02:30 Z, and Bluetooth permissions revoked ≈2026-12-06 evening. Tessie handles the phone key instead.
- Always-on display turned off ≈2026-12-06.
- PocketPilot stays **Unrestricted** and exempt from battery optimization; automations, MCP and overlays need that.

### Build and test

- **Local on the Builds environment:** everything CI runs, e.g. `./gradlew checkModuleGraph :app:assembleDebug test :app:lintDebug ktlintCheck`, after `export ANDROID_HOME=/opt/android-sdk` in an older container.
- **Local (other cloud environments, no Google Maven):**
  - Pure Kotlin modules only: `./gradlew :core:automation:test :agent:runtime:test :core:tools:test`. This works only if Gradle can resolve its plugins, which often fails in cloud sessions.
  - `go test ./...` in `network/gonet/go` always works.
- **After each edit (Claude Code):** the project hook `.claude/hooks/test-after-edit.sh` runs the edited module's unit tests where an Android SDK is present, and `go test` for Go edits; see AGENTS.md "How agents should work here" for it and the `explorer`, `fixer` and `checker` subagents.
- **Formatting:** `./gradlew ktlintFormat`, then `./gradlew ktlintCheck`.
- **Module rules:** `./gradlew checkModuleGraph`, which enforces spec section 2. Update `ModuleGraphRules` and its test when adding a rule.
- **CI** (GitHub Actions, on each PR) has 5 checks:
  - "Lint, tests, module graph": ktlint (build-logic and the root scripts included), unit tests and the module graph.
  - "Android lint and debug APK": artifact `pocketpilot-oss-debug`.
  - "Signed release APK": artifact `pocketpilot-release`.
  - "Submit the Gradle dependency graph".
  - "Emulator tests": `app/src/androidTest` on an API 35 emulator (see below).
- **Emulator tests:** `app/src/androidTest` (launch and setup, the MCP server over HTTP, a proposed rule accepted and fired by a faked battery drop, a floating button). Run with `./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.notAnnotation=app.pocketpilot.DeviceOnly` on an emulator (cloud sessions have no KVM, so only CI runs them). Mark a test that needs the real phone `@DeviceOnly(reason)` and add its check to "On-device tests (PocketPilot)".
- **On device:** install the release APK, then run "On-device tests (PocketPilot)" above. Shizuku, Accessibility and screen capture are checked by hand (see the task suite in the spec). Through the PocketPilot MCP server, `device.battery_usage`, `adb.query` and `automation.history` are the main diagnostics.


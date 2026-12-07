# Handoff

For any agent or model that picks up this repo without the earlier conversations. Read [AGENTS.md](AGENTS.md) (layout, conventions, the per-PR "Recent work" log) and [CLAUDE.md](CLAUDE.md) (hard rules) first. This file is the short state-of-play and to-do list; it links to AGENTS.md instead of repeating it.

Last updated 2026-12-07, at `main` after [#233](https://github.com/ehoeve786/pocketpilot/pull/233) (`f4176d8`).

## PocketPilot

PocketPilot is an Android app (`app.pocketpilot.oss`) that serves an MCP server for the phone it runs on. It also runs automations ("rules") and an on-phone agent. The owner's phone is a Samsung S23 Ultra (SM-S918W) on Android 17 (SDK 37).

### Done

The full write-up of each change is in [AGENTS.md → Recent work](AGENTS.md#recent-work).

| PR | Commit | What and why |
|---|---|---|
| [#229](https://github.com/ehoeve786/pocketpilot/pull/229) | `7ef8ac6` | **Uber automation loop.** PocketPilot was the phone's top battery drain: about 35% of the battery (about 1.1 Ah) and about 1.7 cores busy. A rule showed floating buttons when Uber Driver opened and hid them when it closed. The overlay's own `TYPE_WINDOW_STATE_CHANGED` was taken as a new front app. That made Uber "close", the rule hid the overlay, Uber "opened" again, and the loop ran every 1–6 s. Now `A11yBridge` resolves the front app from application windows when the event comes from our own package. Verified on device: threads idle. |
| [#230](https://github.com/ehoeve786/pocketpilot/pull/230) | `e0cfd37` | **Background follow-ups.** `RuleStore` saves runs and variables with a 2 s write-behind, adds `flush()`, and caches credentials by name. This also fixed a stale view after a change to only a credential's value. "Text on screen" uses `findAccessibilityNodeInfosByText` instead of a 600-node walk. The shade check runs every 750 ms instead of 250 ms and stops with the screen off. App open and close triggers debounce for 400 ms. |
| [#231](https://github.com/ehoeve786/pocketpilot/pull/231) | `c5d54de` | **`device.battery_usage` vs the real drain.** It reads `actual drain` from `dumpsys batterystats --charged`, marks an app above the whole drain, and warns when the estimates add up to more than 1.5× the drain. |
| [#232](https://github.com/ehoeve786/pocketpilot/pull/232) | `165ec87` | **`device.battery_usage` CPU counter check.** It flags a listed uid whose counted CPU is impossible or likely overcounted. See the design below. |
| [#233](https://github.com/ehoeve786/pocketpilot/pull/233) | `f4176d8` | **Remaining background wakeups**, from another session. It adds status-poll backoff, a cheaper text-on-screen pre-check, a calendar debounce, an on-demand battery receiver, and fewer APK checks and retries in the privileged process. |

Earlier battery work, #224 (idle drain), and the dependency work, #225 and #227, are also in AGENTS.md.

### Current state

- `main` is green in CI. The owner has the release APK of `165ec87` (#232). #233 was built by another session; this file doesn't say whether the owner installed it.
- The only open PR is [#226](https://github.com/ehoeve786/pocketpilot/pull/226) (Dependabot, Kotlin 2.4.21). The recommendation is **HOLD**; see TODO 1.
- Needs checking on device:
  - #232: `device.battery_usage` should mark PocketPilot "likely overcounted".
  - #230: floating buttons step aside for the shade; text rules still fire; open and close rules fire once per visit.
  - #233: the checks listed at the end of its AGENTS.md section.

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

The evidence that this is a platform accounting bug, not a PocketPilot bug:

- Battery estimates added up to **32,499 mAh against 2,966 mAh actually drained**. PocketPilot's uid alone was listed at tens of thousands of mAh.
- PocketPilot's uid CPU counter (`l,cpu`) **jumped by about 300,000 s (about 83 h) within minutes**, and **did not reset at a full charge**.
- On 2026-12-05, about 21 min after a reset:
  - uid 10285 `l,cpu` was 321,103 + 604,492 ms (about 925 s).
  - The `l,pr` "app.pocketpilot.oss" line was about 1,104 s, with 2 starts.
  - The live process (`top`) had **TIME+ 0:14 over 6 min elapsed**, with all 62 threads sleeping.
  - Both batterystats figures were about 70–150× what the process really used.
- PocketPilot can't be inflating the counter itself:
  - Its privileged processes run as the shell uid (2000): `pocketpilot_privileged` showed 160 + 100 ms.
  - It has no isolated or app-zygote processes.
- Other apps looked consistent. DoorDash counted 186 s against about 238 s at its current pace.

So read per-app mAh on this phone with care. Compare apps with each other, and confirm a suspect app with `top` or `dumpsys cpuinfo`. An optional Samsung bug report is in TODO 5.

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
     - An optional TCP mode keeps adb listening until the next reboot.
     - `PrivilegedMain` hands its binder to the app through `PrivilegedBinderProvider`. The caller must hold INTERACT_ACROSS_USERS_FULL (shell or root only) and present `PrivilegedToken`.
     - It exits when the APK is updated or removed.
  2. **A Shizuku user service.** Shizuku restarts it when `PrivilegedService.VERSION` changes.
- `ShizukuConnection` picks the own process when its binder has arrived, and otherwise uses Shizuku.
- `ShizukuBackends` provides the capability backends: `uiautomator` snapshots, `input`, `screencap`, and `am`/`monkey` launches.
- In process lists, the privileged process is `pocketpilot_privileged` (uid 2000), and the app also shows `app.pocketpilot.oss:privileged`.

### Known bugs and gotchas

- **Cloud sessions cannot build Android modules.** `dl.google.com` is blocked, and Maven Central and the Gradle plugin portal often return HTTP 429. Even `:core:tools:test` failed locally because plugins couldn't be resolved. Rely on CI, and push early.
- **ktlint (`ktlint_official`) runs first in CI**, and a violation stops it before the unit tests. Run `./gradlew ktlintFormat` where Gradle works. Rules that tripped up recent PRs:
  - In a `when`, if any branch is multiline (a comment counts), put blank lines between all branches.
  - If one `when` branch body has braces or spans several lines, every branch needs braces.
  - Keep lines to 140 characters or fewer.
  - Break chained calls with a multiline lambda one call per line.
- **AGENTS.md must be updated in the same commit as any change**, and so should CHANGELOG.md "## Unreleased". Rename a PR's "Unmerged — …" heading to the merged form (`### [#N](…) — title (\`sha\`)`) in the next change.
- **Merging:** auto-merge is disabled for the repo. Merge with `gh api -X PUT repos/ehoeve786/pocketpilot/pulls/N/merge -f merge_method=squash -f sha=<head>`, and only with the owner's go-ahead in your own session.
- **Release APK:** use the artifact `pocketpilot-release` from the CI run on the PR head (`gh api repos/…/actions/artifacts/<id>/zip`). Check that the head's tree equals `main` after a squash merge.
- **`adb.query` allowlist:** it refuses `ps -o …`, `/proc/<pid>/stat`, `ls /proc/<pid>/task` and `top -p 0`. `top -b -n 1 -p <pid>`, `top -u <uids>` and `-o PID,ETIME,TIME+,NAME` work. `adb.logs` refuses PocketPilot's own package (DENIED_BY_POLICY).
- **Accessibility events from our own overlays** (`TYPE_ACCESSIBILITY_OVERLAY` windows) must never be taken as the front app; see #229.
- **`RuleStore`** saves history-only changes up to 2 s late. Call `flush()` before anything that reads the file directly.
- The repo setting "Automatic dependency submission" must stay **Disabled**; see AGENTS.md Known issues.

### TODO

1. **Kotlin bump: replace Dependabot [#226](https://github.com/ehoeve786/pocketpilot/pull/226), don't merge it.**
   - #226 bumps only the Kotlin Gradle plugin, from 2.3.0 to 2.4.21.
   - CLAUDE.md requires AGP (now 9.3.2), Kotlin and KSP to be bumped together.
   - KSP 2.3.4 with Hilt/Dagger 2.59 probably can't read Kotlin 2.4 metadata. Dagger's KSP guide pairs Hilt 2.60.1 with KSP 2.3.9 or later.
   - The PR also predates #224 and #227–#233.
   - Do it on a new branch:
     1. Update `gradle/libs.versions.toml`: Kotlin 2.4.21, the newest KSP 2.3.x that supports it, Hilt 2.60.x, and AGP if Kotlin 2.4 needs it.
     2. Regenerate `gradle/verification-metadata.xml`, in CI or on a machine that can reach `dl.google.com`.
     3. Fix the compile errors CI reports.
     4. Smoke-check on device: app start and Hilt injection, the privileged process, the MCP server and rules.
   - Then close #226. It needs the owner's approval.
2. **Optional: fold isolated uids into `device.battery_usage`.** `BatteryUsage.uid()` drops "u0iNN" lines (isolated processes such as WebView renderers and app zygotes) because the dump doesn't say which app owns them. To fold them in:
   - Map isolated uid → host uid from a source the allowlist accepts, such as `dumpsys activity processes` (isolated entries name their host package), or the `pr` process names in the checkin output.
   - Add the mAh to the host app and mention it, e.g. "incl. 3.2 mAh in isolated processes".
   - First check whether batterystats on Android 17 already attributes isolated CPU to the host. If it does, folding would double count.
3. **Optional: tune the #232 thresholds** (300 s, 10×, 60 s) against the owner's phone over a full charge cycle.
4. **Check the open on-device items** listed under Current state.
5. **Optional: Samsung bug report on the batterystats counters,** with the evidence above. Get a `dumpsys batterystats --checkin` and `top` pair a few minutes apart, plus a counter that survives a full charge.
6. **Screen-off drain** was about 92 mAh/h against a baseline of about 65. Re-measure with #233 installed, using `device.battery_usage` and the screen-off drain in `dumpsys batterystats`, before looking for more.

### Build and test

- **Local (cloud or no Google Maven):**
  - Pure Kotlin modules only: `./gradlew :core:automation:test :agent:runtime:test :core:tools:test`. This works only if Gradle can resolve its plugins, which often fails in cloud sessions.
  - `go test ./...` in `network/gonet/go` always works.
- **Formatting:** `./gradlew ktlintFormat`, then `./gradlew ktlintCheck`.
- **Module rules:** `./gradlew checkModuleGraph`, which enforces spec section 2. Update `ModuleGraphRules` and its test when adding a rule.
- **CI** (GitHub Actions, on each PR) has 4 checks:
  - "Lint, tests, module graph, all flavors": ktlint, unit tests and the module graph.
  - "Android lint and debug APK": artifact `pocketpilot-oss-debug`.
  - "Signed release APK": artifact `pocketpilot-release`.
  - "Submit the Gradle dependency graph".
- **On device:** install the release APK. Shizuku, Accessibility and screen capture are checked by hand (see the task suite in the spec). Through the PocketPilot MCP server, `device.battery_usage`, `adb.query` and `automation.history` are the main diagnostics.

---

## Cross-project status (Dispatcher summary, 2026-12-07)

> Copied verbatim from the Dispatcher session, except for the corrections marked *[PocketPilot session: …]*.

Projects: CANLens (Android CAN tool), DashPilot (dash apps + bridge; also owns dashkit-firmware), PocketPilot (Android phone MCP), SecureRemote (SSH MCP). Hardware: DashKit (ESP32) on the C3X (comma, IQ.Pilot) by USB; dashkitd at /data/tools/dashkitd.py.

### Done
- Battery and leak review:
  - CANLens #35–#39; PocketPilot #229 (Uber automation loop), #230; SecureRemote #92 (C3X keepalive 5 s).
  - DashPilot #21–#26, #28 (revert of LeakCanary #27, which crashed release builds), #29–#31.
  - *[PocketPilot session: also PocketPilot #233 (`f4176d8`), the remaining background wakeups.]*
- PocketPilot device.battery_usage:
  - #231: compares the estimates with the real drain.
  - #232: flags impossible per-uid CPU. *[PocketPilot session: it also flags "likely overcounted" CPU, more than 10× the app's live pace.]*
  - Finding: on the owner's S23 Ultra (Android 17) the per-uid CPU counters are broken: they survive full-charge resets and jump by thousands of hours. This is a platform bug, not an app bug. *[PocketPilot session: the jump measured here was about 300,000 s (about 83 h) within minutes; the estimates summed to 32,499 mAh against 2,966 mAh drained.]*
- Phone configuration: Tesla app background location revoked and its Bluetooth permissions revoked (Tessie handles the phone key); always-on display off.
- DashKit firmware install through the comma:
  - CANLens #41–#43: TCP 62402 with token auth, the "S" handshake, progress view and foreground service.
  - dashkitd.py is edited in place on the C3X and is NOT in git. Backups: dashkitd.py.pre-ota, dashkitd.py.ota-v3.
  - The first install failed: all chunks K-acked, no O line, came back on the old build. Likely a 3 KB lanes_task stack overflow in esp_ota_end.
  - Firmware fix on dashkit-firmware fix/usb-ota-stack-and-boot-log @ 36429f8: 8 KB update task, boot/partition G line, O-line flush, BLE-OTA owner plus 30 s timeout.
- Charging "Limited by" (DashPilot #34):
  - BMS_chargeCurrentLimitMode (0x472) == 6 → Cold battery.
  - Otherwise, current within max(3 A, 2%) of BMS_voltageRegCurrentTarget (0x472) → Battery.
  - Uses 0x312 heat target and min pack temperature; removes the 20 °C cut-off and the misleading "Up to 259 kW" (BMS_chgPowerAvailable).
  - Recordings: can-log-comma-2026-12-06-191317 and -192735 (Download/CANLens/comma on the phone).

### Open / to do
1. Dashboard lag (two phones on the DashKit) — awaiting owner approval:
   - Firmware: 1a per-device BLE drop counters; 1b STREAM_PKTS 3→8; 1c latest-value-per-ID; 1d 15–30 ms connection interval; 1e sticky primary plus round-robin.
   - Apps: 2a BlinkerHold 1000→500 ms, Ambient blinker on the lamp phase; 2b lightStatus in the background filter.
   - Then the drive test plan (baseline, iPhone alone, Android foreground, blinker off, wake test).
2. DashKit OTA:
   - Merge 36429f8 to daily.
   - First install via BLE OTA (the old firmware can't take the USB path safely), then verify the comma path.
   - dashkitd must hold all other writers (sport_kd etc.) during the transfer, wait ≥15 s after the restart, reopen without toggling DTR/RTS, and report the boot reset reason.
   - Optional: short sha in PROJECT_VER and the V line; a release job publishing dashkit-firmware.bin plus .sha256.
3. Put /data/tools/dashkitd.py under version control.
4. Charging limits:
   - Map the taper. userChargeCurrentLimitMode looks like 2 = cold, 0 = normal, 3 = "Battery Almost Full" (seen once, at 81%); needs a full-session recording.
   - Follow-up PR for wording that matches the car.
   - Widen the no-mode fallback margin to about 5 °C (the pack was 4.25 °C under target at release).
   - Investigate 0x27D CP_dcChargeLimits: one constant frame on all 4 buses, so the station-limit flag is suspect.
5. hephaestusd bug: Panda.can_recv() got an unexpected keyword 'timeout_ms'. Not yet routed.
6. DashPilot: residual Activity leak (2 Activities after recreation); optional upstream PRs a–d; LeakCanary option (b).
7. PocketPilot: coordinated Kotlin bump or close dependabot #226; optional folding of isolated uids in battery_usage. *[PocketPilot session: details in TODO 1–2 above.]*
8. Battery follow-up:
   - Screen-off drain ~92 mAh/h vs ~65 baseline.
   - Confirm the Tesla BLE reconnects stay at 0.
   - Optional Samsung bug report on the batterystats counters.

### Working rules
- Pushes, PRs, merges, deletes and firmware flashing need the owner's confirmation in the owning session; relayed approvals don't count.
- Never put personal details (email, location) in commits or external requests.

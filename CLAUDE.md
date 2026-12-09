# PocketPilot repository notes

- Product spec: "PocketPilot: Repository and Technical Specification" (Claude Doc, https://claude.ai/code/artifact/8ae2c0d4-11bd-4f6c-96b3-166dc74130ae). Its section 2 module rules are enforced by `./gradlew checkModuleGraph`; update `ModuleGraphRules` and its test when adding a rule.
- Package root `app.pocketpilot`; Gradle paths mirror folders (`:core:policy`). New modules apply a `pocketpilot.*` convention plugin from `build-logic`, never AGP or Kotlin plugins directly.
- `core/model` and `core/common` are pure Kotlin: no Android, no other project dependencies.
- There are no product flavors: the app is the oss distribution (`app.pocketpilot.oss`). The pro and play flavors and their code (`PolicyProfile`, `Flavor`, `Availability`, the `sideload` flag) were removed; do not reintroduce per-distribution gating.
- Versions live only in `gradle/libs.versions.toml`. AGP, Kotlin and KSP are bumped together.
- Style is ktlint (`ktlint_official`, see `.editorconfig`); run `./gradlew ktlintFormat` before committing.
- Cloud sessions on the Builds environment have the Android SDK and can build Android modules locally; set `ANDROID_HOME=/opt/android-sdk` first or the gomobile bind fails. Other cloud environments cannot reach dl.google.com, so there Android modules only build in CI. Pure Kotlin modules can always be compiled locally.
- Library modules prefix their string and drawable resources with their module path (`feature_agent_`, `core_designsystem_`); lint fails otherwise.
- `capability/shizuku` also holds PocketPilot's own privileged process (`PrivilegedMain`, `PrivilegedStarter`, the adb client in `adb/`) and builds `libpocketpilot_adb` (pairing SPAKE2) with CMake against BoringSSL and libc++ prefab packages; like the other Android modules it builds only in CI or on the Builds environment.
- `core/automation` and `agent/runtime` hold the engine and run-state logic and are the main unit-test targets. `app/src/androidTest` runs on an API 35 emulator in CI ("Emulator tests"): launch and setup, the MCP server, rules and floating buttons. Shizuku, Samsung behaviour and real delivery apps are device-only (`@DeviceOnly`); they are checked through PocketPilot with the list in HANDOFF.md, "On-device tests (PocketPilot)".
- `network/ssh` holds the SSH servers for the "Run an SSH command" rule action; the client itself is Go (`network/gonet/go/ssh.go`), so it builds only in CI or on the Builds environment, but `go test ./...` in `network/gonet/go` runs its tests locally.

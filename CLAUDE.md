# PocketPilot repository notes

- Product spec: "PocketPilot: Repository and Technical Specification" (Claude Doc, https://claude.ai/code/artifact/8ae2c0d4-11bd-4f6c-96b3-166dc74130ae). Its section 2 module rules are enforced by `./gradlew checkModuleGraph`; update `ModuleGraphRules` and its test when adding a rule.
- Package root `app.pocketpilot`; Gradle paths mirror folders (`:core:policy`). New modules apply a `pocketpilot.*` convention plugin from `build-logic`, never AGP or Kotlin plugins directly.
- `core/model` and `core/common` are pure Kotlin: no Android, no other project dependencies.
- There are no product flavors: the app is the oss distribution (`app.pocketpilot.oss`). The pro and play flavors and their code (`PolicyProfile`, `Flavor`, `Availability`, the `sideload` flag) were removed; do not reintroduce per-distribution gating.
- Versions live only in `gradle/libs.versions.toml`. AGP, Kotlin and KSP are bumped together.
- Style is ktlint (`ktlint_official`, see `.editorconfig`); run `./gradlew ktlintFormat` before committing.
- Cloud sessions cannot reach dl.google.com, so Android modules only build in CI. Pure Kotlin modules can be compiled locally.
- Library modules prefix their string and drawable resources with their module path (`feature_agent_`, `core_designsystem_`); lint fails otherwise.
- `capability/shizuku` also holds PocketPilot's own privileged process (`PrivilegedMain`, `PrivilegedStarter`, the adb client in `adb/`) and builds `libpocketpilot_adb` (pairing SPAKE2) with CMake against BoringSSL and libc++ prefab packages; like the other Android modules it only builds in CI.
- `core/automation` and `agent/runtime` hold the engine and run-state logic and are the main unit-test targets. Shizuku, Accessibility and screen capture have only parser and command tests; their on-device behaviour is checked by hand (see the task suite).
- `network/ssh` holds the SSH servers for the "Run an SSH command" rule action; the client itself is Go (`network/gonet/go/ssh.go`), so it only builds in CI, but `go test ./...` in `network/gonet/go` runs its tests locally.

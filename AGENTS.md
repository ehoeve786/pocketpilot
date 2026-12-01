# PocketPilot agent guide

Read this file, then [CLAUDE.md](CLAUDE.md) and [README.md](README.md), before editing.

- [README.md](README.md) is the public product and build overview. Do not treat this file as a second copy of it.
- [CLAUDE.md](CLAUDE.md) holds the repository notes: module rules, build limits, resource prefixes, the privileged process, and where tests live. Follow it; do not rewrite it from here.
- Product and technical detail lives in the Claude Doc linked from [CLAUDE.md](CLAUDE.md) ("PocketPilot: Repository and Technical Specification"), not in this repo.
- Older product history is in [CHANGELOG.md](CHANGELOG.md).

## Purpose

PocketPilot is an Android app (`app.pocketpilot.oss`) that turns a phone into an MCP server AI clients can drive (Claude, ChatGPT, Gemini, and others) without root and without a tethered PC after setup. Access is Wireless debugging / Shizuku, Accessibility, and MediaProjection. Status is beta. License is Apache-2.0.

There are no product flavors. Debug builds add `.debug` and install beside release. Build requirements and Gradle tasks are in [README.md](README.md).

Shizuku and Accessibility control, remote access (Tailscale and WireGuard), the MCP server, Agent mode, and the automation engine are built. Remaining product work is tracked in the technical specification.

## Key layout

Gradle paths mirror folders (`core/policy` is `:core:policy`). The table matches [README.md](README.md); open that file for the one-line description of each module.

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

## Recent work

Already on `main` as of `b0e18ca` (1 Dec 2026). The pull requests below are the write-ups; this section is the short form.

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

## Known issues

As of after [#227](https://github.com/ehoeve786/pocketpilot/pull/227):

- Repo setting still required: Settings → Advanced Security → Dependency graph → **Automatic dependency submission → Disabled**. Leave Dependency graph and Dependabot on. The Go dependency-graph job is separate and stays enabled. Until that Gradle toggle is off, GitHub's managed `submit-gradle` job keeps failing with `LicenceNotAcceptedException` for the NDK, even though the repo-owned workflow succeeds.
- Open Dependabot alert: `logback-core` 1.3.16 via ktlint (see [#227](https://github.com/ehoeve786/pocketpilot/pull/227)).
- Remaining product work is tracked in the technical specification (Claude Doc linked from [CLAUDE.md](CLAUDE.md)), not in GitHub issues.
- Cloud agent VMs cannot reach `dl.google.com`. Android modules build in CI only. Pure Kotlin modules can be tested locally. See [CLAUDE.md](CLAUDE.md).
- On-device behaviour for Shizuku, Accessibility, and screen capture is checked by hand. Parser and command tests are what those modules have in CI.
- Optional, after installing a battery-fix build: Samsung Device care / the app's battery share over a new charge cycle (the "battery issue" count moves only after that cycle); Courier Open Runs and Uber text or tap rules; MCP with the server notification up. [#224](https://github.com/ehoeve786/pocketpilot/pull/224) also calls out a tap that waits for the screen to settle, pairing that reads the wireless-debugging code, and a countdown overlay that freezes with the screen off and catches up.

## Conventions

The non-negotiables are in [CLAUDE.md](CLAUDE.md). Short form:

- Package root `app.pocketpilot`. Gradle paths mirror folders. New modules apply a `pocketpilot.*` convention plugin from `build-logic`, never the Android Gradle Plugin or Kotlin plugins directly.
- No product flavors. The app is the OSS distribution (`app.pocketpilot.oss`); `FlavorModule` binds `PolicyProfile.OSS`.
- Versions live only in `gradle/libs.versions.toml`. AGP, Kotlin, and KSP are bumped together.
- Style is ktlint (`ktlint_official`, see `.editorconfig`). Run `./gradlew ktlintFormat` before committing.
- Library modules prefix string and drawable resources with the module path (`feature_agent_`, `core_designsystem_`). Lint fails otherwise.
- Prefer short, accurate commit messages and pull request descriptions.
- When forcing a transitive dependency version, also record checksums in `gradle/verification-metadata.xml`, including `.module` files when verification rejects them.
- Do not turn Automatic dependency submission back on. Fix the repo-owned workflow in `.github/workflows/dependency-submission.yml` instead.
- Battery: reduce always-on accessibility and polling work. Leave the app Unrestricted. Battery optimization stays off because automations, MCP, and overlays need the process to keep running.
- Every change to this repo must update `AGENTS.md` in the same commit and pull request before committing. Details are in the next section.

## How agents should work here

- Every change to this repo must update `AGENTS.md` in the same commit and pull request, before committing. Refresh recent work, key files, features, known issues, and conventions so this file still matches the tree.
- Read `AGENTS.md`, `CLAUDE.md`, and `README.md` before editing.
- Prefer unit tests in pure Kotlin modules (`core/automation`, `agent/runtime`, and the others named in [CLAUDE.md](CLAUDE.md)). Leave Android compilation to CI. `go test ./...` in `network/gonet/go` runs locally.
- For dependency graph and Dependabot work, use the repo-owned submission workflow. When the Gradle updater cannot edit a transitive coordinate, force the patched version and add verification checksums, as in [#227](https://github.com/ehoeve786/pocketpilot/pull/227).

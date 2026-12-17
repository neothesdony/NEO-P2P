# Contributing to NEO-P2P

First off, thanks for taking the time to contribute! 🎉

## Code of Conduct

This project follows the [Contributor Covenant Code of Conduct](CODE_OF_CONDUCT.md). By participating, you are expected to uphold it. In short:

- Be respectful and inclusive
- Focus on what's best for the community
- Show empathy towards other community members

Report unacceptable behavior as described in [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).

## How Can I Contribute?

### Reporting Bugs

1. Check if the bug has already been reported in Issues
2. Use the Bug Report template
3. Include:
   - Android version and device
   - Network carrier (Telkomsel, Indosat, XL, Tri)
   - Steps to reproduce
   - Expected vs actual behavior
   - Screenshots (if applicable)

### Suggesting Features

1. Check if the feature is already on the [Roadmap](ROADMAP.md)
2. Create a feature request issue
3. Explain:
   - What problem does this solve?
   - How should it work?
   - Why is it important for P2P trading?

### Code Contributions

#### Prerequisites
- Android Studio or IntelliJ IDEA
- **JDK 21** (pinned machine-wide; AGP 9.5.3 rejects newer JDKs — see `AGENTS.md`)
- compileSdk 37.2 / targetSdk 36, min SDK 26
- Gradle 9.9.4 (via `android/gradlew` wrapper)

#### Development Setup

```bash
# Clone
git clone https://github.com/neothesdony/NEO-P2P.git
cd NEO-P2P

# Build
cd android
./gradlew assembleDebug

# Install on device
./gradlew installDebug
```

#### Coding Standards

- **Kotlin**: Follow official [Kotlin Coding Conventions](https://kotlinlang.org/docs/coding-conventions.html)
- **Compose**: Use Material 3 components, prefer `Modifier` chains
- **Architecture**: MVVM + Clean Architecture (data/domain/ui layers)
- **DI**: Dagger Hilt for all dependency injection
- **Naming**: `FeatureNameScreen`, `FeatureNameViewModel`
- **Imports**: No wildcard imports, organize by layer (Android → Compose → Project)

#### Git Workflow

```
main              ← mainnet network invariant (committed NETWORK = "mainnet")
  └─ v0.x.y        ← release / QA branch (keeps the network it was cut for;
       │              e.g. the v0.5.0 testnet QA line)
       └─ feature/your-feature
       └─ fix/your-bugfix
```

1. Branch from `main` (or the current release/QA branch)
2. Commit messages: `type(scope): description`
   - `feat(escrow): add 2-of-3 multisig generation`
   - `fix(chat): decrypt crash on null session`
   - `docs(readme): update provider rotation section`
3. PR back to that base branch
4. Squash merge on approval

> **Network invariant:** the committed `NETWORK` value must be `mainnet` on
> `main` (the release line carries real funds); feature/QA branches keep the
> network they were cut for (e.g. the `v0.5.0` testnet QA line) — see `AGENTS.md`.

#### Testing

- Write tests for ViewModels and UseCases
- Integration tests for critical flows (escrow, chat)
- UI tests for screens using Compose Test Rule

```bash
# Run all tests
./gradlew :app:testDebugUnitTest

# Run instrumented tests
./gradlew connectedDebugAndroidTest
```

## Infrastructure Contributions

### Adding an RNS Transport Node

1. Deploy the `rns-transport` service (see `infrastructure/AGENTS.md` and `INFRASTRUCTURE.md`) on a VPS
2. Open port 42420 in the cloud firewall
3. Share `host:port` with users — they add it in Settings (transport nodes, live-apply)
4. Ensure the node config sets `announce_rate_target=1`, `announce_rate_grace=20`, `announce_rate_penalty=0` on every interface (REQUIRED — the Python rnsd default blocks app destinations)

> **Note**: The transport node is a packet ferry, not a trust anchor — traffic stays end-to-end encrypted and announces are signed, so more nodes = more reach, never less security.

### Adding a Fiat Method

1. Add entry to the `FiatMethod` enum in `NeoP2PConfig.kt` (the `:core` module)
2. Add icon mapping in UI screens
3. Update `FiatMethod.fromId()` if needed

## Security

**Do not** commit secrets, wallet private keys, or signing keys. Builds need no
embedded secrets — Phase 4 (2026-08-31) removed the TURN and WS-relay
credentials, and `BuildConfig` only sets `NETWORK`.

- The **fee wallet address is signature-protected** — a fork that changes it
  cannot create escrow, so do not repoint it.
- The arbitrator pubkey/peer id and the RNS transport node host/port are
  hardcoded constants in `NeoP2PConfig.kt` (the `:core` module). The headless
  arbitrator daemon itself lives in the local-only `:admind` module.
- Report vulnerabilities privately — see [SECURITY.md](SECURITY.md) (never in a
  public issue)

## Questions?

Open a discussion issue or join our community (link TBD).

---

*This project exists thanks to all the people who contribute.*

<p align="center"><img src="docs/assets/logo.png" alt="Phone DSH" width="200"></p>

> **Note:** The Chinese [README.md](README.md) is authoritative for the latest dual-platform architecture, core capabilities, and open hardware integration guides.

# Phone DSH — Jointly open-sourced by Xiaozhi & Tono AI Team

Run DeepSeek Harness, unmodified, on your phone.

**[Download for iPhone on the App Store](https://apps.apple.com/app/phone-dsh/id6828310755)**

[简体中文](README.md) · [Bot features](#bot-features) · [Android](#android-version) · [Architecture](docs/architecture.md) · [Protocol baseline & collaboration](spec/README.md) · [Protocol spec](spec/v1/README.md)

<p align="center">
  <img src="docs/assets/screenshot-bot-chat.png" width="260" alt="The main Bot chat on iPhone with the message composer at the bottom">
  <img src="docs/assets/screenshot-bot-info.png" width="260" alt="The Bot info page on iPhone with name, hairstyle, and hair color controls">
</p>

> The mascot is fan artwork of the DeepSeek assistant character, used as project branding. It is not an official DeepSeek asset, it is not covered by the MIT licence (see [NOTICE](NOTICE)), and this project is not affiliated with DeepSeek.

> **Unofficial project.** Phone DSH is not a DeepSeek product and has no affiliation, sponsorship or endorsement from DeepSeek. It depends on the official DeepSeek Harness and installs it through the official plugin contract.

## Bot features

After you configure a model provider on your iPhone, open the **Bot** tab to chat with the default assistant, 大肥鱼.

- **Chat and tasks.** Attach files and use cards in the conversation to answer questions, follow task progress, and receive results.
- **Multiple Bots.** Create and switch between Bots in the sidebar. Each Bot has its own name, appearance, conversation, and routines. Bots can leave messages for each other.
- **Tool approvals.** Approve or deny tool requests in the conversation. Open the Bot info page to review past decisions.
- **Memory.** Ask a Bot to save preferences and facts. On the Bot info page, you can view or delete that Bot's memories and clear memories shared by all Bots.
- **Routines.** Ask a Bot in chat to run a task on a schedule. You can pause or resume routines on the Bot info page. Regular runs wait until quiet hours end, and results can wait until the next conversation.

## What this project is for

Phone DSH is an **unofficial** host for DeepSeek Harness. The goal is not to wrap the Web UI; it is to make the phone a first-class runtime:

1. **Use the phone's resources for real.** The Worker runs in a Web Worker inside WKWebView on iOS or Android WebView; the native host owns the loopback origin, persistent log, model gateway, credentials, lifecycle, memory/thermal budgets and recoverable restarts. CPU, memory, background execution and OS scheduling participate — the phone is not a remote display.
2. **Cover everyday office work.** Documents, spreadsheets, slides, PDFs, mail drafts, calendars, contacts, file search, web search, code and data processing run through native tools and DSH plugins; artifacts land in the workspace, while permissions and credentials stay on the phone.
3. **Attach more hardware through connectors.** BLE and LAN connectors let devices (ESP32, Raspberry Pi, car head units, speakers, sensors) become another participant in the same DSH session. One device gets one fixed Session; device-origin messages carry an origin so the UI and model can distinguish "said by the person" from "said by the device"; monitoring is read-only by default and writes go through a capability gate.

These goals drive the split: **the native host owns phone resources and the security boundary, the Worker keeps DSH unmodified, and connectors bring devices into the same session.**

If DeepSeek ships an official phone DSH in the future, the host- and connector-layer capabilities built here are retained and plugged into that official baseline: fixed device Session mapping, origin-aware messages, read-only monitoring, the capability gate and the BLE/LAN adapter contract are independent of the current UI and do not need to be rewritten with it.


## What this is

DeepSeek Harness (DSH) ships a `webworker-runtime` that executes the harness inside a Web Worker. Phone DSH is the host side: a Swift SDK with system WebKit (WKWebView) on iOS, and a Kotlin host with Android WebView on Android. Both provide native phone services. The parts a WebView cannot own stay in the app process: the log, the origin, the credentials and the lifecycle.

The pinned release is in [`plugins/dsh-pin.json`](plugins/dsh-pin.json): DSH `0.2.2-rc.1`, commit `66491b05e3f05ad35bcdd4f6cd7ed26041d9e3db`. No DSH source tree is copied, vendored or modified. The Worker image is built from that checkout by driving DSH's own packer library from `plugins/scripts/pack-image.mjs`, with this repository's plugins staged beside it. The packer normalizes one built `dispose()` cleanup call in `dsh-file-reference-local`; the site is anchored and hashed in `sizes.json`, and `scripts/ci/no_dsh_patch.py` enforces the source boundary.

Without this split, the official DSH plugin tree (model adapters, tools, sub-agents, session persistence) would have to be reimplemented for a phone, or the phone would have to hand a WebView authority it cannot keep.

## Key properties

- **One loopback origin.** Page, static assets, image and overlay shards, the ordered WebSocket, `/v1/http` and the MCP endpoint share one `127.0.0.1` origin. The Worker uses ordinary same-origin `fetch` and a normal WebSocket; there is no custom URL scheme and no second server.
- **Durable workspace writes.** Every mutation the model makes is numbered with a persistent `mseq`, appended to a write-ahead log and acknowledged before it counts as durable. After a reconnect or restart the Worker replays from the last acknowledged number. Level 1 survives a process kill; level 2 (epoch close, `F_FULLFSYNC`, atomic manifest) puts an epoch on stable storage, so a power loss costs at most the unclosed epoch.
- **The API key never enters the Worker.** The model gateway asks the app's `CredentialProvider` for a credential scoped to the exact upstream host and path, injects it on the host side, and first strips inbound `authorization`, `proxy-authorization` and `x-pdsh-*` headers. The Worker only ever holds a placeholder. A redirect is re-credentialed only within the same scope.
- **Lifecycle the OS can interrupt.** Planned restarts at tool-call boundaries, background park/drain/resume with a 20 s drain window, memory and thermal budgets, and a handoff/reclaim facade backed by a durable non-secret intent. The host state machine fails loud and never silently reopens admission.
- **Self-built accelerators: xz-shell.** The read-only accelerators are our own Rust workspace (`shell/`), not a bundled external binary: ripgrep-compatible search, jq-compatible filters, tree-sitter parse/query and the `phone`/`ctx` host bridge, behind a hand-written C ABI (`include/xzshell.h`) that is linked as `PDSHShell.xcframework`. The same workspace also produces the WASI jq engine the Worker runs. Every command is read-only by construction (a mount-table sandbox rejects anything outside `/dsh/workspace` and `/dsh/home`), bounded in output, and cancellable.
- **Executor inversion.** `bash`, `git`, `python3` and the file tools run inside the Worker on the in-memory VFS, so their writes are ordinary workspace mutations. Only read-only accelerators (`rg`, `jaq`/`jq`, `ts-parse`, `ts-query`, and `phone`/`ctx` when a bridge exists) cross into the app process, and only when the host advertised them.

## Architecture

![Phone DSH architecture. The native host and Web Worker share a loopback origin. The host connects to model providers and remote MCP servers.](docs/assets/architecture-en.svg)

The app and the Worker meet at one origin. The page and static assets are served over HTTP; side effects travel over one ordered binary WebSocket (`VFS`, `EXEC`, `JOURNAL`, `API`, `LIFECYCLE`, `CONSOLE`, `FENCE` and the rest); requests to model providers and remote MCP servers use the host's `/v1/http` gateway. The WAL is the recovery log, never a second writer: while the Worker runs, its in-memory VFS is the authority. See [docs/architecture.md](docs/architecture.md) for the persistence model, the frame contract and the failure modes.

### Phone, Worker, and device plane

![Device plane. A BLE or LAN connector links peripherals to the native host. Each device reuses its own fixed DSH session.](docs/assets/device-plane-en.svg)

The connector reports device state. The phone shows each device session in a read-only view, separate from regular chats, and distinguishes device events from user messages. Device writes require a capability grant.

## xz-shell

The accelerators the Worker is allowed to hand to the app process are a Rust
workspace of our own, in [`shell/`](shell/README.md). Nothing is generated or
copied into the Apple build: `pdsh-ffi` exports a hand-written C ABI
(`shell/include/xzshell.h`, checked against the exports by a test) and the
Swift host links `PDSHShell.xcframework` built by `shell/build-apple.sh`.

| Crate | What it provides |
|---|---|
| `pdsh-core` | mount-table path sandbox, read-only VFS, cancellation, bounded output, limits, host bridge, command registry and capability JSON |
| `pdsh-rg` | `rg`, ripgrep-compatible read-only search |
| `pdsh-jaq` | `jaq` and its `jq` alias |
| `pdsh-ts` | `ts-parse` and `ts-query` (tree-sitter) |
| `pdsh-phone` | `phone` and `ctx` host-bridge accelerators |
| `pdsh-all` | the complete production registry the host advertises |
| `pdsh-jaq-wasm` | the jq-compatible engine the Worker runs under WASI |

It is deliberately **not** a general shell: `bash -c` and every command that can
write the workspace stay inside the Worker, and the host advertises only the
names it can actually execute. The opt-in link keeps that boundary visible:
build with `bash shell/build-apple.sh` and link with `PDSH_WITH_XZSHELL=1`;
without the artifact the SDK advertises no accelerators at all.

## Quick start (iOS)

All commands run from the repository root unless stated otherwise.

### Requirements

| Requirement | Notes |
|---|---|
| Xcode 26 with a Swift 6.3+ toolchain | recorded builds use Xcode 26.5 and Swift 6.3.2 |
| XcodeGen | `brew install xcodegen`; regenerates `examples/probe-app/PhoneDSHProbe.xcodeproj` |
| iOS 17+ (the SwiftPM package also builds for macOS 14) | `project.yml`, `Package.swift` |
| Node.js ≥ 24.9, npm and pnpm | plugins, Worker image, pinned DSH build |
| A DSH checkout at the pinned commit | built locally, never committed |
| Rust stable and Apple targets (optional) | only for the accelerator XCFramework |

### 1. Fetch and pin the DSH checkout

```bash
export PDSH_DSH_CHECKOUT="$PWD/../deepseek-harness"
git clone https://github.com/deepseek-ai/deepseek-harness "$PDSH_DSH_CHECKOUT"
git -C "$PDSH_DSH_CHECKOUT" checkout 66491b05e3f05ad35bcdd4f6cd7ed26041d9e3db
(cd "$PDSH_DSH_CHECKOUT" && export CI=true LEFTHOOK=0 && pnpm install --frozen-lockfile && pnpm build)

mkdir -p "$HOME/.config/phone-dsh"
echo "$PDSH_DSH_CHECKOUT" > "$HOME/.config/phone-dsh/dsh-checkout"
(cd plugins && npm ci)
node plugins/scripts/dsh-checkout.mjs --verify
```

`--verify` fails when HEAD differs from the pin, when a tracked file is modified, when an untracked file exists under a path the packer reads, or when the build artifacts are missing. `PDSH_DSH_CHECKOUT` overrides the per-machine file; the path is never committed.

### 2. Stage the Worker bundle

`examples/probe-app/Bundle/worker/` is not committed, and the host refuses to start without it.

```bash
bash scripts/ci/build-web-dist.sh --source "$PDSH_DSH_CHECKOUT" \
  --store /tmp/phone-dsh-pnpm-store
examples/probe-app/scripts/copy-bundle-assets.sh \
  --checkout "$PDSH_DSH_CHECKOUT" --force
```

The copy step builds the Worker image, adds the CPython and jq WASI artifacts unless you pass `--without-python` / `--without-jq`, verifies the checkout against the image source, and records provenance. The Web distribution holds the complete DSH page; the app's native surface does not open it.

### 3. Build and run the probe app

```bash
cd examples/probe-app
xcodegen generate

# Simulator
xcodebuild -scheme PhoneDSHProbe \
  -destination 'generic/platform=iOS Simulator' \
  build CODE_SIGNING_ALLOWED=NO

# Device: replace the placeholder bundle id in project.yml first,
# then sign with your team.
xcodebuild -scheme PhoneDSHProbe \
  -destination 'generic/platform=iOS' \
  -allowProvisioningUpdates DEVELOPMENT_TEAM=YOUR_TEAM_ID build
```

The generated `PhoneDSHProbe.xcodeproj` is intentionally not committed. Simulator reports are labelled `ios-simulator` and are not device evidence.

### 4. Run the gates

```bash
bash scripts/ci/check.sh --list
bash scripts/ci/check.sh --only phone-plugins,phone-image,phone-sdk
bash scripts/ci/check.sh        # every stage
bash scripts/ci/smoke.sh        # desktop, real WKWebView, scripted model
bash scripts/ci/sim.sh          # iPhone 17 Pro simulator, four gated JSON reports
```

Stages are `phone-spec`, `phone-plugins`, `phone-image`, `phone-sdk`, `phone-no-dsh-patch`, `phone-hygiene`, `phone-license`, `phone-modules`, `phone-gate-contracts` and `phone-xcode-resolve`. A skipped optional stage makes the run exit `INCOMPLETE` (exit 2), never `PASS`. The catalog-driven real-model batch is separate:

```bash
eval "$(node scripts/ci/model-env.mjs)"   # exports PDSH_MODEL_*, prints no key
bash scripts/ci/scenarios.sh --upstream real
```

## Android version

The iPhone app can also connect to Android devices over LAN ADB and to configured remote hosts over SSH/SCP. See [Android ADB](docs/android-adb.md) and [SSH/SCP](docs/native-ssh.md).

The Android version lives in [`android/`](android/README.md) and supports **Android 8.0 (API 26) and later**, with a native Kotlin and Jetpack Compose interface. It shares the DSH Worker, TypeScript plugins, Rust kernel and host/Worker contracts with iOS. The Worker runs in Android WebView; the native host owns loopback networking, the WAL, model gateway, credentials and lifecycle, with Rust capabilities exposed through JNI.

The native interface includes session content, goal/task input, file browsing, model-provider configuration, the plugin inventory and settings, and continues to follow the iOS baseline. Developers can build the example APK or integrate the host through the `com.phonedsh:lib:0.1.0` AAR.

### Design choice: the iOS implementation, focused on light office work

Android does not introduce a second way of running DSH; it follows the iOS implementation. The DSH Worker runs in the system WebView, the native host owns resources, credentials and the security boundary, and sessions, tool orchestration, context and the WAL behave as on the iOS baseline. The reason is the phone's main use case: **light office work** — documents, spreadsheets, PDFs, calendar, contacts, file organisation, web search and light data processing. These fit in the in-WebView Worker plus the host's read-only accelerators (`rg`, `jq`, tree-sitter and friends) and do not need a resident full Linux environment, which keeps memory, storage and battery use at a level a phone can sustain.

When a task really needs a full Linux userland (for example compiling, running a build or a test toolchain), the session calls up **Ubuntu** on demand: the Agent issues an `ubuntu` request inside the session, the host asks the user for consent, then hands that one command to a local Ubuntu environment as an asynchronous job and returns its output and artifact files. Ubuntu is requested per session and discarded after use; it does not run or stay mounted otherwise. It is only where that command executes — DSH itself and the session state never move into it, and the host seals the app's internal session and storage directories while a build runs. See the [local mounted runtime (Ubuntu) design](docs/design/android-local-build-runtime-2026-11-01.md) (Chinese).

**Current status, stated plainly:** Android now runs a real local Ubuntu on the minimal path — Termux's proot build (with the SIGSYS handling the app's seccomp filter requires) runs from `nativeLibraryDir`, and the Ubuntu Base 24.04.5 arm64 rootfs is downloaded on first use after user consent (about 30 MB, about 150 MB unpacked, pinned SHA-256); `ubuntu run` output says `backend=proot`. `ubuntu run -- uname -a` has been verified to really execute on an API 35 arm64 emulator (see the [receipt](docs/receipts/android-ubuntu-proot-slice.md)). Not yet included: installing a toolchain such as gcc with apt and compiling, artifact retrieval (`ubuntu fetch`), rootfs management in settings, network isolation, and physical-phone / 16 KB device verification; sources and licences of proot and the rootfs are in [NOTICE](NOTICE). If the proot assets are missing or not executable, the boot probe reports the command unavailable with a reason instead of registering an `ubuntu` command that cannot run; the mock is used only by the JVM tests. iOS has no such path yet; the page-bridge methods `ubuntu.exec / status / fetch` are still marked not implemented in [`spec/v1/bridge.md`](spec/v1/bridge.md) §12.

- [Android build and module guide](android/README.md): toolchain bootstrap, Gradle modules, AAR consumption and test commands (Chinese).
- [Worker assets and WebView requirements](android/engine/README.md): Worker bundle packaging and runtime requirements (Chinese).
- [Current verification receipt](docs/receipts/android-pr22-alignment/owner-core-final.md): debug/release APK, AAR and R8 consumer builds, plus selected native interactions on an API 35 ARM64 emulator, have been verified. Physical phones, live model providers, a 16 KB page-size runtime and complete iOS interaction/pixel alignment remain unverified; PR14 stays Draft.

## Repository map

The tree is deliberately asymmetric. The root holds the Swift reference implementation (the
baseline), the platform-independent contract and runtime sit in the middle, and the Android host is
one adaptation tree that follows the contract. A symmetric `apple/ + shared/ + android/` split is
not used: it would suggest the two hosts are peers, which they are not, and it would rewrite
hundreds of paths for no semantic gain.

| Zone | Path | What lives there |
|---|---|---|
| **Baseline** (Swift, the reference) | `Sources/PhoneDSH*` | Swift host modules: `Wire`, `Log` (WAL), `Loopback`, `Gateway`, `Controller`, `Engine`, `Shell`, `AgentCore`, and the `PhoneDSH` facade |
| | `examples/probe-app/` | The reference iOS UI and the probes that produce device evidence |
| | `Tests/` | Swift unit, probe, kill, smoke and scenario suites |
| **Shared** (platform independent) | `spec/v1/` | Host↔Worker contract: frames, WAL, exec, handoff, budgets, the page↔host bridge, gateway security, trajectory normalisation, golden vectors |
| | `spec/host/v1/` | Host-side contract: AgentHarness, session events, device envelope, receipts, capabilities |
| | `spec/platform/` | The machine-readable platform divergence whitelist and its `baseline: not-applicable` channel |
| | `spec/ui/v1/` | UI interaction specification and the single-source design tokens |
| | `spec/tools/` | Cross-tree invariants that no single contract tree can check alone |
| | `plugins/` | Worker-side TypeScript: entry, channel client, DSH plugins, phone profile, image packer, `dsh-pin.json`, and the M99 ES-target compatibility gate (the **runtime** WebView baseline is different: see `android/engine/README.md`) |
| | `shell/` | Rust accelerators built into `PDSHShell.xcframework`, plus `pdsh-wire` and `pdsh-wal`: the shared format and recovery kernel |
| **Adaptation** (Kotlin, follows the contract) | `android/` | Kotlin/Jetpack Compose host, example app, publishable AAR, JNI adapters and test tooling; see the Android guide and verification receipt above |
| **Tooling** | `scripts/ci/` | Local gates: `check.sh`, `smoke.sh`, `sim.sh`, `scenarios.sh`, `probes.sh` |
| | `docs/` | Architecture, probe runbook, the device connector contract, the Android module map and the security checklist |

## Documentation

- [docs/architecture.md](docs/architecture.md): implemented capabilities, persistence model, credentials, budgets and known limits.
- [docs/functional-test-plan-2026-10-28.md](docs/functional-test-plan-2026-10-28.md): native-surface test matrix (Chinese).
- [docs/runbook-probe.md](docs/runbook-probe.md): build the artifacts, run the probe package and the smoke, read the reports.
- [spec/v1/README.md](spec/v1/README.md): the normative host/Worker contract and golden vectors.
- [CONTRIBUTING.md](CONTRIBUTING.md): the rules a change has to satisfy.

## Security and privacy

- **Keys.** The SDK's model-settings store keeps model credentials in the Keychain through `KeychainModelProviderSecretStore` (`kSecClassGenericPassword`). MCP header values, the independent web-search key and the handoff reclaim token each have a dedicated Keychain service. The per-launch loopback token stays in memory.
- **Egress.** The gateway allow-list is the union of `allowedModelHosts` and `egressAllowHosts`; an empty model list denies every upstream. MCP access is granted per exact scheme/host/port/path, never `*`. The Worker never opens an outbound socket of its own; every external request goes through the host's `/v1/http` and is checked there.
- **What leaves the device.** Prompts, tool results and model requests go directly from the phone to the provider you configure; there is no relay service. Requests to MCP servers you add go to those servers. Workspaces, the WAL and session records stay in the app container under `Library/xl/<workspace_id>/`. The example app sets `DSH_TELEMETRY_DISABLED=1` for the Worker, and this repository adds no analytics or crash reporting.
- **What does not leave.** The API key, the loopback token, MCP header values and the reclaim token are injected by the host. The Worker sees placeholders only. MCP auth headers are injected for the exact URL and redacted from host-managed error bodies.

There is no `SECURITY.md` in the repository yet. To report a vulnerability, use GitHub's private security advisory flow: **Security** tab → **Report a vulnerability**. Do not open a public issue containing a key, token or exploit.

## Status and limitations

A PASS belongs only to the source commit, built artifacts and environment named in its receipt. This tree does not include a current-source receipt for the end-to-end gates.

| Area | Status |
|---|---|
| Desktop smoke (real WKWebView, scripted model) | historical gate on an earlier revision; a rerun on the current source is not recorded here |
| iPhone 17 Pro simulator gate (`sim.sh`) | historical simulator gate; simulator evidence only |
| Full 56-scenario real-model batch (`scenarios.sh`) | NOT_RUN on the current source; needs a real key and a source-bound receipt |
| Physical iPhone (signing, install, real provider, background) | NOT_RUN; no device evidence, so throttling, JIT, jetsam, Lockdown Mode and background scheduling stay NOT_VERIFIED on device |
| Remote handoff peer | facade and in-process tests exist; a deployed remote DSH peer over real transport is NOT_RUN |
| Hosted GitHub Actions | currently off (billing), so no CI badge is shown; `.github/workflows/ci.yml` is kept and the same gates run locally |
| Complete DSH Web UI in the app | removed: the app ships only the native SwiftUI shell; the Worker image still carries the DSH page the Worker boots from |
| Native accelerators | opt-in: `PDSH_WITH_XZSHELL=1` plus a built `shell/dist/PDSHShell.xcframework`; without it the SDK advertises nothing and fails loud |
| Lockdown Mode | the local Worker is disabled and reported; there is no in-app workaround |

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Zero DSH source patches is a hard rule; contract changes update `spec/v1` and the golden vectors together; every change keeps the local gates green.

## License

MIT. See [LICENSE](LICENSE). © 2026 Xiaozhi & Tono AI Team.

Third-party components in the Worker image are listed in [plugins/THIRD_PARTY.md](plugins/THIRD_PARTY.md) and [shell/THIRD_PARTY.md](shell/THIRD_PARTY.md). This is a community project, not affiliated with or endorsed by DeepSeek.

## Community

**QQ group: 714985308**. Join to discuss Phone DSH usage, Android/iOS development and issues. Search for the group number in QQ or scan the QR code below.

<p align="center"><img src="docs/assets/qq-group-714985308.png" alt="Phone DSH community QQ group QR code, group number 714985308" width="320"></p>

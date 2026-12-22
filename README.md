# CodexCredits

Android and Windows share the same Rust/Tauri 2 backend and TypeScript UI. The Android build reads its Java sources from `mobile/android/`. Six files were imported unchanged from [android-codex-tools at `7055017`](https://github.com/ChrisTorng/android-codex-tools/tree/7055017ca542b66db8716b458ab8534aa563ebc8/app/src/main/java/com/christorng/androidcodextools). The original Android signing key was migrated to this repository's Actions secret during v2.0.12. MIT license.

## Windows layout

Default small **portrait window (430 × 760)**, resizable down to 340 × 520. Closing the window hides it to the system tray; the background monitor and enabled triggers continue while the process is alive. Quit from the tray stops them. Starting a second process focuses the existing tray app instead of spawning duplicate monitoring or trigger loops. No server or .NET runtime; Windows requires the system WebView2 runtime.

The four tabs reproduce the Android UI hierarchy and Chinese captions: **● 狀態 / ◷ 排程 / ▥ 歷程 / ⚙ 設定**. All quota percentages and historical readings show **remaining percent, not used percent** (`100 - backend.used_percent`). The confirmed five-hour curve is blue, unconfirmed observations are grey, and the weekly curve is orange. Solid lines show sampled remaining quota, dashed lines show the confirmed window’s ideal target. Missing samples leave gaps. History separates yesterday/today and events.

The status page contains the five-hour and weekly cards, next schedule, manual trigger, Banked Reset, and third-party Global Reset history: last verified reset, elapsed days and historical median (no next-reset forecast). The schedule page contains Off / Auto after reset / Custom anchor + follow-up mode, actual next in-process event, weekly/default anchor editors and today/tomorrow overrides. Settings contain ChatGPT browser OAuth PKCE with refresh, theme (system/light/dark), sample interval (10/15/30/60 minutes), and private optional ntfy topic generation/testing.

## App name and upgrades

Both Android and Windows display **Codex Credits** (app launcher, header, notifications and tray/shortcut names). Source version: **2.0.32**. Check the published APK mirror VERSION.txt or Release for the actual available build; a source commit alone does not update the APK. Android retains package ID `com.christorng.androidcodextools` and Windows retains app identifier `com.christorng.codexcredits` and the internal NSIS product name `CodexCredits`, preserving in-place upgrades and existing data.

## Downloads and verification

- **Windows:** [Windows GitHub Actions builds](https://github.com/ChrisTorng/CodexCredits/actions/workflows/windows.yml) provide `CodexCredits-Windows-v<version>-x64.zip` with portable `CodexCredits.exe`, the versioned `CodexCredits_<version>_x64-setup.exe` and documentation. Prefer the installer for Windows notifications. CI checks that the installer name contains the version.
- **Android:** [Signed Android build workflow](https://github.com/ChrisTorng/CodexCredits/actions/workflows/android-signed.yml). The [APK direct-download mirror](https://raw.githubusercontent.com/ChrisTorng/CodexCredits/apk-download/CodexCredits-Android.apk) is updated by the [APK mirror workflow](https://github.com/ChrisTorng/CodexCredits/actions/workflows/android-apk-mirror.yml) after signature and digest verification. Do not assume the mirror is the newest build until its workflow succeeds.

### Android background access

On Android, Settings → Android 背景排程 shows exact-alarm authorization, battery-optimization exemption, background restriction, power-saving mode, last received alarm, backup job and sampling attempt. Its buttons open the real Android system settings. On Samsung devices also check Battery → Background usage limits (exclude Codex Credits from sleeping/deep sleeping apps); other vendors may have a different background/auto-start menu. These vendor-specific settings cannot all be detected from the public Android APIs. A user-selected alarm starts a temporary execution service where Android permits it, otherwise a network-constrained system job; neither is an always-on polling service. Sampling intervals are targets, not guaranteed wake times; Doze, force-stop, connectivity and vendor policies may delay work. After force-stop, reopen the app.

GitHub Actions checks TypeScript, chart tests, Rust unit tests, Windows Release/NSIS and Android compilation. **A successful CI run is not proof of live account actions, wake/sleep behavior, Windows native notifications or Android device behavior.** Those require real-device acceptance tests.

## Safety and execution

- OAuth access and refresh tokens use OS secure credentials segmented to avoid the Windows Credential Manager 2,560-byte UTF-16 per-secret limit.
- The app does **not** auto-start credit-consuming requests with default settings. The initial scheduling mode is Off. Switching to Auto/Custom requires an explicit confirmation in the UI.
- Manual trigger consumes a minimal Codex request only after explicit user confirmation. The app rechecks quotas before calling it and avoids starting an already-confirmed active five-hour window.
- Automatic scheduling only operates in the running process, unlike Android AlarmManager. No Task Scheduler, JobScheduler, background service or delayed catch-up after sleep/shutdown. The countdown uses actual backend five-hour reset rather than blindly adding five hours.
- Banked Reset consumption requires user confirmation or explicit one-shot arming and is revalidated server-side immediately before use. The chosen Banked Reset one-shot arming state is retained in SQLite across app restarts, but is **never executed while the app is stopped**. It is cleared before a redemption attempt to prevent duplicate redemption if a network response is ambiguous.
- ntfy has no hard-coded topic and is off by default. It only accepts private `https://ntfy.sh/<topic>` URL configuration.
- ChatGPT Codex backend endpoints are not a guaranteed public stable API. Service compatibility, account entitlements, and applicability of service rules remain subject to change.

## Known platform differences / remaining parity checks

Unlike Android, Windows does not use Android exact alarms / Doze exemptions. Windows native notifications use the Tauri notification plugin and require an **installed Windows app** (NSIS setup supplies the Start Menu identity). A portable EXE does not have the required Windows app registration, so native toast delivery is not guaranteed even if the OS permission check reports granted. The Settings page checks plugin notification permission automatically and requests permission when needed; a manual test is not required to configure notifications. Windows Focus Assist and system notification policy can still suppress visual banners. Optional ntfy is also available. The in-process Windows timer is best-effort and cannot execute while asleep or after Quit. A complete pixel-accurate Android Canvas rendering is not claimed; visual components reproduce the original layout, colors, and information semantics using HTML and ECharts.

The desktop app supports the original core scheduling decisions, day overrides and banked operations, but live account-level side effects and edge cases still require end-to-end regression testing. See [the behavior parity matrix](docs/ANDROID_PARITY.md).

## Windows development

Install Node.js 22+, Rust MSVC and Microsoft C++ Build Tools / Windows SDK:

```powershell
npm install
npm run tauri dev
cargo test --manifest-path src-tauri/Cargo.toml
npm run tauri build -- --no-bundle
```

Copyright (c) 2026 ChrisTorng. MIT license.

## UI startup and persisted history

The system theme is applied on first paint and follows live OS theme changes. On startup the UI reads one saved SQLite snapshot (usage, history and events) before refreshing the online usage. The Rust `snapshot()` retrieves the scheduling engine state under a single mutex acquisition, avoiding the Windows self-deadlock introduced in v2.0.20.

SQLite history and configuration normally persist through in-place upgrades. Android's legacy import remains for older installations; the previous v2.0.5 sample cutover is a one-time data correction. The Android bridge continues using native alarms and background scheduling. The [signed APK workflow](https://github.com/ChrisTorng/CodexCredits/actions/workflows/android-signed.yml) validates the original signing identity; never put signing materials in source, artifacts or logs.

## Scheduling acceptance

The weekly schedule supports fixed anchors or continuous reset-based resume. Today/tomorrow overrides can use an independent anchor or begin at the earliest valid reset; existing active windows and planned follow-ups constrain the earliest possible start. Three missed-anchor policies control same-day recovery. Tests cover conflicting anchors, continuous schedules, cross-midnight chains, pending verification and SQLite state restoration.

Live Codex requests, Banked Reset redemption, OAuth, Android alarm delivery and Windows wake/sleep behavior must still be validated on actual devices. See [Android parity and acceptance checklist](docs/ANDROID_PARITY.md).

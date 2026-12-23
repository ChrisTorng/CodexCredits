# CodexCredits agent instructions

This is the **only maintained** repository for the cross-platform Codex Credits app: `ChrisTorng/CodexCredits`.

## Scope and tooling

- Maintain all **product source code** exclusively in `ChrisTorng/CodexCredits`.
- **Original signing-key migration completed 2026-10-30:** temporarily signed and encrypted the old cached keystore using one-time workflows, migrated the original key to the **new** repo Actions Secret, verified independent signing in [CodexCredits run 41057160230](https://github.com/ChrisTorng/CodexCredits/actions/runs/41057160230), then removed the temporary old-repo workflows in commit `239000c9`. The legacy repo is a historical reference. The Android build uses only Java sources in this repository's `mobile/android/` directory. Keep the legacy signing cache as backup until separate retention and recovery planning.
- Use OpenAI's official GitHub plugin for repository work, **never** request GitHub Repo Creator for this existing repository.

## Unified branding and upgrade requirements

- User-visible name on Android and Windows is `Codex Credits`: installed-app display name, Android launcher, WebView header/title, desktop tray menu, Windows shortcuts, notifications.
- Repository and portable EXE keep the spelling `CodexCredits`.
- Android application ID **must remain** `com.christorng.androidcodextools`; keep the native Java package/JNI ABI, original AlarmManager/JobScheduler, credentials, schedule and usage history.
- Original Android signer SHA-256: `177f5e3fed59854e4203dafe13490a75c2438b37731ff0e7af7acbfe45a8e679`. Strictly increase versionCode with each APK release.
- Windows identifier `com.christorng.codexcredits` and internal NSIS `productName: CodexCredits` remain unchanged to preserve the installed path/upgrade identity; use the supported NSIS `installerHooks` macro to rename visible Start Menu/desktop shortcuts and the uninstall registry DisplayName, plus the window title and tray text.
- Never delete user data or suggest uninstall/clear-data merely to rename.

## Android signed APK distribution

- The original private Android keystore has been securely migrated into `ANDROID_UPGRADE_KEYSTORE_BASE64` in **this** repository. It was verified against signer SHA-256 `177f5e3fed59854e4203dafe13490a75c2438b37731ff0e7af7acbfe45a8e679` and used for a complete signed APK build in [run 41057160230](https://github.com/ChrisTorng/CodexCredits/actions/runs/41057160230). The original signing cache in the legacy repo remains emergency backup only.
- **v2.0.13 signed APK** (10,259,047 bytes), SHA-256 `c203b35688595659d7ccb73a20a5e723bf993a794f604b43a3bf2ef3b3fe7438`, was uploaded as [Actions artifact 12988947200](https://github.com/ChrisTorng/CodexCredits/actions/runs/41078554804/artifacts/12988947200). [Mirror run 41079960885](https://github.com/ChrisTorng/CodexCredits/actions/runs/41079960885) verified the artifact digest and pushed it to `https://raw.githubusercontent.com/ChrisTorng/CodexCredits/apk-download/CodexCredits-Android.apk`. `VERSION.txt` confirms `source_repo=ChrisTorng/CodexCredits`.
- For future versions update `.github/workflows/android-signed.yml` and `.github/workflows/android-apk-mirror.yml` together (versionCode, APK name, artifact name) and validate via successful signed build and mirrored download. Do not require work in the old repo.
- The workflow verifies the actual signer, application ID, versionCode, and JNI methods. Confirm the workflow and artifact are successful before sharing an Android installation link.
- Historical download failure: direct GitHub Release asset URLs stalled at 'Downloading...' in the ChatGPT Android in-app browser; a sandbox APK once showed 'Library file not found'. The user previously succeeded by opening the specific successful signed GitHub Actions run and downloading the artifact. Prefer that precise run URL once available. Do not present an old APK mirror as the current version.
- Don't claim an unsigned/other-key APK is installable over the old app. Verify every new version has the original signer SHA-256, package name and strictly increased Android versionCode; existing on-device app data still needs real-device regression testing.

## Windows

- `.github/workflows/windows.yml` runs TypeScript/Rust tests and builds portable `CodexCredits.exe` and NSIS setup.
- Windows native toasts require the installed package identity; the portable EXE is not a reliable native-toast substitute.
- Preserve cross-platform functional parity through the shared UI and Rust backend. Real account actions, native alarms, tray behavior and sleep/wake require device-specific regression tests.

## Joint releases
- Every change to the product is delivered as a **paired Android and Windows version**; update package.json, Cargo.toml, Android/Windows Tauri configs and workflow versionCode / filenames together.
- Validate the original Android keystore fingerprint and signature compatibility, run the Android signed-release workflow, and verify both Android and Windows workflow artifacts before distributing.
- A successful compile-only Android job is not a signed deliverable. Keep the same app ID to preserve install upgrades and user data.

## UI correctness (Android and Windows)
- Canonical icon: **transparent** twin loops, cyan at lower left and gold at upper right with colored center dots; never replace it with a letter C or white square. Regenerate PNG/ICO using `python scripts/prepare_app_icons.py` before native packaging. The header uses `src-tauri/icons/brand.svg`.
- The status card lists every available Banked Reset by expiry. The action uses **one** credit and the dialog describes only the earliest-expiring credit; backend redemption must select that same credit, irrespective of API list order.
- Global Reset forecasts that are already in the past are not future predictions. Do not show stale 24h/48h percentages; clearly distinguish observed elapsed time from historical average/median.
- History chart guide times follow the effective daily schedule and configured 5-hour continuations. Plot ideal five-hour lines only for confirmed quota windows or recorded successful triggers, not unexecuted scheduled future windows.

## Windows installation and instant startup
- Keep the Windows executable and NSIS installer icons aligned with the transparent original twin-loop artwork. Run `scripts/verify_windows_icons.py` against the actual built PE files to check their embedded **16px and 32px** images, not just Explorer's large thumbnail. Explicitly brand NSIS `installerIcon` and `uninstallerIcon`.
- An existing NSIS installation of an older version must upgrade **in place**; do not make uninstall-first the default. Keep the same bundle identifier, install directory, shortcuts, uninstall key and saved `app_data_dir/codexcredits.sqlite3`. Never remove user settings/history as part of an upgrade.
- On cold start, restore the latest SQLite sample/snapshot and display status/history immediately. Begin online quota refresh in the background and append the new observation when it arrives. Clearly mark restored data as an older sample until refreshed, and block usage actions on stale data.

## Android-only releases and device-neutral behavior (2026-12-23)
- Automatic Windows CI was restored at the user's request on 2026-12-23; update shared version metadata and preserve the automatic build/release checks. Signed Android release includes compile/tests; do not also trigger redundant unsigned compilation on main. For a published APK, mirror from the verified Release and digest rather than retaining a duplicate Actions artifact.
- Android Back dismisses the top app dialog without changing its data; from secondary tabs it returns to the app's home, and only root Back delegates to the OS. Use AndroidX Back and Android standard alarm/power/settings APIs, not OEM-specific integrations or assumptions. First clean unauthenticated launch opens Settings and begins browser OAuth once; cancellation, expiry or explicit sign-out remain retryable without automatic redirect loops. Test with a clean Android-sized browser and mocked IPC, and report real-device/login separately.

## Delayed 5h confirmation and history (2026-12-23)
- Persist the request-in-flight identity and verification/retry deadline before a scheduled POST; while pending, only GET quota. Preserve earliest stable reset evidence across all polls. Decrement an automatic continuation exactly once, atomically with clearing pending state and saving the next confirmed reset. Sampling, foreground return and OS repair must not bypass the retry timestamp or resend an unconfirmed request. A completed Codex response alone does not prove a new 5h window.
- Status and history use line-only charts, with no area fill or symbols and true gaps left blank. Keep all retained local history available; initially show yesterday and today at the bottom of a vertically scrollable date list. Instantiate only visible charts and one adjacent day on either side; dispose offscreen canvases, preserve the viewed date across refreshes, and make touch tooltips tap-based so vertical swipes actually scroll.

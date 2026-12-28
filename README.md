# Codex Credits

<img src="docs/project-preview.webp" width="360" alt="Project preview" />

v2.0.37 實際介面中的額度歷程與排程範例，使用合成資料，未連接任何真實帳號。

監看 ChatGPT Codex 剩餘額度與排程的 Android／Windows 應用程式，採用共用 Rust / Tauri 2 與 TypeScript 介面，資料存於本機 SQLite。

## 下載

- Android：[最新版 APK](https://raw.githubusercontent.com/ChrisTorng/CodexCredits/apk-download/CodexCredits-Android.apk)（原簽章，可覆蓋安裝）。
- Windows：[最新版安裝程式或可攜版](https://github.com/ChrisTorng/CodexCredits/releases/latest)；需要 WebView2，若需原生通知請使用安裝程式。
- [正式版本](https://github.com/ChrisTorng/CodexCredits/releases)

## 功能

- 五小時與每週剩餘額度、按日往回捲動的實際用量歷程、週期及上次 Global Reset。歷程保留所有尚未清理的本機資料，只繪製可見與相鄰日期。
- 有尚未到期的 Global Reset 公告，且期限早於目前週重置時，週圖改為紫色 Global Reset 目標。從目前剩餘量開始，依實測 15.6%／5h 的平均上限及當前 5h 剩餘量推估可達目標；若來不及用完，期限處顯示估計剩餘量。這是規劃參考，不代表官方固定換算。公告逾期未確認時恢復正常週圖，並保留待確認公告，直到來源更新。未啟動五小時視窗時，可直接從圖中開始。
- 確認已觸發的五小時週期以藍色實線表示，未確認為灰色；虛線為確認週期的目標，缺少取樣時留白。
- 關閉／重置後自動／自訂錨點與接續排程，支援今天、明天覆寫及錯過錨點的處理。
- 手動觸發與 Banked Reset 預設須確認；自動排程預設關閉。每次操作前重新核對額度；已送出的排程請求在確認期間只查詢用量，確認後才扣減接續次數。
- 手機在圖表外左右滑動可跟手切換頁籤，圖表內左右滑動查看時間位置；短拖曳復位，歷程保留垂直捲動。
- 首次啟動時開啟 ChatGPT OAuth 登入；取消後可從設定重試。支援繁體中文／English（預設跟隨系統，可在設定即時切換；各裝置獨立）、系統／淺色／深色主題、取樣間隔及選用的私人 ntfy 通知。
- 選用[跨裝置同步](docs/CROSS_DEVICE_SYNC.md)：同一帳號的額度、歷程與排程，電腦在線時優先更新，手機備援；同步失敗仍可獨立執行。設定頁顯示實際版本。
- Android：設定頁顯示精確鬧鐘、電池最佳化、背景限制及最近鬧鐘／備援工作狀態，可前往系統設定。使用 Android 標準 API；個別裝置可能另有額外背景限制，依系統設定調整。省電、網路或強制停止可能延遲排程；強制停止後須重新開啟。
- Windows：關閉視窗縮至系統匣，Quit 結束排程；睡眠或關機期間不會執行。

帳號權益與 Codex 服務端 API 可能變動；不保證排程準時、服務相容性及實機通知。保留既有裝置與 App 資料，避免清除資料或解除安裝。

## 開發

Node.js 22+、Rust；Windows 需要 MSVC / SDK。

```powershell
npm install
npm run tauri dev
cargo test --manifest-path src-tauri/Cargo.toml
npm run tauri build -- --no-bundle
```

[Android 簽章建置](https://github.com/ChrisTorng/CodexCredits/actions/workflows/android-signed.yml) · [驗證清單](docs/ANDROID_PARITY.md)。CI 通過不代表實際帳號操作或裝置喚醒均已驗證。

## 授權

[MIT License](LICENSE)。

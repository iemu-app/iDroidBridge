# 把工作移到 iOS（host offload）

狀態：規劃（2026-11-28）。推播與網路 shim 排在 1.0.1。

guest 只留 Android 框架的介面（provider、service、HAL 的形狀），實際的工作由 iOS 做，結果經主機服務（vsock 5562，`../protocol/host-services.md`）交給 guest。guest 少跑一個程序，就少一份開機 CPU 和記憶體，iOS 的實作通常也比 guest 裡的好（硬體加速、系統的語音與地圖、背景執行）。

## 已經在 iOS 的

| 功能 | iOS 端 | guest 端 |
|---|---|---|
| WebView | WKWebView | `org.idroid.webview` |
| 影片編解碼、AAC | VideoToolbox、AudioToolbox | Codec2 HAL |
| 定位、地理編碼 | Core Location、MapKit | `org.idroid.host` 的 "gps"、"network" 提供者與 `Geocoder` |
| 鍵盤 | iOS 鍵盤 | `HostKeyboard` |
| 通知、正在播放、子母畫面 | UserNotifications、MediaPlayer、AVKit | `org.idroid.host` |
| 生物辨識 | LocalAuthentication | 指紋 HAL |
| 相機、照片、Quick Look、分享、剪貼簿 | AVFoundation、PhotoKit、QuickLook、分享表單、UIPasteboard | `org.idroid.host` |
| 網路連線、時間、時區 | host sockets、系統時鐘 | kernel、`kernarium_time_zone` |

## 推播（FCM），1.0.1

- **iOS 端**：做 device check-in，維持 MCS 長連線（`mtalk.google.com:5228`），收下訊息、回 ack。協定照 Chromium 的 GCM client（BSD）重新實作，不搬 microG 的程式碼。
- **guest 端**：
  - 註冊（`FirebaseMessaging.getToken`，送給 `com.google.android.gms` 的 REGISTER）仍由 microG 處理，microG 只在 app 第一次註冊時啟動。
  - microG 的推播連線（`gcm.TriggerReceiver`、McsService）關掉。
  - `org.idroid.host` 從 microG 取得 check-in 的 android ID 與 security token 交給 iOS 端，訊息到達時由它發 `com.google.android.c2dm.intent.RECEIVE` 給目標 app。`com.google.android.c2dm.permission.SEND` 是 `signature|privileged`，privileged 的 `org.idroid.host` 在允許清單裡加上它就能發。
- **背景**：iOS 不讓 app 在背景維持 socket。要在 iDroid 沒在跑時收到推播，需要一個代為維持 MCS 連線、以 APNs 喚醒 iDroid Emu 的中繼（可自架），iOS 的通知擴充把訊息顯示成通知，點開後送進 Android app。
- **待查證**：
  - microG 的 settings provider 能不能讓 `org.idroid.host` 讀到 check-in 資料（權限）。
  - persistent ID 與選擇性 ack 的處理。
  - 只在前景時收、背景時改走中繼，兩者怎麼交接。

## 網路 shim，1.0.1

guest 的連線本來就經 host sockets 由 iOS 路由，guest 裡的網路堆疊只需要讓 Android 框架與 app 看到一致的結果。

- **拿掉**：netd、wpa_supplicant、Wi-Fi HAL、VPN（`VpnDialogs` 與 VPN 服務）、CaptivePortalLogin、PacProcessor、ProxyHandler、NetworkStack 的連線驗證。
- **ConnectivityService 看到的網路**：一個永遠驗證通過的網路，計量與否取自 host（`network.state`）。傳輸類型維持 Wi-Fi，讓「只在 Wi-Fi 下載」的 app 照常運作。
- **一定要保留**：
  - 每個 app 的 INTERNET 權限：現在由 netd 更新 BPF 的 uid 表，shim 要接手。
  - DNS：bionic 的 `getaddrinfo` 經 netd 的 `dnsproxyd`，shim 要提供它，轉給 iOS 解析。
  - `ConnectivityManager`、`NetworkCapabilities`、`LinkProperties` 的結果，需與現在相同。

## 候選

| 功能 | iOS 端 | guest 端 | guest 省下的 |
|---|---|---|---|
| 文字轉語音 | AVSpeechSynthesizer（系統語音） | TTS 引擎 | eSpeakNG |
| 語音辨識 | Speech | `RecognitionService` | — |
| 拼字檢查 | UITextChecker | `SpellCheckerService` | — |
| 列印 | AirPrint（UIPrintInteractionController） | `PrintService` | BuiltInPrintService、PrintRecommendationService |
| 下載 | URLSession 背景下載（app 進背景也能繼續） | DownloadManager | DownloadProvider 的連線 |
| 文字分類 | NaturalLanguage、NSDataDetector | `TextClassifierService` | ext.services 的模型 |
| 密碼、通行金鑰 | ASAuthorization（iCloud 鑰匙圈） | Credential Manager／Autofill 提供者 | — |
| 聯絡人、行事曆 | Contacts、EventKit | sync adapter | — |
| Health Connect | HealthKit | Health Connect 資料來源 | — |

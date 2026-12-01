# 把工作移到 iOS（host offload）

狀態：規劃（2026-11-28）。推播與網路 shim 排在 1.0.1。

guest 只留 Android 框架的介面（provider、service、HAL 的形狀），實際的工作由 iOS 做，結果經主機服務（vsock 5562，`../protocol/host-services.md`）交給 guest。guest 少跑一個程序，就少一份開機 CPU 和記憶體，iOS 的實作通常也比 guest 裡的好（硬體加速、系統的語音與地圖、背景執行）。

## 已經在 iOS 的

| 功能 | iOS 端 | guest 端 |
|---|---|---|
| WebView | WKWebView | `app.iemu.idroid.webview` |
| 影片編解碼、AAC | VideoToolbox、AudioToolbox | Codec2 HAL |
| 定位、地理編碼 | Core Location、MapKit | `app.iemu.idroid.host` 的 "gps"、"network" 提供者與 `Geocoder` |
| 鍵盤 | iOS 鍵盤 | `HostKeyboard` |
| 通知、正在播放、子母畫面 | UserNotifications、MediaPlayer、AVKit | `app.iemu.idroid.host` |
| 生物辨識 | LocalAuthentication | 指紋 HAL |
| 相機、照片、Quick Look、分享、剪貼簿 | AVFoundation、PhotoKit、QuickLook、分享表單、UIPasteboard | `app.iemu.idroid.host` |
| 網路連線、時間、時區 | host sockets、系統時鐘 | kernel、`kernarium_time_zone` |
| 文字轉語音 | AVSpeechSynthesizer（系統語音） | `app.iemu.idroid.host` 的 TTS 引擎 `HostSpeech` |
| 簡訊、電話、郵件連結 | UIApplication.open | `app.iemu.idroid.host` 的 `LinkActivity` |

## 推播（FCM），1.0.1

- **iOS 端**：做 device check-in，維持 MCS 長連線（`mtalk.google.com:5228`），收下訊息、回 ack。協定照 Chromium 的 GCM client（BSD）重新實作，不搬 microG 的程式碼。
- **guest 端**：
  - 註冊（`FirebaseMessaging.getToken`，送給 `com.google.android.gms` 的 REGISTER）仍由 microG 處理，microG 只在 app 第一次註冊時啟動。
  - microG 的推播連線（`gcm.TriggerReceiver`、McsService）關掉。
  - `app.iemu.idroid.host` 從 microG 取得 check-in 的 android ID 與 security token 交給 iOS 端，訊息到達時由它發 `com.google.android.c2dm.intent.RECEIVE` 給目標 app。`com.google.android.c2dm.permission.SEND` 是 `signature|privileged`，privileged 的 `app.iemu.idroid.host` 在允許清單裡加上它就能發。
- **背景**：iOS 不讓 app 在背景維持 socket。要在 iDroid 沒在跑時收到推播，需要一個代為維持 MCS 連線、以 APNs 喚醒 iDroid Emu 的中繼（可自架），iOS 的通知擴充把訊息顯示成通知，點開後送進 Android app。
- **待查證**：
  - microG 的 settings provider 能不能讓 `app.iemu.idroid.host` 讀到 check-in 資料（權限）。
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
| 語音辨識 | Speech | `RecognitionService` | — |
| 拼字檢查 | UITextChecker | `SpellCheckerService` | — |
| 列印 | AirPrint（UIPrintInteractionController） | `PrintService` | BuiltInPrintService、PrintRecommendationService |
| 下載 | URLSession 背景下載（app 進背景也能繼續） | DownloadManager | DownloadProvider 的連線 |
| 文字分類 | NaturalLanguage、NSDataDetector | `TextClassifierService` | ext.services 的模型 |
| 密碼、通行金鑰 | ASAuthorization（iCloud 鑰匙圈） | Credential Manager／Autofill 提供者 | — |
| 聯絡人、行事曆 | Contacts、EventKit | sync adapter | — |
| Health Connect | HealthKit | Health Connect 資料來源 | — |

## 把 guest 的程式編成 host 原生碼

開機時 guest 的 CPU（r52，Mac 4 顆 vCPU，開機後 57 秒，共 39 秒）約 65% 在 Java（system_server 10.2、SystemUI 5.9、桌面 2.5、zygote 1.9、其他 app 約 5 秒），約 28% 在原生程式（SurfaceFlinger 2.4、ubd 的 I/O 1.4、HWC 1.0、init 與 ueventd 1.6、軟體編解碼 0.8、logd、Gatekeeper、adbd、audioserver、servicemanager、installd 各 0.3–0.5 秒），其餘是 kernel。

### 三條路

| 做法 | 適用 | 要改的程式 | 速度 |
|---|---|---|---|
| A. 搬到 guest 外：host 跑實作，guest 留代理 | 介面窄、不和其他程序共用記憶體的服務 | 沒有：用 AOSP 能在 host 建置的原始碼，加一層轉送 | 原生 |
| B. 原始碼 AoT：同一份 C/C++ 編成 host 碼，位址仍是 guest 的，留在原本的程序裡 | 任何原生函式庫與 daemon（libc、libhwui、Skia、Mesa、SurfaceFlinger、binder） | 沒有：換一個編譯後端（2026-11-27 的原型：LLVM pass，差分 69 萬次 0 失敗） | 原生的 1.5–3 倍 |
| C. Java 編成 host 碼：dex2oat 加一個產生 host 碼的後端（guest 的堆積、frame 與 stack map 維持 guest 的格式） | system_server、SystemUI、桌面與 app 的 Java | 沒有改 Java；ART 的編譯器後端是新的大工程 | 接近原生 |

### A 的盤點

| 元件 | 介面 | 現成的部分 | 開機省下 | 難處 |
|---|---|---|---|---|
| KeyMint、Gatekeeper、SharedSecret、SecureClock | AIDL，不傳 fd | Cuttlefish `secure_env`（可建 darwin）與 guest 的 `keymint/remote`、`gatekeeper/remote` | 自動螢幕鎖的 scrypt 約 0.6 秒（在關鍵路徑上）與兩個程序 | 見 `keystore.md` |
| DNS | dnsproxyd socket | 網路 shim（1.0.1） | netd 與 DnsResolver | 每個 app 的 INTERNET 權限 |
| 軟體編解碼（VP8／VP9／AV1／Opus／Vorbis／FLAC） | Codec2 | H.264／HEVC／AAC 已在 host；libvpx、dav1d、libopus 是可攜的 C | 播放時的 CPU，開機無 | 緩衝區在 guest 記憶體，由 host 直接讀寫 |
| logd | socket | — | 約 0.4 秒 | logcat 與 adb 要照常 |
| SurfaceFlinger、audioserver、HWC | binder（非穩定介面）、共用記憶體、fence | — | 約 3.5 秒 | 等於重寫整合層；改走 B |
| init、ueventd、apexd、vold、servicemanager、zygote | 掛載、裝置節點、binder 本身 | — | — | 必須在 guest |

A 最多省下開機 CPU 的一成左右，其中對開機時間影響最大的是 scrypt。

### 固定的編譯流程

- **A**：
  - 每個 release 在建置機上匯出 Soong 的 module 圖（`m json-module-graph`），從中取出指定 module 的 host 變體的原始碼、旗標與相依。
  - 由一支產生器轉成 iOS 與 macOS 的 CMake target，作法同 Mesa 的 `generate-mesa-venus-port.py`；清單照 `tools/aot/libraries.txt` 的樣子列出要搬的 module。
  - 實作以 libbinder 的 RPC binder 在 vsock 上提供原本的 AIDL 介面。guest 端用一個通用的轉送程序，向 servicemanager 註冊同名服務、轉送交易，不傳 fd 的介面都適用。
- **B**：
  - 建置機上用同一份 Soong 圖把指定 module 編成 bitcode。
  - Mac 上以 LLVM pass 產生 host 碼，和上游 AoT 一樣用頁面雜湊綁定、打包成 framework，讓清單裡的函式庫改走原始碼版本。
- **C**：ART 的 arm64 後端的變體，在 dex2oat 時產生 host 碼，打包方式同 B。

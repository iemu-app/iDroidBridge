# 把工作移到 iOS（host offload）

狀態：規劃（2026-11-28）。推播排在 1.0.1，網路 shim 排在 1.0（2026-12-05）。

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

## 盤點（2026-12-05，以 r89 量測）

每個留在 guest 的元件付三份成本：guest 的硬碟（解壓後）、guest 的記憶體（開機後 60 秒的 PSS），以及 iOS 端 AoT 包裡它的翻譯（原生程式約放大 5–7 倍，Java 的 oat 約 2–3 倍；AoT 包共 947 MB，Java 佔 627 MB，原生佔 468 MB）。甲＝在 iOS 端自己實作或從原始碼重新編譯，乙＝直接接 iOS 元件。

| 元件 | 做法 | guest 硬碟 | guest 記憶體 | AoT | 功能 | 難度 | 排程 |
|---|---|---|---|---|---|---|---|
| Mesa：Virgl GL 驅動（`venus_gallium_dri.so`）與 Venus Vulkan 驅動（`vulkan.virtio.so`） | 甲：路線 B 原始碼重編，仍走 virtio-gpu | 不變 | 不變 | 54 MB | 不變，變快；體積不一定變小 | 中高：Mesa 本身的互動面窄（loader 的進入點、libc 與 libdrm 的呼叫、TLS 裡的 GL context、和 host 共用的 ring），難在第一次建好路線 B 的建置流程、編譯器與執行環境；約 2–4 週 | 1.0.1 |
| 軟體編解碼（VP8／VP9／AV1／Opus／FLAC 等，`media.swcodec`） | 甲：host 編 libvpx、dav1d、libopus | 12 MB | 17 MB | 31 MB | 不變，變快 | 中：guest 端沿用 Codec2 HAL 交給 host 的做法（H.264／HEVC／AAC 已是），host 端移植這些函式庫；約 1–2 週 | 1.0.1 |
| 金鑰（keystore2、KeyMint、Gatekeeper） | 甲：Cuttlefish `secure_env` 重新編譯，Secure Enclave 包金鑰 | 小 | 18 MB | 25 MB | 不變，開機少約 0.6 秒 | 高：安全敏感、既有 guest 的金鑰要搬移或重建、vsock 上的 RPC binder；約 2–4 週 | 1.1 |
| 網路（NetworkStack、netd、wpa_supplicant、Wi-Fi HAL 與服務） | 甲：網路 shim | 25–40 MB | 49 MB | 33 MB | app 看到的 API 不變 | 高：ConnectivityService 的 NetworkAgent、DNS 代理、每個 app 的 INTERNET 權限、WifiManager 的回報、VPN；約 2–4 週 | 1.0 |
| 推播的長連線（microG 的 MCS） | 甲：iOS 端的 GCM client | — | microG 常駐的部分 | — | 背景要靠中繼 | 中高：重寫 MCS 協定、和 microG 的 check-in 交接；背景另需自架中繼；約 2–3 週 | 1.0.1 |
| AdServices 與電話的開機映像（`boot-framework-adservices`、`boot-telephony-common` 等） | 只編譯開機用到的方法 | 36 MB | — | 91 MB | 不變；開機要 A/B | 中：由 AoT 的覆蓋清單產生開機映像的 profile，改用 speed-profile；約 2–4 天 | 1.0 |
| 選檔案（SAF） | 甲：host 原生的選擇畫面直接讀 /sdcard，guest 端以 IDroidHost 回傳授權，內容仍由 ExternalStorageProvider 提供；iCloud Drive 等 iOS 來源走系統選擇器 | DocumentsUI 9 MB | 選檔時的程序 | — | 選資料夾、長期授權、新建、多選、MIME 篩選都照 Android；其他 Android app 提供的檔案來源要另外列給 host | 中：約 1–2 週；拿掉 DocumentsUI 也會拿掉 Android 桌面上的「檔案」，由 host 的檔案瀏覽器取代 | 1.0.1 |
| libhwui（含 Skia） | 甲：路線 B，與 Mesa、bionic 字串函式、scudo 一起編 | 不變 | 不變 | 49 MB | 不變，變快 | 中（路線 B 建好之後）：約 1–2 週 | 1.0.1 |
| SurfaceFlinger 與 libbinder、libgui、librenderengine | 甲：路線 B，整組一起編 | 不變 | 不變 | 44 MB 以上 | 不變 | 中高：約 2 週 | 1.0.1 |
| libart | 路線 C（手寫組語、SIGSEGV 檢查、userfaultfd GC 不適合 B） | — | — | 52 MB | — | 高 | 1.1 |
| Java（SystemUI、services、framework…） | 路線 C：ART 的新編譯後端產生 iOS 原生碼 | 數百 MB | — | 627 MB | — | 高：以月計 | 1.1 |
| TalkBack | 乙：VoiceOver 讀寫 Android 的無障礙樹，映像拿掉 TalkBack | 100 MB | 開啟時才有 | — | 少數直接檢查 TalkBack 套件的 app 看得出差別 | 中高：guest 無障礙服務增量匯出樹、host 端的無障礙容器與動作對應、輸入框、WebView；約 2 週 | 1.0（與 VoiceOver 橋接同一版） |
| 列印 | 乙：IDroidHost 的 PrintService 收 Android 產生的 PDF，交給 AirPrint | 小 | 15 MB | — | 非 AirPrint 印表機、進階印表機能力；Android 的列印對話框還在 | 低中：約 3–5 天 | 1.0.1 |
| 下載（DownloadProvider） | 混合：DownloadProvider 留在 guest 負責語意，傳輸交給 URLSession 背景下載 | — | 25 MB（與其他共用程序） | — | 見下方 | 中：改 DownloadProvider（路線 p0012），交接續傳與完成；約 1–2 週 | 1.0.1 |
| 鬧鐘 | 乙：AlarmKit | — | — | — | 只對應 `setAlarmClock`，沒有 app 自己的響鈴畫面 | 中：要拿到所有鬧鐘而不只下一個（framework 小 patch）、響鈴後喚醒 iDroid 送出 app 的 intent；約 1 週 | 1.0.1 |
| 聯絡人、行事曆 | 乙：Contacts、EventKit，當作唯讀帳號 | — | 22 MB | — | 寫入對不上 | 中高：資料模型對應與變更追蹤；約 2 週 | 1.0.1 |
| 文字辨識（ext.services） | 乙：NSDataDetector、NaturalLanguage；通知排序與智慧回覆關掉 | 10 MB | 21 MB | — | 辨識種類較少 | 低中：約 3–5 天 | 1.0.1 |
| 語音辨識 | 乙：SpeechAnalyzer | — | — | — | 大致對應 | 中：約 1 週 | 1.0.1 |
| 拼字檢查 | 乙：UITextChecker | — | — | — | 沒有文法建議 | 低：約 2–3 天 | 1.0 |
| 密碼、通行金鑰 | 乙 | — | — | — | iOS 只給 iDroid 自己網域的帳密，幾乎做不成 | — | 不做 |
| Health Connect | 乙：HealthKit | 6 MB | — | — | 權限只能給整個 iDroid | 高 | 1.1 以後 |
| 開機後常駐不退的 Java 程序（Settings、PermissionController、photopicker、statementservice、KeyChain、SimpleDeviceConfig） | 開機不叫起、用完收掉、iDroid 進背景前收掉 | — | 137 MB | — | 下次用到要冷啟動 | 中：逐一找出開機觸發點，回收腳本改成長期運作，host 進背景時通知 guest；約 3–5 天加 A/B | 1.0 |
| 音訊 APEX 裡的 sound eraser 效果（TFLite 模型） | 砍 | 45 MB | — | — | 少數明確使用它的 app | 低：約 1–2 天 | 1.0 |
| gpuservice | 砍 | 2.3 MB | 2 MB | — | GPU 統計、`dumpsys gpu`、開發者選項的 ANGLE 開關 | 低：約 1 天 | 1.0 |
| 開發工具（vim、bash、simpleperf、curl、bpftool、mkfs.erofs） | 保留（2026-12-05 決定） | 約 30 MB | — | — | — | — | — |
| RenderScript 編譯器（libLLVM_android、libbcc、bcc、ld.mc） | 砍 | 約 8 MB（壓縮後） | — | — | 自訂 RenderScript kernel 的舊 app 會失敗；內建效果照常 | 低 | 1.0 |
| gfxstream 的 GLES 編碼器（`libGLESv2_enc` 等，Cuttlefish 帶入、用不到） | 砍 | 約 2 MB | — | — | 無 | 低 | 1.0 |
| statsd | 待查 system_server 少了它會不會出錯 | — | 3 MB | 13 MB | — | 待查 | 1.0.1 |
| storaged | 保留：StorageManagerService 設定儲存時呼叫它而不檢查 null | — | 1.5 MB | — | — | — | — |
| 簡訊、電話 | 乙：`sms:`、`tel:` 連結交給 iOS；Android 的簡訊堆疊已移除（r67） | — | — | — | iOS 不讓 app 收發簡訊 | — | 已做 |

### 乙的語意落差

- **通知**：只鏡像標題、內文、圖示、分組，點開與清除雙向同步。對不上的：常駐與進度通知（iOS 只有即時動態，最長 8 小時）、自訂版面、按鈕與直接回覆（guest 被暫停時無法執行，只能先打開 iDroid）、每個頻道的設定（iOS 只有 iDroid 一組）、每個 app 的數字徽章、定時消失。最大的落差是 iDroid 被暫停時 Android 不會產生通知，要靠推播中繼。
- **下載**：URLSession 在 iDroid 被暫停甚至結束時都會繼續，網路類型限制可以對應。對不上的：只在充電或閒置時下載、使用者從 iOS 滑掉 iDroid 時下載會被取消、完成的檔案要等 guest 下次執行才交給 app、沒有進度通知。只有用 DownloadManager 的 app 受惠。

### 共用資料夾的鎖（基礎建設）

host 要寫 guest 的檔案時才需要：darwinfs 把 guest 的檔案鎖轉成 host 端的總鎖（guest 程序之間仍由 guest kernel 仲裁，因為整個 iDroid 是 iOS 上的一個程序，Darwin 沒有以開檔為單位的 POSIX 鎖）；host 持鎖時 guest 的 `open` 照 Linux lease 的語意等待（`O_NONBLOCK` 時回 `EWOULDBLOCK`），放鎖時讓 guest 丟掉那個檔的快取；和「檔案」app 等其他 iOS app 則用 `NSFilePresenter` 協調。SQLite 的 WAL 資料庫仍然不能共用，因為它靠 mmap 的共享記憶體協調。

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

## 網路 shim，1.0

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

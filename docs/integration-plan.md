# 深度整合開發計畫

iDroid 在 iOS 26 以上（Metal 4，A14／M1 以後）以 App Store 版本執行 Android（LineageOS 24 / Android 17），不使用 JIT。整合的方向是 WSL1 式的：網路與檔案直接使用 iOS 的，系統服務盡量交給 iOS，效能靠 AoT 與繪圖路徑最佳化。

## 原則

- 先完成不需要 root 的版本；KernelSU 放在最後。
- 不做電話相關功能，也不做聯絡人同步。
- 儲存架構：唯讀的壓縮映像（EROFS）加上 darwinfs；overlayfs 只在需要時才用。不做磁碟加密，也不做首次開機解密。
- guest 送到 iOS 端的任何訊息都視為不可信的資料；iOS 端只做使用者看得到、可以拒絕的事（開分享面板、開網址）。

## 1.0 範圍

發佈：側載版（2026-11-22 決定）。1.0 用 UML kernel，以 release 記錄的原始碼版本滿足 GPL；自有 kernel 與 App Store 上架改到 1.1（UML 的 Linux kernel 是 GPLv2-only，沒有 App Store 例外，見 iDroid `docs/10-distribution.md`），UML 版本當回歸測試的基準（ground truth）。必須實機驗證的項目放進 DeviceChecker，Simulator 能驗的在 Simulator 驗。

1.0 包含（全部已確認）：

| 類別 | 項目 |
|---|---|
| 主機服務 | 圖片、影片、音訊、PDF、Office 文件交給 iOS Quick Look；通知；定位；網路狀態對齊 iOS；Share Extension（從其他 iOS app 分享進 Android）；震動（Android 的 Vibrator HAL 交給 iOS Core Haptics） |
| 影音 | MediaCodec 音訊走 AudioToolbox（並依授權拿掉 FDK AAC 與 H.264／HEVC 軟體編解碼器）；ClearKey 播放；全螢幕影片的 iOS 子母畫面 |
| WebView | W1～W4（WKWebView 取代 Chromium WebView）與內建瀏覽器 |
| Google 服務 | microG |
| 映像 | 精簡預裝 app；release 記錄本倉庫的版本（GPL 對應原始碼） |
| 產品 | 品牌：app 名稱、圖示、bundle ID |
| 效能 | host 層級 AoT：系統映像裡的熱門原生程式碼（libc、libart、libhwui、Mesa、boot oat 等）在 Mac 上預先改寫成 iOS 原生碼，簽進 app。自 r51 起用上游 Andarium 1.1 的改寫器（Python 直接改寫 A64，單元翻譯器已移除，見 `aot.md` 的「路線決定」） |
| 精簡（2026-12-05 決定） | 開機後常駐不退的系統 app（Settings、PermissionController、photopicker、statementservice、KeyChain、SimpleDeviceConfig）開機時不叫起、用完收掉、iDroid 進背景前收掉；拿掉音訊 APEX 裡的 sound eraser 效果（45 MB）；拿掉 gpuservice；拿掉 RenderScript 的執行期編譯器（libLLVM_android、libbcc、bcc、ld.mc，內建效果照常）與用不到的 gfxstream GLES 編碼器；AdServices 與電話相關的開機映像只編譯開機用到的方法。開發工具（vim、bash、simpleperf 等）與 storaged 保留 |
| 主機服務（2026-12-05 加入） | 網路 shim（原排 1.0.1，見 `host-offload.md`）；拼字檢查交給 iOS 的 UITextChecker |
| 無障礙（2026-12-05 決定） | VoiceOver 橋接（TalkBack 在同一版拿掉）：IDroidHost 的無障礙服務把 Android 的無障礙樹交給 host，VoiceOver（以及語音控制、切換控制、全面鍵盤操作）直接讀寫 Android；映像拿掉 TalkBack |
| 驗證 | app 寫入自己的 `Android/data`、`Android/obb`（✅ Simulator：r34，`/sdcard` 與 `/data` 都是 darwinfs，檔案出現在「檔案」app，擁有者與 SELinux 標籤以 xattr 保存）；實機測試 |

不做：
- Widevine（Google 專有、只授權給認證廠商；用別台裝置的憑證等於規避 DRM）。
- 快速啟動（記憶體快照，下次直接進桌面）：評估不可行。桌面時間點的狀態有兩塊存不下來：SurfaceFlinger、SystemUI、桌面與每個 app 的 GPU 狀態在 host 的 Vulkan／Metal 驅動裡，無法序列化；system_server、keystore 等在記憶體裡的 /data 狀態，裝過 app 以後就和硬碟對不上，硬要用會蓋掉較新的資料。能避開這兩者的快照點只剩 SurfaceFlinger 與 /data 之前，省不到開機時間的一成；改以縮短開機時間處理。

1.0.1（設計見 `host-offload.md`）：
- 推播由 iOS 端維持 FCM 連線，`app.iemu.idroid.host` 把訊息送給 app；microG 只在 app 註冊推播時啟動。
- 下載：DownloadProvider 留在 guest，傳輸交給 URLSession 背景下載；鬧鐘：`setAlarmClock` 交給 AlarmKit。
- 選檔案：host 原生的選擇畫面直接讀 /sdcard，guest 回傳授權，拿掉 DocumentsUI。
- 軟體編解碼（VP8／VP9／AV1／Opus／FLAC 等）改在 host 執行，拿掉 `media.swcodec`。
- 列印交給 AirPrint；聯絡人與行事曆以唯讀帳號接 iOS；文字辨識交給 NSDataDetector 與 NaturalLanguage；語音辨識交給 SpeechAnalyzer。
- 原始碼重編（路線 B）：Mesa（仍走 virtio）、libhwui、SurfaceFlinger 一組。
- 查證 statsd 能否停用。

1.1：
- 自有 kernel 取代 UML，App Store 上架。
- iphotofs。
- WebView 的 WB3（網頁上的手勢與巢狀捲動：下拉更新、收合工具列）與 WB4（`draw()`／`capturePicture()`、透明背景、無障礙與自動填入），2026-12-04 決定。
- Java 與 libart 編成 iOS 原生碼（`host-offload.md` 的路線 C），2026-12-05 決定。
- 安全基礎設施：KeyMint、Gatekeeper 移到 host，以 Secure Enclave 與鑰匙圈為根；guest 有 root 也讀不到金鑰、偽造不了認證權杖；使用者可以匯入自己的金鑰、把金鑰認證接到自己的 PKI（設計見 `keystore.md`）。不做外流 keybox。

## 架構

| 元件 | 位置 | 內容 |
|---|---|---|
| guest kernel | Kernarium `kernel/`，UML Linux 6.18 | darwinfs、host sockets、鏡像主機網路（`hostlink0`），bridge ABI 31 |
| iOS runtime | Kernarium `darwin/`、`Kernarium/Runtime` | runtime API 31：boot request 選擇 host sockets 與共用儲存空間目錄 |
| iOS app | Kernarium `Andarium/` | `HostServices`、`GuestTextInputView`、`SharedStorageWatcher`、儲存模型 |
| Android 映像 | Kernarium `android/lineage-24` 加本倉庫 `overlay/`（`vendor/idroid`） | `app.iemu.idroid.host`、SELinux、init 腳本 |
| 主機服務通道 | vsock port 5562 | 協定見 `../protocol/host-services.md` |

## 項目與狀態

狀態：✅ 完成並驗證　🟡 程式完成、待驗證　❓ 不確定是否已可用　🔵 已定案、未開始（標「1.0」的屬於 1.0）　⚪ 構想

### 網路

| 項目 | 狀態 | 說明 |
|---|---|---|
| guest 的 TCP／UDP 走 iOS socket（含監聽：127.0.0.1 僅本機，0.0.0.0／:: 對網路開放） | ✅ Mac／🟡 iOS | multicast、綁定網卡的 socket 留在 guest 自己的協定堆疊，出不了 guest |
| ping、traceroute（ICMP datagram socket） | ✅ Mac | |
| Andarium 預設開啟 host sockets（network；帶 ADB TCP 的自動化啟動仍為 loopback） | 🟡 | runtime API 31；`KERNARIUM_ANDROID_ADB_TCP=埠` 取代 `KERNARIUM_HOST_FORWARD` |
| 移除 SLiRP：guest 鏡像 iOS 的網路 | ✅ Mac／Simulator／🟡 iOS | kernel 的 `hostlink0` 以 DHCP 把 iOS 主要網卡（Wi-Fi／乙太網路／行動網路）的位址租給 `virt_wifi` 的 `wlan0`，iOS 換網路時 Wi-Fi 重連；行動網路或低數據模式時標成計量；Android runtime 不再連結 libslirp、GLib；r34 起。換網路重連與計量待實機 |
| 其他 iOS 網卡鏡像給 Termux 查詢（en0、pdp_ip0、utun…） | ✅ Mac（kernel）／🟡 Android | UP、不是主要網卡、有 link-local 以外位址的網卡以原名出現；位址由 kernel 寫入，設定位址、`disable_ipv6` 等寫入回報成功但不生效（kernel hn3）。iOS 系統服務用的 utun 只有 link-local 位址，不會出現，免得 app 誤判有 VPN |
| `wlan0` 的 IPv6（RA 與 iOS 的 IPv6 位址） | ⚪ | 目前 Android 只把網路當 IPv4；IPv6 連線仍經 iOS |
| Android 關閉 Wi-Fi／飛航模式時，app 也斷網 | ⚪ | 目前 app 的 socket 直接是 iOS 的，不看 Android 的路由 |
| 網路狀態對齊 iOS（NWPathMonitor → Android 連線狀態） | ✅ Mac／Simulator | NWPathMonitor 的計量狀態對到 Android 的連線狀態（`network.state`）；Wi-Fi／行動網路的實際切換待實機 |
| DNS 改走 iOS 解析器 | ✅ Mac／Simulator／🟡 iOS | host sockets 在 10.255.255.254 以 mDNSResponder 回答 UDP 與 TCP 的 DNS，其他埠的 TCP 拒絕 |
| iOS「區域網路」權限提示、UDP traceroute 的錯誤佇列、VpnService | ⚪ | |

### 檔案與儲存

| 項目 | 狀態 | 說明 |
|---|---|---|
| darwinfs：深路徑、`escape_names`、`revalidate` | ✅ | `/data` 用跳脫、不重新驗證；`/sdcard` 不跳脫、重新驗證 |
| `/sdcard` 放在 iOS「檔案」app（Documents） | 🟡 | 由 vold 在準備使用者儲存空間時掛在 `/data/media/0`（只有 vold 能建這個目錄，Kernarium route p0029），「檔案」app 直接看到 /sdcard 的內容；MediaProvider 的 FUSE 對 darwinfs 卷宗不做快取（route p0019），host 改寫的檔案 Android 立刻看到。新建 guest 且卷宗區分大小寫時啟用；Mac 退回資料磁碟 |
| 「檔案」app 的變更觸發 Android 重新索引 | 🟡 | `SharedStorageWatcher` → `media.scan` |
| `/data` 改走 darwinfs | ✅ Mac／🟡 iOS | 新的 iPhone／iPad guest 預設把 /data 放在 guest 目錄的 `data` 資料夾（`Guest.dataInFolder`、runtime API 32 `android_host_data_path`），`data.img` 只留 /metadata 與 misc；更新時資料夾跟磁碟一起做 APFS clone 快照，還原、清除也一起；資料夾不見就拒絕開機。Android 的「清除所有資料」由啟動器處理：recovery 格式化閒置的 userdata 分割區，啟動器看到 ext4 superblock 就清空 /data 資料夾，「檔案」app 的 /sdcard 資料夾保留。darwinfs 自己調高 host 端檔案描述元上限 |
| darwinfs quota | 🔵 | host 端記帳表（共享目錄根目錄的 xattr）、kernel `quotactl`、installd 改用 `quotactl_fd`；排在 `/data` 之後 |
| Mac 不分大小寫卷宗上的 `/data` | ⚪ | 檔名跳脫或維持磁碟映像 |

### 主機服務

| 項目 | 狀態 | 說明 |
|---|---|---|
| KeyStore 接 iPhone 的安全能力（host 端 KeyMint、Gatekeeper，Secure Enclave 包金鑰，自己的認證 PKI） | 🔵 1.1 | 現在是 guest 內的軟體 KeyMint 與 Gatekeeper，加密根是公開常數；設計見 `keystore.md` |
| 剪貼簿雙向同步 | ✅ 協定／🟡 iOS | iOS → Android 改成貼上時才讀：切回 Andarium 時只送 offer（不讀內容、不跳詢問），Android 的 app 讀剪貼簿時才向 iOS 要文字，這時 iOS 才問「允許貼上」。Android 端由 Kernarium 的 ClipboardService patch 在前景 app 讀取時解析延後的文字，Compose 等只讀 `getText()` 的 app 也拿得到 |
| 深色模式、語系、字體大小跟隨 iOS | ✅ Mac（Andarium）／🟡 iOS | Andarium 以 iPad app 在 Mac 上執行時，guest 跟著主機切成淺色、繁體中文 |
| iOS 鍵盤作為 Android 輸入法 | 🟡 | 組字、自動修正、聽寫、Mac 輸入法；鍵盤高度回報給 Android |
| 網址交給 Safari、OAuth 走 ASWebAuthenticationSession | 🟡 | 映像裡沒有瀏覽器 |
| 分享：統一使用 iOS 分享面板 | ✅ 協定（Mac 上以模擬 host 驗證）；Andarium 在 Mac 上收到面板請求、Android 端返回時收起；畫面待人工確認／🟡 iOS | 以 RRO 覆寫 `config_chooserActivity`；Android app 以自訂 `UIActivity` 列在面板裡；沒有 iOS 端時退回 Android 原本的選單 |
| 從其他 iOS app 分享進 Android（Share Extension） | ✅ Simulator／🟡 iOS | Share Extension 把檔案與文字放進 App Group，Andarium 交給選定的 Android activity；Simulator 上從「照片」分享到使用者裝的 app，檔案完整送達。分享目標依各 activity 的 MIME 類型過濾（r20） |
| 圖片、影片、音訊、PDF、Office 文件交給 iOS Quick Look | ✅ Mac／Simulator | 見下方「Quick Look」；標註寫回待實機 |
| 照片：app 要照片時開 iOS 的照片選擇器 | 🟡 iOS | `PickerActivity` 接下 `ACTION_PICK_IMAGES` 與要圖片或影片的 `ACTION_PICK`、`ACTION_GET_CONTENT`，以 `photos.pick` 開 iOS 的照片選擇器，不需要照片權限；選中的項目寫成暫存檔，guest 分段讀取。Android 的照片選擇器沒有 iOS 的照片 |
| 照片：Android 存的照片一律進 iOS 相簿 | ✅ Simulator | Andarium 每 5 秒看 /sdcard 的 DCIM、Pictures、Movies，放了 15 秒沒變的照片與影片以「只新增」權限存進 iOS 照片圖庫，成功後從 /sdcard 刪除並通知 MediaProvider；跳過暫存、隱藏檔與 `.nomedia` 資料夾。移除 LineageOS 的相簿 app（Glimpse） |
| 照片：iphotofs（iOS 照片庫做成 Android 的媒體 volume） | ⚪ | 補上 MediaStore／`READ_MEDIA_IMAGES` 與 SAF 看不到 iOS 照片的缺口（自建相簿的 app：WhatsApp、IG、Telegram、LINE）。做法：主機端以 PhotoKit 產生虛擬目錄、開檔才匯出原檔；guest 端掛成 vold StubVolume（ARC 的做法）。難點：MediaProvider 掃描與縮圖會讀每個檔案，要改成向主機要中繼資料與縮圖；PhotoKit 不能讀原檔的一段；darwinfs 要加開檔時產生檔案的掛鉤（bridge ABI）。先做唯讀 spike，量一萬張的掃描成本 |
| 相機：拍照 intent 交給 iOS 相機 | ✅ 協定（Mac 上以模擬 host 驗證）；Android 端先離開時以 `camera.dismiss` 收起相機／🟡 iOS | `ACTION_IMAGE_CAPTURE`／`VIDEO_CAPTURE`，結果寫回 app 指定的 URI |
| 定位 | ✅ Mac／Simulator | IDroidHost 擔任 GPS 與 network 兩個 provider，Andarium 以 CLLocationManager 回報；權限詢問待實機 |
| 影音編解碼（MediaCodec） | 🟡 視訊／✅ 音訊（Mac、Simulator） | H.264、HEVC 由 Kernarium 的 Codec2 V4L2 → virtio-video → VideoToolbox；AAC 由 Kernarium 的 vendor Codec2 store 經 vsock 5563 交給 AudioToolbox（LC、HE、ELD 解碼，LC／HE 編碼，raw 與 ADTS）。映像不再含 FDK AAC、xHE-AAC、IAMF 與 H.264／HEVC 軟體編解碼器，藍牙 A2DP 不提供 AAC（Simulator 沒有 virtio-video，因此沒有 H.264／HEVC） |
| ClearKey 播放（MediaDrm → MediaCrypto → MediaCodec） | ✅ Mac／🟡 iOS | 以 CENC 加密的 H.264 測試影片驗證：正確金鑰 60 個樣本全部解密並經硬體解碼器出正確畫面，錯誤金鑰解碼失敗。Simulator 沒有 H.264 解碼器，iOS 待實機 |
| 全螢幕影片的 iOS 子母畫面 | ✅ Mac | 採方案 B（`docs/pip.md`）：composer 認出硬解的影片圖層交給 iOS 直接顯示（前景省 GPU 合成），背景時 guest 進入「只有影片」模式、hwui 停止繪圖、host GPU 閘門停泊，子母畫面用解碼器的畫面；5 個階段；階段 1（影子辨識）✅ Mac：98.9% 的影片圖層對到解碼畫面；階段 2（前景由 iOS 顯示影片圖層）✅ Mac（r36）：iOS 的影片 view 顯示解碼器的畫面，位置與 SurfaceView 一致；實機看 DeviceChecker「iOS 顯示的影片」；階段 3（正在播放）✅ Mac（r39；r40 起 IDroidHost 自己取得通知監聽權限，沒有權限的舊資料也能用；r41 起重新取得權限後會再註冊）；階段 4（背景子母畫面）✅ Mac（r39，強制走 hold 路徑：hold 期間影片約 24–25 fps、每一幀都顯示）；iOS 收回 GPU 之後的行為只能實機看 DeviceChecker「子母畫面」 |
| 通知 | ✅ Mac／🟡 iOS | 本機通知交給 UNUserNotificationCenter（前景也顯示），點通知打開 app；推播需要伺服器把 FCM 轉成 APNs |
| 震動 | ✅ Mac／🟡 iOS | vendor Vibrator HAL（Andarium 1.1 合併後改用上游的 HAL）經 vsock 5557 交給 Andarium，Core Haptics 播放時長、強度與 6 種預設效果；沒有 Taptic Engine 的裝置不連線 |
| ADB 金鑰：Andarium 的設定列出、加入、移除 guest 信任的電腦 | 🟡 r90 | 以 `/data/misc/adb/adb_keys` 為準（Kernarium 的 frameworks/base adb topic），IDroidHost 以 `adb.keys` 經 framework 的 adb 服務增刪；在 Android 對話框選「一律允許」的電腦也列出，Android 讓它過期時從清單消失；guest 執行中才能改；只在 USB 偵錯開著時有效 |
| 背景執行 | ⚪ | Andarium 在背景時 iOS 會暫停 guest；背景音訊與 Now Playing |
| 文字轉語音 | 🟡 | `HostSpeech` 是 Android 的 TTS 引擎：AVSpeechSynthesizer 合成，PCM 串流回 Android 自己的音訊路徑（主機服務 `speech`） |
| 生物辨識 | ✅ Simulator | 指紋 HAL（vsock 5561）交給 iOS 的 Face ID／Touch ID |
| 語音辨識、列印 | ⚪ | |

### 子母畫面

Android 沒有所有 app 共用的播放器（ExoPlayer／Media3、MediaPlayer、WebView 的 HTML5 video、VLC 這類自帶解碼器的都有），但有幾個共同的關卡：

| 關卡 | 涵蓋 | 用途 |
|---|---|---|
| MediaSession | 正規的影音 app 幾乎都有（通知列的媒體控制、藍牙都靠它） | 知道誰在播、播放狀態與標題；播放、暫停、快轉 |
| MediaCodec（Codec2） | 絕大多數播放器，含 WebView；自帶軟體解碼的例外 | 影片在 iOS 端用 VideoToolbox 解碼 |
| SurfaceView 圖層 | 影片通常畫在獨立的 SurfaceView，SurfaceFlinger／drm_hwcomposer 看得到這一層 | 認出影片圖層並交給 iOS 原生顯示（與 WebView W1 的 sideband 挖洞同一套機制） |
| Android PiP | 只有支援的 app（`enterPictureInPictureMode`、自動進入） | 系統級的小窗模式，WM Shell 知道比例與 RemoteActions |

做法：iOS 的 PiP（`AVPictureInPictureController` 搭配 `AVSampleBufferDisplayLayer` 內容來源）顯示影片圖層的畫面，控制鈕對應到 MediaSession。關鍵限制：iOS 在背景不讓 app 送 Metal 指令，guest 合成的整個畫面在背景畫不出來，所以畫面要直接取自影片解碼的輸出（VideoToolbox 的 pixel buffer），而不是 guest 的合成結果；PiP 期間 app 靠音訊背景模式繼續執行，guest 才不會被暫停。依賴：MediaCodec 走 VideoToolbox、影片圖層的 sideband（W1）。

進度與待解問題：解碼器的畫面已可交給 app（runtime API 34，`set_video_frames_callback`，每張畫面依顯示順序帶 VideoToolbox 的 CVPixelBuffer）。尚未解決：Andarium 進背景時會擋住 guest 的 GPU 請求（iOS 收回 GPU），SurfaceFlinger 因此停止合成、不再取走 app 的影片 buffer，MediaCodec 的輸出佇列滿了以後解碼就停，PiP 畫面也跟著停。Apple 的規則是 app 在背景時 Metal 一律拒絕新的 command buffer（開了背景模式也一樣），所以不能指望 PiP 期間 guest 還能用 GPU；要做的是讓 guest 在 PiP 期間不經 GPU 也能消化畫面：例如 PiP 期間把 guest 的 GPU 請求當作已完成而丟棄（回到前景時 Android 重畫整個畫面），或讓影片 SurfaceView 走 sideband、由 host 直接顯示解碼畫面（前景時也省掉一次合成）。後者較乾淨但要在 drm_hwcomposer 認出影片圖層並對上解碼串流。

### Quick Look

對 Android 來說是一個普通 app：IDroidHost 的 `PreviewActivity` 宣告 `ACTION_VIEW`（`image/*`、`video/*`、`audio/*`、`application/pdf`、`text/*`、Office 文件），名稱「iOS 預覽」。使用者另外安裝的閱讀器一樣出現在 Android 的「選擇開啟方式」裡，可以設成預設。

- 打開 content URI 後以 `/proc/self/fd` 的實際路徑判斷位置。在 /sdcard（`/storage/emulated/0/…` 或 FUSE pass-through 路徑）就是 iOS「檔案」資料夾裡的同一個檔案：只送相對路徑，Andarium 直接以 `QLPreviewController` 開啟，零複製，並開放標註編輯（`.updateContents` 寫回原檔，再 `media.scan`）。
- 在 app 私有空間（聊天 app 的 FileProvider、email 附件）：主機以分段讀取把內容拉到自己的暫存目錄（像照片的 `photos.read`，方向相反），關閉後刪除；不寫進 /sdcard、不依賴儲存權限，大小不受訊框上限限制；不開放編輯。
- Android 按返回鍵送 `preview.dismiss` 收起；iOS 按「完成」送 `preview.done` 結束 activity。主機先以 `QLPreviewController.canPreview` 檢查，不支援時回覆無法預覽。

### WebView

設計見 `webview.md`。

| 階段 | 狀態 | 內容 |
|---|---|---|
| W1 原生 layer | ✅ Mac／Simulator | drm_hwcomposer 把帶 KHOL id 的 sideband 層挖成透明洞、每幀經 virtio-gpu 私有 context 把位置送給 host；host 保留 alpha、在同一個 Core Animation 交易裡把 app 的 view 放在洞下、洞內的觸控交給該 view（runtime API 33）。Simulator 上以測試 app 確認：捲動時對齊、標題列與對話框（含變暗層）蓋在上面、洞內觸控給 iOS view、洞上的 Android 按鈕仍可按、離開 app 後移除；實機的 Metal 直接呈現路徑待測 |
| W2 最小 provider | ✅ Simulator | `app.iemu.idroid.webview` 實作 WebViewFactoryProvider／WebViewProvider，經 IDroidHost 的 `WebViewRelay` 與主機服務 `webview` 交給 Andarium 的 `GuestWebViews`（每個 app 一份 WKWebsiteDataStore）。r23 起是預設 provider（清單放在 system_ext 的 overlay，蓋過 LineageOS 在 product 的清單）。Simulator 驗證：頁面在 WebView 的區域裡由 WKWebView 顯示、連結觸控、`shouldOverrideUrlLoading`（app 接手的連結不前往）、`onPageStarted`／`onPageFinished`（含標題）、`onReceivedTitle`、`evaluateJavascript`、Android 返回鍵回上一頁；HTML 頁以 `loadSimulatedRequest` 載入才會進上一頁清單 |
| W3 完整 API | ✅ Simulator | JS interface（只有標了 `@JavascriptInterface` 的方法、在 JavaBridge 執行緒）、`CookieManager` 雙向；app 自己的檔案與 `shouldInterceptRequest`（`guest-` scheme 經 WKURLSchemeHandler 向 guest 要內容：`file:///android_asset/`、`android_res`、`content:`、WebViewAssetLoader／Capacitor／Cordova 式的自服務 origin）；`postUrl`、`saveState`／`restoreState`（`loadData` 的頁面超過 128K 字元不存）；AndroidX WebKit 的 glue（版本號 140）、`DOCUMENT_START_SCRIPT`、`WEB_MESSAGE_LISTENER`；超過 binder 交易大小（約 1 MiB）的值雙向分段（`IDroidPieces`；DuckDuckGo 1.6 MB 的隱私腳本因此能跑，GPC 生效）；`onPageStarted` 在新文件生效時才送。r33 ✅ Simulator：`createWebMessageChannel`／`postWebMessage`、`onConsoleMessage`、`onReceivedHttpError`（只有框架的文件）、捲動位置與大小（`getScrollY`、`canScrollVertically`、捲動監聽、`scrollTo`、`pageUp`／`pageDown`）、`onReceivedHttpAuthRequest`、`onReceivedSslError`、`getCertificate`、頁內搜尋、列印（iOS 排版成 PDF）、`onCreateWindow`／`onCloseWindow`、長按（`getHitTestResult`；app 沒處理才顯示 iOS 的選單）。r89 ✅ Simulator（Kernarium 的 WebView probe，`android-webview`）：下載交給 `DownloadListener`（附件、顯示不了的類型、`download` 屬性的連結）；頁面的對話框、相機與麥克風、位置先問 app（host services `webview.api`；裝置上的選擇為「關」時直接拒絕）；`doUpdateVisitedHistory`（含 `pushState` 與片段）、`onPageCommitVisible`、`onReceivedIcon`／`getFavicon`、`onReceivedTouchIconUrl`、`onScaleChanged`；`WebStorage`（依網站）、`WebViewDatabase` 的 HTTP 帳密、`ServiceWorkerController` 的設定；`onPause`／`pauseTimers` 暫停媒體、`clearHistory`、`clearCache`、`zoomBy`／`zoomIn`／`zoomOut`、`flingScroll`；AndroidX `GET_COOKIE_INFO`、`MUTE_AUDIO`；自服務 origin 的視窗、`guest-` scheme 主框架的 HTTP 錯誤。`guest-https` 頁面是 secure context（`crypto.subtle` 可用），但 Secure cookie 存不進去；頁面沒有 Service Worker。一般網站子資源的 `shouldInterceptRequest` 與 `onLoadResource`（client 覆寫時，app 的 data store 經 Andarium 的本機代理，代理拆開 TLS、逐一問 app，見 `webview.md`）🟡 待 r89 映像驗證。只能在裝置或手動驗證：檔案選擇、元素全螢幕、`onRenderProcessGone`、背景色、Safari 網頁檢閱器、雙指縮放的設定。缺：網頁上的手勢不經過 Android，外層的下拉更新、收合工具列不會動；`capturePicture`／`draw()` 截不到網頁；Android 的無障礙與自動填入看不到網頁欄位；`onJsBeforeUnload`；AndroidX `MULTI_PROFILE`、`WEB_MESSAGE_ARRAY_BUFFER`、`SHOULD_OVERRIDE_WITH_REDIRECTS` | r89 補上 WB1：JS 對話框、選檔、相機與麥克風權限、全螢幕影片先交給 app 處理，載入進度、錯誤、HTTP 認證、SSL 錯誤等回呼與 AndroidX 功能；以及 WB2：一般網站的子資源經 host 的本機代理先問 app 的 `shouldInterceptRequest`（只對覆寫它的 app 開，代理金鑰每次開機產生、只在記憶體）。WebView probe 55 項通過、2 項不支援（`MULTI_PROFILE`、`WEB_MESSAGE_ARRAY_BUFFER`）；實機待 IPA 25 |
| W4 收尾 | ✅ Simulator | 映像不再帶 Chromium WebView（`PRODUCT_PACKAGES_EXCLUDE += webview`），provider 清單只剩 iDroid WebView；http(s) 連結、Custom Tabs 的啟動（就是 `ACTION_VIEW`）與 OAuth 已由「iOS 瀏覽器」交給 iOS |；其餘（手勢與巢狀捲動、`draw()`、透明背景、無障礙與自動填入）移到 1.1 |

### 效能

| 項目 | 狀態 | 說明 |
|---|---|---|
| 量測：Settings 捲動的 guest 程式碼分佈 | ✅ | RenderThread 每幀約 5.8 ms：Skia 63%、Mesa GL 16%、libc 8%；Java 很少，全面改 `speed` 編譯不是重點 |
| hwui 改用 Vulkan（skiavk） | ✅ Mac／🟡 iOS | 每幀 CPU 少 19%，p95 16 → 10 ms，冷啟動不變慢；各 app、通知欄、照片選擇器、WebView 畫面與 GL 相同；每個繪圖程序 Skia GPU 暫存多約 10 MB（Venus 配在 host），host 用量多約 50 MB、guest 少約 22 MB。自 r3 起為預設 |
| 記憶體配置器（scudo 與 jemalloc） | ⚪ | 占 RenderThread 約 4% |
| host 層級 AoT：系統的熱門原生程式碼預先改寫並打包進 app | ✅ Mac、Simulator／🟡 iOS | r51 起用上游 Andarium 1.1 的改寫器，artifact 在建置機上從發布的 release 產生（約 50 個檔案，618 MB）；Mac 上同一映像的開機少用約 30% CPU。早先的翻譯包與單元翻譯器都已移除（`aot.md`） |
| dex2oat 移到 iOS 端 | ⚪ | 加快大型 app 安裝 |
| 平台函式庫原生執行（LFI 式） | ⚪ | 研究項目 |

### 映像與發布

| 項目 | 狀態 | 說明 |
|---|---|---|
| fork 簽章金鑰、release `20261120-idroid-r1` | ✅ | 金鑰只在建置機 |
| release `idroid-r2`（主機服務、`/sdcard` 走 darwinfs） | ✅ | 驗證時發現 FUSE 快取與 vsock 監聽崩潰，於 r3 修正 |
| release `idroid-r3`（分享面板、照片、相機、skiavk、上述修正） | ✅ | 主機服務全部通過；`/data/media/0` 由 init 掛載失敗（neverallow），改由 vold 掛載 |
| release `idroid-r4`～`r8`（vold 掛載、照片大小、`/data` 放資料夾） | ✅ | r8 交給使用者實測 |
| release `idroid-r9`～`r11`（Simulator 測試找到的問題） | ✅ | fs6 kernel：host socket 的 accept 被訊號中斷時不再釋放 listener（切到背景再回來會當機）；照片選擇器的允許清單由 IDroidHost 守住（LineageOS 的 SimpleDeviceConfig 開機時寫入 Google 相簿）；照片 ID 改用 URL-safe Base64（PhotoKit 的 ID 有斜線，MediaProvider 拿去組路徑） |
| release `idroid-r12`（剪貼簿貼上時才讀、照片進 iOS 相簿、移除 Glimpse） | ✅ | Mac 與 Simulator 全部通過 |
| iOS runtime framework 重新打包為 ABI 30 | ✅ | runtime API 32（`android_host_data_path`） |
| Andarium 接受新 release、iOS 實機測試 | 🟡 | 已接受 `idroid-r89`；r19 時，Mac 上 57 項檢查、Simulator 上以 Andarium 為主機跑過檔案、照片匯出、背景切換、外觀、剪貼簿、照片選擇器、相機、分享、Quick Look、定位、AAC、分享進 Android、原生區塊與 r18→r19 升級（Simulator 的 hwui 改用 GL，因為它沒有 Vulkan）；AppStore 組態 IPA 交給使用者側載，清單只列實機項目，定位、通知、震動、AAC、ClearKey 由測試 app 在畫面上判定（`test-checklist-r19.md`） |
| release `idroid-r51`（合併上游 Andarium 1.1：AoT、手把、觸覺、溫度、無障礙、快照；vsock 埠重新編號） | ✅ | Mac 啟動器、Simulator（含大小寫敏感磁碟上 r49 → r51 升級）、Mac 上的 iDroid Emu 都驗證過；IPA（iDroid Emu 1.0 build 16）與 `test-checklist-r51.md` 交給使用者實測。已知：子母畫面持有期間約 19 fps（r41 為 24–25）；`/data` 在資料夾的 guest 暫不提供快照 |
| release `idroid-r52`（開機加速第一輪：開機 receiver 與用不到的 daemon、Play 服務改為用到才啟動、地理編碼改由裝置回答、apexd 與 ICU 走 AoT） | ✅ | Mac 啟動器驗證過，裝置檢測與 r51 相同；IPA（iDroid Emu 1.0 build 18）與 `test-checklist-r52.md` 交給使用者實測。地理編碼的 host 端（MapKit）尚未在實機驗證 |
| release `idroid-r89`（WebView WB1／WB2、相機的鏡頭蓋跟著 host、移除相簿同步、設定拿掉螢幕逾時） | ✅ Simulator／🟡 iOS | 已接受；與 r88 的 A/B（各 6 輪）開機與待機都沒有退步；IPA（iDroid Emu 1.0 build 25）與 `test-checklist-r89.md` 交給使用者實測 |
| release `idroid-r90`（ADB 金鑰） | 🟡 | 建置中 |
| microG | ✅ Simulator | microG Services 與 Companion v0.3.18（microG 發布、以 microG 金鑰簽章），build 選項 `PLAY_SERVICES_MICROG`。Companion 原樣放入；Services 以 presigned 匯入（函式庫在 APK 內改為不壓縮並對齊，所有 ABI 都留著：簽章清單少一個檔案 PackageManager 就拒絕，r24 因此沒裝上）。r25：兩個套件都對 `signatures`／`signingInfo` 回報 Google 的憑證，GmsCore 以 arm64 執行、`speed` 預先編譯，設定畫面正常、沒有函式庫載入錯誤 |
| release 出處記錄本倉庫的版本 | ✅ | `/product/etc/idroid/revision.txt` 記錄本倉庫的 commit（GPL 對應原始碼：Kernarium fork、本倉庫、LineageOS 版本釘選、kernel） |
| 精簡預裝 app | ✅ | 桌面只剩「檔案」與「設定」；Kernarium 的建置檢查與 target-files 驗證器拒絕移除的套件再出現 |
| 建置設定（menuconfig） | ✅ | `tools/menuconfig.sh`（Linux kernel 的 menuconfig）選 Root（不選或 KernelSU：只有 kernel／加預載 manager）、Play 服務（不選或 microG）、預載 app（DuckDuckGo、DeviceChecker，可複選）；`config/options.toml` 記每個選項放進映像的東西（overlay 目錄、priv／一般 app、kernel 設定行），預載 app 全部 `speed` AoT 編譯；kernel artifact 的設定與 root 選擇不符時建置停止（`docs/build-config.md`） |
| DeviceChecker | 🟡 | 實機檢測 app：系統資訊、CPU／記憶體／儲存效能、GPU、UI 流暢度、H.264／HEVC 解碼與編碼、AAC、ClearKey、喇叭、麥克風、相機、感測器、定位、震動、通知、正在播放（從 iOS 控制中心暫停、播放）、子母畫面（背景時影片繼續、量 hold 期間的幀率）、網路、WebView、iOS 顯示的影片（人工判斷正放與轉向）；可全部依序或單項執行，報告存到 Download 並可分享、複製、開 issue |
| DuckDuckGo 預載 | ✅ Simulator | 官方 GitHub release 5.304.0（只有 v3 簽章、函式庫壓縮）：APK 原封不動放 `/product/app/DuckDuckGo`，arm64 函式庫由建置取出放在旁邊的 `lib/arm64` 並設成 0755（它啟動時執行 `libcrashpad_handler.so`，不能執行就整個 app 結束）；`speed` AoT。r28：走完新手引導、搜尋結果由 WKWebView 正常顯示。它的追蹤器封鎖靠 `shouldInterceptRequest` 攔子資源（r89 起經本機代理攔得到，待驗證），隱私腳本與自動填入要 `DOCUMENT_START_SCRIPT`／`WEB_MESSAGE_LISTENER`（尚未實作，它會先檢查、不支援就略過），所以目前是「能瀏覽、隱私功能不作用」 |
| 開機設定精靈 | ✅ Simulator | 拿掉 LineageOS Setup Wizard，改用 AOSP Provision（無畫面）：語言、深色模式、字級、24 小時制由 iOS 的 `config` 帶入，時區由 kernel command line。r25 全新 guest：第一次開機直接到桌面，語言 zh-Hant-TW、12 小時制、淺色都跟 iOS 一致 |
| 品牌 | ✅ Simulator | app 名稱「iDroid Emu」（主畫面、權限說明、所有提到 app 的訊息；console 前綴與 bundle、執行檔名稱不變）；guest 的品牌、製造商 iDroid、型號 iDroid Emu（指紋開頭 `iDroid/lineage_andarium/andarium`）。圖示與 bundle ID 沿用 |
| KernelSU | ⚪ | 選 ReSukiSU 的 manual hook 模式（UML 沒有 kprobes，KernelSU-Next 需要它；官方版不支援非 GKI）。原始碼已下載，移植評估與步驟見 `docs/kernelsu.md` |

## 近期順序

1. 使用者以 IPA 25（r89）與 IPA 26（r90）實機測試，依結果修正。
2. 1.0 剩下的：r91 的精簡（常駐的系統 app、sound eraser、gpuservice、AdServices 與電話的開機映像）；VoiceOver 橋接與拿掉 TalkBack；影片硬體解碼與子母畫面的實機驗證、`/sdcard` 在「檔案」app 裡的變更觸發重新索引、DeviceChecker 補齊只能實機驗的項目；開機時間與大小往 Twoyi 靠。
3. 1.0 發佈（側載版）。
4. 1.0.1：推播、網路 shim。
5. 1.1：自有 kernel 與 App Store 上架、iphotofs、KeyStore、WebView WB3／WB4。KernelSU 放最後。

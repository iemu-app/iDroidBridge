# 深度整合開發計畫

iDroid 在 iOS 27 上以 App Store 版本執行 Android（LineageOS 24 / Android 17），不使用 JIT。整合的方向是 WSL1 式的：網路與檔案直接使用 iOS 的，系統服務盡量交給 iOS，效能靠 AoT 與繪圖路徑最佳化。

## 原則

- 先完成不需要 root 的版本；KernelSU 放在最後。
- 不做電話相關功能，也不做聯絡人同步。
- 儲存架構：唯讀的壓縮映像（EROFS）加上 darwinfs；overlayfs 只在需要時才用。不做磁碟加密，也不做首次開機解密。
- guest 送到 iOS 端的任何訊息都視為不可信的資料；iOS 端只做使用者看得到、可以拒絕的事（開分享面板、開網址）。

## 架構

| 元件 | 位置 | 內容 |
|---|---|---|
| guest kernel | Kernarium `kernel/`，UML Linux 6.18 | darwinfs、host sockets，bridge ABI 30 |
| iOS runtime | Kernarium `darwin/`、`Kernarium/Runtime` | runtime API 31：boot request 選擇 host sockets 與共用儲存空間目錄 |
| iOS app | Kernarium `Andarium/` | `HostServices`、`GuestTextInputView`、`SharedStorageWatcher`、儲存模型 |
| Android 映像 | Kernarium `android/lineage-24` 加本倉庫 `overlay/`（`vendor/idroid`） | `org.idroid.host`、SELinux、init 腳本 |
| 主機服務通道 | vsock port 5557 | 協定見 `../protocol/host-services.md` |

## 項目與狀態

狀態：✅ 完成並驗證　🟡 程式完成、待驗證　🔵 已定案、未開始　⚪ 構想

### 網路

| 項目 | 狀態 | 說明 |
|---|---|---|
| guest 的 TCP／UDP 走 iOS socket（含 loopback 監聽） | ✅ Mac／🟡 iOS | Android 的 DHCP、10.0.2.0/24、multicast 留在 guest 自己的協定堆疊 |
| ping、traceroute（ICMP datagram socket） | ✅ Mac | |
| Andarium 預設開啟 host sockets（loopback） | 🟡 | runtime API 31 |
| 網路狀態對齊 iOS（NWPathMonitor → Android 連線狀態） | 🔵 | Wi-Fi／行動網路、計量 |
| DNS 改走 iOS 解析器 | ⚪ | 目前仍經 10.0.2.3 |
| iOS「區域網路」權限提示、UDP traceroute 的錯誤佇列、VpnService | ⚪ | |

### 檔案與儲存

| 項目 | 狀態 | 說明 |
|---|---|---|
| darwinfs：深路徑、`escape_names`、`revalidate` | ✅ | `/data` 用跳脫、不重新驗證；`/sdcard` 不跳脫、重新驗證 |
| `/sdcard` 放在 iOS「檔案」app（Documents） | 🟡 | 新建 guest 且卷宗區分大小寫時啟用；Mac 退回資料磁碟 |
| 「檔案」app 的變更觸發 Android 重新索引 | 🟡 | `SharedStorageWatcher` → `media.scan` |
| `/data`、`/metadata` 改走 darwinfs | 🔵 | 拿掉 data.img；更新前用 APFS clonefile 做快照；Android 端改 fstab／init、拿掉 ext4 專屬選項 |
| darwinfs quota | 🔵 | host 端記帳表（共享目錄根目錄的 xattr）、kernel `quotactl`、installd 改用 `quotactl_fd`；排在 `/data` 之後 |
| Mac 不分大小寫卷宗上的 `/data` | ⚪ | 檔名跳脫或維持磁碟映像 |

### 主機服務

| 項目 | 狀態 | 說明 |
|---|---|---|
| 剪貼簿雙向同步 | 🟡 | iOS → Android 只在切回 Andarium 且有變更時讀取 |
| 深色模式、語系、字體大小跟隨 iOS | 🟡 | |
| iOS 鍵盤作為 Android 輸入法 | 🟡 | 組字、自動修正、聽寫、Mac 輸入法；鍵盤高度回報給 Android |
| 網址交給 Safari、OAuth 走 ASWebAuthenticationSession | 🟡 | 映像裡沒有瀏覽器 |
| 分享：統一使用 iOS 分享面板 | 🟡 | 以 RRO 覆寫 `config_chooserActivity`；Android app 以自訂 `UIActivity` 列在面板裡；沒有 iOS 端時退回 Android 原本的選單 |
| 從其他 iOS app 分享進 Android（Share Extension） | 🔵 | 外部面板只有一個「iDroid」項目，進去再選 Android app |
| 照片：iOS 照片庫出現在 Android 原生照片選擇器 | 🟡 | `CloudMediaProvider`；縮圖用 PhotoKit 現取，只有被選中的才取原檔；RRO 設為預設雲端相簿。不做 DCIM 鏡像或照片檔案系統 |
| 相機：拍照 intent 交給 iOS 相機 | 🟡 | `ACTION_IMAGE_CAPTURE`／`VIDEO_CAPTURE`，結果寫回 app 指定的 URI |
| 定位 | 🔵 | GNSS HAL 經 vsock，iOS 端 CLLocationManager，有需求才啟動 |
| 通知、背景執行 | ⚪ | 本機通知交給 UNUserNotificationCenter；推播需要伺服器把 FCM 轉成 APNs；背景音訊與 Now Playing |
| 文字轉語音、語音辨識、列印、生物辨識 | ⚪ | |

### WebView

設計見 `webview.md`。

| 階段 | 狀態 | 內容 |
|---|---|---|
| W1 原生 layer | 🔵 | SurfaceView 加 sideband → drm_hwcomposer 挖洞 → iOS 端把原生 view 放在 guest 畫面底下、觸控穿透 |
| W2 最小 provider | 🔵 | 載入、導覽、JS、基本設定與回呼 |
| W3 完整 API | 🔵 | JS interface、Cookie、檔案選擇、下載、權限 |
| W4 收尾 | 🔵 | 拿掉 Chromium WebView；Custom Tabs、OAuth 改走 iOS |

### 效能

| 項目 | 狀態 | 說明 |
|---|---|---|
| 量測：Settings 捲動的 guest 程式碼分佈 | ✅ | RenderThread 每幀約 5.8 ms：Skia 63%、Mesa GL 16%、libc 8%；Java 很少，全面改 `speed` 編譯不是重點 |
| hwui 改用 Vulkan（skiavk） | 🔵 | 每幀 CPU 少 19%，p95 16 → 10 ms，冷啟動不變慢；先確認各 app 畫面正確與 GPU 記憶體，再改 kernel 參數 |
| 記憶體配置器（scudo 與 jemalloc） | ⚪ | 占 RenderThread 約 4% |
| host 層級 AoT：libhwui、libc、Mesa 預先翻譯並打包進 app | ⚪ | 上限約 1.5 倍 |
| dex2oat 移到 iOS 端 | ⚪ | 加快大型 app 安裝 |
| 平台函式庫原生執行（LFI 式） | ⚪ | 研究項目 |

### 映像與發布

| 項目 | 狀態 | 說明 |
|---|---|---|
| fork 簽章金鑰、release `20261120-idroid-r1` | ✅ | 金鑰只在建置機 |
| 第二次建置（主機服務、`/sdcard` 修正） | 🟡 | 建置中 |
| iOS runtime framework 重新打包為 ABI 30 | 🔵 | |
| Andarium 接受新 release、iOS 實機測試 | 🔵 | 需要實機與簽章 |
| microG | 🔵 | 原始目標之一 |
| release 出處記錄本倉庫的版本 | ⚪ | |
| KernelSU | ⚪ | 最後；manual hooks（UML 沒有 kprobes），模組放 overlayfs |

## 近期順序

1. 第二次建置完成後：驗證 `/sdcard` 走 darwinfs、各項主機服務，commit Kernarium 端的掛鉤，發布 `idroid-r2`。
2. 分享改為統一的 iOS 分享面板。
3. `CloudMediaProvider`。
4. 相機 intent。
5. hwui 改用 skiavk（畫面驗證後）。
6. `/data`、`/metadata` 改走 darwinfs，再加 quota。
7. iOS runtime 重新打包、Andarium 實機測試。
8. WebView W1。

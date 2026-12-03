# Overlay

我們自己的 product 增補，`tools/apply.sh` 把整個目錄原樣同步到 Repo workspace 的 `vendor/idroid`。

| 路徑 | 內容 |
|---|---|
| `config/product.mk` | 加進 Andarium product 的套件；Kernarium 的 `lineage_andarium.mk` 在 `vendor/idroid` 存在時 inherit 它 |
| `config/BoardConfig.mk` | board 設定的增補（SELinux policy 目錄）；Kernarium 的 `BoardConfig.mk` 在存在時 include 它 |
| `sepolicy/system_ext/private` | 我們元件的 SELinux policy |
| `packages/IDroidHost` | 主機服務 `app.iemu.idroid.host`：透過 vsock 和 iOS app 溝通（協定見 `../protocol/host-services.md`）；也是 Android 的 "gps"、"network" 定位與地理編碼提供者 |
| `packages/microG` | microG Services 與 Companion（microG 發布的 APK 原樣放入，由 `prebuilts.lock` 以 SHA-256 指定，`tools/apply.sh` 從本倉庫旁的 `prebuilts/` 取用；Services 以 presigned 匯入，原生函式庫在 APK 內改為不壓縮；開機時不啟動，只留推播連線的 receiver，`sysconfig_microg.xml`） |
| `packages/IDroidLauncher` | 主畫面 `app.iemu.idroid.launcher`：host 提供 `launcher` 時視窗是一個 display-layer 區域，主畫面與多工卡片由 iOS 原生繪製（app 清單、圖示、排列寫在它的資料夾給 host 讀，最近使用的工作與命令經 `app.iemu.idroid.host` 轉達，見 `../protocol/host-services.md`）；否則是所有 app 一個格子與 Android 的最近使用清單。導覽列的最近使用鍵經 SystemUI 綁它的 `QUICKSTEP_SERVICE`，三鍵與手勢導覽都可選（手勢由 host 辨識）；SystemUI 綁定時交給這個 service 的 WM Shell 介面讓卡片以分割畫面並排兩個 app、從 Dock 拖出的 app 開在分割畫面的一側，平板模式的主畫面是 bubble bar、App bubble 是 Slide Over（`aidl/` 與 `src/com/android/` 只複製用到的部分，descriptor、transaction code 與 parcel 格式照原樣；`rro/IDroidFrameworkOverlay` 的 `config_bubbleBarSlideOver` 讓面板窄而幾乎和畫面一樣高，下面的 App 照常可用）；大螢幕上 SystemUI 不畫導覽列（留給 taskbar），這個 service 加上顯示器的導覽列視窗，由 host 畫三鍵或手勢橫條，PC 模式畫 taskbar，App 是 WM Shell 的桌面視窗（`rro/IDroidFrameworkOverlay` 的 `values-sw600dp` 讓大螢幕支援 desktop windowing）；HOME 換成別的 app 時只留這個 service。支援 direct boot，使用者解鎖前就是主畫面（`app.iemu.idroid.host` 的 FallbackHome 只給不支援 direct boot 的主畫面墊檔）；取代 Launcher3，手機的導覽列改由 SystemUI 畫（`release/`：手機不用 taskbar） |
| `packages/IDroidSideband` | 在 surface 上指名 host 填的 display-layer 區域（sideband stream，"KHOL" magic 與 id）：Java 類別與 NDK 靜態函式庫，WebView provider 與主畫面各自編進自己的 JNI 函式庫 |
| `release/` | 加進 release 設定的 aconfig 值：`enable_taskbar_on_phones` 關閉；SystemUI 的 `scene_container` 與 `dual_shade` 開啟（大螢幕預設 Dual Shade，手機預設單一通知欄，見產品的 SystemUI overlay）；WM Shell 的 bubble 給平板模式的 Slide Over：`disable_bubble_anything_desktop_windowing` 關閉（能開桌面視窗的大螢幕也有 App bubble），`enable_bubble_to_fullscreen` 開啟（bubble 可以變全螢幕，App 的選單可以把它變成 bubble），`disable_bubble_scrim_large_screens` 開啟（展開的 bubble 後面不變暗） |
| `packages/IDroidWebView` | WebView provider `app.iemu.idroid.webview`：每個 WebView 由 iOS 的 WKWebView 顯示，經 `app.iemu.idroid.host` 轉達（`../docs/webview.md`） |

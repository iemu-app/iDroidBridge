# Overlay

我們自己的 product 增補，`tools/apply.sh` 把整個目錄原樣同步到 Repo workspace 的 `vendor/idroid`。

| 路徑 | 內容 |
|---|---|
| `config/product.mk` | 加進 Andarium product 的套件；Kernarium 的 `lineage_andarium.mk` 在 `vendor/idroid` 存在時 inherit 它 |
| `config/BoardConfig.mk` | board 設定的增補（SELinux policy 目錄）；Kernarium 的 `BoardConfig.mk` 在存在時 include 它 |
| `sepolicy/system_ext/private` | 我們元件的 SELinux policy |
| `packages/IDroidHost` | 主機服務 `app.iemu.idroid.host`：透過 vsock 和 iOS app 溝通（協定見 `../protocol/host-services.md`）；也是 Android 的 "gps"、"network" 定位與地理編碼提供者 |
| `packages/microG` | microG Services 與 Companion（microG 發布的 APK 原樣放入，由 `prebuilts.lock` 以 SHA-256 指定，`tools/apply.sh` 從本倉庫旁的 `prebuilts/` 取用；Services 以 presigned 匯入，原生函式庫在 APK 內改為不壓縮；開機時不啟動，只留推播連線的 receiver，`sysconfig_microg.xml`） |
| `packages/IDroidLauncher` | 主畫面 `app.iemu.idroid.launcher`：所有 app 一個格子、最近使用清單（導覽列的最近使用鍵經 SystemUI 綁它的 `QUICKSTEP_SERVICE`）；支援 direct boot，使用者解鎖前就是主畫面（`app.iemu.idroid.host` 的 FallbackHome 只給不支援 direct boot 的主畫面墊檔）；取代 Launcher3，導覽列改由 SystemUI 畫（`release/`：手機不用 taskbar） |
| `release/` | 加進 release 設定的 aconfig 值：`enable_taskbar_on_phones` 關閉 |
| `packages/IDroidWebView` | WebView provider `app.iemu.idroid.webview`：每個 WebView 由 iOS 的 WKWebView 顯示，經 `app.iemu.idroid.host` 轉達（`../docs/webview.md`） |

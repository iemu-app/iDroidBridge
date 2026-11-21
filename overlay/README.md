# Overlay

我們自己的 product 增補，`tools/apply.sh` 把整個目錄原樣同步到 Repo workspace 的 `vendor/idroid`。

| 路徑 | 內容 |
|---|---|
| `config/product.mk` | 加進 Andarium product 的套件；Kernarium 的 `lineage_andarium.mk` 在 `vendor/idroid` 存在時 inherit 它 |
| `no-rro` | 編進 framework-res 的靜態 overlay：system_server 在 runtime overlay 生效前就讀的資源（WebView provider 清單） |
| `config/BoardConfig.mk` | board 設定的增補（SELinux policy 目錄）；Kernarium 的 `BoardConfig.mk` 在存在時 include 它 |
| `sepolicy/system_ext/private` | 我們元件的 SELinux policy |
| `packages/IDroidHost` | 主機服務 `org.idroid.host`：透過 vsock 和 iOS app 溝通（協定見 `../protocol/host-services.md`） |
| `packages/IDroidWebView` | WebView provider `org.idroid.webview`：每個 WebView 由 iOS 的 WKWebView 顯示，經 `org.idroid.host` 轉達（`../docs/webview.md`） |

# WebView 改走 WKWebView（設計）

Android 的 `android.webkit.WebView` 改由 iOS 的 WKWebView 實作，不再在 guest 裡跑 Chromium。

## 為什麼

- **審查**：App Store 審查準則 2.5.6 要求瀏覽網頁的 app 使用 WebKit；guest 裡的 Chromium WebView 有被退件的風險。
- **效能**：guest 裡的 V8 只能 jitless，又被 gadget 直譯一次。WKWebView 的 JavaScriptCore 跑在 Apple 自己的程序裡，有 JIT，捲動和合成也是原生的。
- **大小**：映像可以拿掉 Chromium WebView（`PRODUCT/app/webview`）。

## 架構

```
Android app ─ android.webkit.WebView
                │  WebViewFactory 依 config_webview_packages.xml 載入 provider
                ▼
org.idroid.webview（我們的 provider，實作 WebViewFactoryProvider／WebViewProvider）
                │  RPC：主機服務通道（capability "webview"）
                ▼
Andarium ─ 每個 Android WebView 對應一個 WKWebView
                │  WKWebsiteDataStore(forIdentifier:)：每個 Android uid 一份資料
                ▼
畫面：WKWebView 放在 guest 畫面（GuestMetalView）底下，guest 在 WebView 的位置挖出透明的洞
```

### Provider

- 一個平台簽章的系統套件，`config_webview_packages.xml`（framework overlay）只列它。
- `WebViewProvider` 的呼叫轉成通道上的 RPC。同步的 getter（`getUrl`、`getTitle`、`canGoBack`、`getProgress`…）讀 guest 端的快取，由 host 推送的導覽事件更新，不等 host。
- 回呼（`WebViewClient`、`WebChromeClient`）由 host 事件觸發，在 app 的 UI thread 執行。需要回傳值的（`shouldOverrideUrlLoading`、`onJsAlert` 的結果）由 host 端的 WKWebView delegate 等 guest 的回答（completion handler 本來就是非同步的）。
- `androidx.webkit` 的擴充（`WebViewFeature`）一律回報不支援，app 會自己退回標準 API。

### 畫面合成

guest 用 `drm_hwcomposer` 透過 virtio-gpu 輸出單一 scanout，整個畫面在 guest 裡合成。WebView 的畫面要在 Android 的 view 階層裡（被捲動、被裁切、被其他 view 蓋住），做法比照 SurfaceView：

1. provider 讓 WebView 帶一個 SurfaceView 子 view，對它的 Surface 設 sideband stream（`native_window_set_sideband_stream`，handle 裡是 WebView 的 id）。SurfaceFlinger 會把它當成一個 SIDEBAND layer，位置、裁切、z-order 都照 SurfaceView 的規則。
2. `drm_hwcomposer` 把 SIDEBAND layer 標成 device composition，並要求 SurfaceFlinger 清除 client target 上那塊區域（`ClearClientTarget`），Android 自己合成的畫面就在那裡留下透明的洞。
3. 每一幀的 SIDEBAND layer 清單（id、顯示位置、裁切、z-order、透明度）和那一幀的 scanout 一起送到 host，讓位置和畫面同步。這需要一條和 scanout 綁在一起的旁路，候選是 virtio-gpu 的額外 plane 或 scanout flush 附帶的資料。
4. host 端的 Metal layer 改成不透明度依 alpha，WKWebView 放在它底下，依清單擺放與裁切。

觸控：GuestMetalView 的 hit-test 在「洞」的範圍內放行，讓觸控直接落到 WKWebView；洞上面如果有 Android 的 layer（z-order 較高），就照常交給 guest。

### 語意對照

| 項目 | 狀況 |
|---|---|
| 載入、導覽、JS 執行、對話框、SSL 錯誤、下載、設定 | 直接對應 WKWebView 的 API 與 delegate |
| `addJavascriptInterface`（同步、有回傳值） | 注入一段 JS，用 `prompt()` 做同步呼叫；WKUIDelegate 的 prompt handler 會讓 JS 停住等結果 |
| `CookieManager`（同步） | guest 端鏡像快取，由 WKHTTPCookieStore 的觀察者更新 |
| `shouldInterceptRequest` | 自訂 scheme 用 WKURLSchemeHandler；`appassets.androidplatform.net` 特別處理；一般 https 需要 iOS 17 的 proxy 設定，待驗證 |
| 輸入 | WKWebView 自己叫出 iOS 鍵盤；guest 的輸入法不參與 |
| 引擎差異（Blink 對 WebKit） | 只認 Chrome 的網站會有問題，無解 |

## 分階段

| 階段 | 內容 | 驗收 |
|---|---|---|
| W1 原生 layer | SurfaceView + sideband → `drm_hwcomposer` → 透明洞 + 每幀清單 → host 擺放一個原生 view；觸控穿透 | 一個測試 app 的 RecyclerView 裡有一塊 host 畫的色塊，捲動時對齊、被 dialog 蓋住時正確 |
| W2 最小 provider | `loadUrl`、導覽回呼、`evaluateJavascript`、基本 `WebSettings`、`WebViewClient`／`WebChromeClient` 常用回呼 | 範例 app 能瀏覽、捲動、回上一頁 |
| W3 完整 API | JS interface、Cookie、檔案選擇、下載、權限、`WebMessagePort`、資料隔離 | 常見 app（登入頁、內嵌說明頁）可用 |
| W4 收尾 | 映像拿掉 Chromium WebView；`ACTION_VIEW` http(s) 與 Custom Tabs 改走 Safari／SFSafariViewController，OAuth 走 ASWebAuthenticationSession | 映像驗證通過，沒有 Chromium |

W1 是整個設計的風險所在，先做。原生 layer 機制之後也給相機預覽、影片（AVSampleBufferDisplayLayer）和地圖用。

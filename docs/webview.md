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
app.iemu.idroid.webview（我們的 provider，實作 WebViewFactoryProvider／WebViewProvider）
                │  RPC：主機服務通道（capability "webview"）
                ▼
Andarium ─ 每個 Android WebView 對應一個 WKWebView
                │  WKWebsiteDataStore(forIdentifier:)：每個 Android uid 一份資料
                ▼
畫面：WKWebView 放在 guest 畫面（GuestMetalView）底下，guest 在 WebView 的位置挖出透明的洞
```

### Provider

provider 的程式碼跑在每個 app 自己的程序裡，而 app 不能開 vsock（SELinux neverallow），所以 provider 不直接連 host：

- 每個操作是對 IDroidHost 的 ContentProvider（`app.iemu.idroid.host.webview`）的同步 `call()`；IDroidHost 以主機服務通道（capability `webview`）轉給 Andarium，依呼叫者的 uid 區分各 app 的 WebView。IDroidHost 宣告 `forceQueryable`，target SDK 30 以上的 app 才看得到這個 provider。
- 每個 WebView 建立時在 Bundle 裡附一個 `Messenger`，host 的導覽事件、回呼請求由 IDroidHost 經它送回 app 的主執行緒。
- WebViewFactory 以固定的類別名 `com.android.webview.chromium.WebViewChromiumFactoryProviderForT` 的 `create(WebViewDelegate)` 載入 provider，並要求套件的 `com.android.webview.WebViewLibrary` 中繼資料指向一個原生函式庫；provider 的 JNI 函式庫（為 SurfaceView 設 sideband）就擔任這個角色。


- 一個平台簽章的系統套件。`config_webview_packages.xml`（framework overlay，放在 system_ext，才蓋得過 LineageOS 在 product 的清單）把它列在第一個，成為預設；Chromium WebView 列在後面，到 W4 拿掉以前都可以在開發者選項裡切回去。
- `WebViewProvider` 的呼叫轉成通道上的 RPC。同步的 getter（`getUrl`、`getTitle`、`canGoBack`、`getProgress`…）讀 guest 端的快取，由 host 推送的導覽事件更新，不等 host。
- 回呼（`WebViewClient`、`WebChromeClient`）由 host 事件觸發，在 app 的 UI thread 執行。需要回傳值的（`shouldOverrideUrlLoading`、`onJsAlert` 的結果）由 host 端的 WKWebView delegate 等 guest 的回答（completion handler 本來就是非同步的）。
- `androidx.webkit` 的擴充（`WebViewFeature`）：provider 帶 AndroidX 的 glue（`org.chromium.support_lib_glue.SupportLibReflectionUtil`，`Compat`），只回報實作了的功能（設定類、`DOCUMENT_START_SCRIPT`、`WEB_MESSAGE_LISTENER`、`GET_COOKIE_INFO`、`MUTE_AUDIO`，以及 framework API 已涵蓋、AndroidX 直接走 framework 的訊息通道、錯誤、client、service worker、visual state callback），其餘回報不支援，app 自己退回標準 API。`PROXY_OVERRIDE` 不在這裡。

### 畫面合成

guest 用 `drm_hwcomposer` 透過 virtio-gpu 輸出單一 scanout，整個畫面在 guest 裡合成。WebView 的畫面要在 Android 的 view 階層裡（被捲動、被裁切、被其他 view 蓋住），做法比照 SurfaceView：

1. provider 讓 WebView 帶一個 SurfaceView 子 view，對它的 Surface 設 sideband stream（`native_window_set_sideband_stream`，handle 裡是 WebView 的 id）。SurfaceFlinger 會把它當成一個 SIDEBAND layer，位置、裁切、z-order 都照 SurfaceView 的規則。
2. `drm_hwcomposer` 把 SIDEBAND layer 標成 device composition，並要求 SurfaceFlinger 清除 client target 上那塊區域（`ClearClientTarget`），Android 自己合成的畫面就在那裡留下透明的洞。
3. 每一幀的 SIDEBAND layer 清單（id、顯示位置、z-order、透明度）由 drm_hwcomposer 在該幀的 atomic commit 之前，經 virtio-gpu 的私有 context 類型（display layers，capset 24，開在 render node 上）以 SUBMIT_3D 送出；它和該幀的 RESOURCE_FLUSH 走同一條 control queue，host 依序處理，所以清單跟著那一幀生效（Kernarium route p0017 與 `darwin/device/gpu`）。
4. host 端的 Metal layer 改成不透明度依 alpha，WKWebView 放在它底下，依清單擺放與裁切。

觸控：GuestMetalView 的 hit-test 在「洞」的範圍內放行，讓觸控直接落到 WKWebView；洞上面如果有 Android 的 layer（z-order 較高），就照常交給 guest。手勢導覽時，從 SystemUI 返回手勢區開始的觸控另外複製一份給 guest 的觸控螢幕，WKWebView 照樣收到（主機服務 `webview.edges`），返回手勢在網頁上也能用；WebView 收下複本、不交給上層。

### 語意對照

| 項目 | 狀況 |
|---|---|
| 載入、導覽、JS 執行、SSL 錯誤、下載、設定 | 直接對應 WKWebView 的 API 與 delegate；頁面以 `download` 屬性下載的連結也交給 `DownloadListener` |
| 頁面的問題：對話框、檔案選擇、相機與麥克風、位置 | 先問 app，照 `WebChromeClient` 對應方法的語意（host services `webview.api`）；app 不處理時才由裝置顯示自己的。裝置上 iDroid 的相機、麥克風或位置選擇為「關」時直接拒絕、不問；允許還要 app 自己有 Android 的權限。檔案選擇只問覆寫 `onShowFileChooser` 的 app，它選的檔案由 provider 讀出送給 host；其他 app 用裝置的檔案選擇。位置要 iOS 27 起才問 app。WKWebView 沒有 `onJsBeforeUnload` 的問題 |
| 全螢幕（element fullscreen） | WKWebView 自己蓋住整個裝置畫面顯示；app 的 `onShowCustomView` 得到黑色的佔位 view，它的回呼結束全螢幕，離開時 `onHideCustomView` |
| 頁面程序結束 | 覆寫 `onRenderProcessGone` 的 app 收到（系統結束的），回 false 時 app 結束，如 Chromium；沒覆寫的 app，host 重新載入頁面 |
| 縮放、暫停、快取、上一頁清單 | `zoomBy`／`zoomIn`／`zoomOut`／`setInitialScale` 與 `onScaleChanged` 對應 web view 的縮放；雙指縮放要 `supportZoom` 與 `builtInZoomControls` 都開，如 Android；`textZoom` 套成頁面縮放；`onPause`／`pauseTimers` 暫停媒體、擷取改為靜音（JavaScript 計時器照常）；`clearCache` 清 HTTP 快取；`clearHistory` 讓上一頁清單從目前這頁開始（WKWebView 不能刪清單） |
| 背景色 | 不透明的顏色顯示在頁面下；半透明或透明的疊在白色上：web view 在 guest 畫面底下，洞裡看不到 Android 的內容 |
| 儲存（`WebStorage`） | WebKit 依網站（可註冊網域）記錄：`getOrigins` 列出網站，`deleteOrigin` 刪整個網站，app 自服務 origin（`guest-` scheme）的資料只有 `deleteAllData` 刪得到；沒有用量與配額 |
| Service Worker | WKWebView 只給宣告 App-Bound Domains 的 iOS app，iDroid 的頁面沒有 `navigator.serviceWorker`；`ServiceWorkerController` 的設定只保留值 |
| `addJavascriptInterface`（同步、有回傳值） | 注入一段 JS，用 `prompt()` 做同步呼叫；WKUIDelegate 的 prompt handler 會讓 JS 停住等結果 |
| AndroidX `addDocumentStartJavaScript`、`addWebMessageListener` | 每個文件開始時以 WKUserScript 注入所有 frame，順序是 JS interface、listener 的物件、文件開始腳本；JS 依 frame 的 origin（`guest-` scheme 換回原本的）比對規則，規則與 Chromium 相同，由 provider 檢查（不合法就拋 `IllegalArgumentException`）。規則含 `*` 的腳本原樣注入，其他包在只有符合的 frame 才執行的區塊裡（頂層的 `let`／`const`／`class` 因此只在腳本內）。物件經 `WKScriptMessageHandler` 送訊息，host 依 `WKScriptMessage.frameInfo` 的 origin 再檢查一次；`JavaScriptReplyProxy` 的回覆以 `evaluateJavaScript(in: frame)` 送回發訊息的物件，文件換掉就丟棄。限制：只有字串（沒有 `WEB_MESSAGE_ARRAY_BUFFER`、MessagePort）；有 listener 的 app，頁面看得到 `window.webkit`（注入的腳本會刪，WebKit 不讓刪時就留著） |
| `CookieManager`（同步） | guest 端鏡像快取，由 WKHTTPCookieStore 的觀察者更新 |
| app 自己的檔案 | guest 服務的網址改用 `guest-` 開頭的 scheme，WKWebView 以 WKURLSchemeHandler 向 guest 要內容：`file:///android_asset/a.html` 在裝置上是 `guest-file://localhost/android_asset/a.html`，`content:` 是 `guest-content:`；app 的 `shouldInterceptRequest` 先回答 |
| http(s) 的 `shouldInterceptRequest`、`onLoadResource` | client 覆寫了 `shouldInterceptRequest` 時，provider 告訴 host（`webview.intercept`），這個 app 的 WKWebsiteDataStore 改經 Andarium 內建的本機代理（`proxyConfigurations`；HTTP CONNECT，只聽 loopback，要 guest 這次執行的帳密，代理不在時不直連）。代理以 guest 這次執行時在記憶體產生的 P-256 金鑰為每個網域簽憑證、拆開 TLS；WebKit 的憑證委派只在 data store 用代理、而且憑證的公鑰就是這把金鑰時接受，金鑰與帳密不寫進任何地方。每個 HTTP 請求（主框架、iframe、一般網站的子資源、fetch／XHR、`<video>` 與 HLS）都在背景執行緒問 client：回答的就是回應，沒回答的由代理上網抓（HTTPS 經 iOS 驗證，iOS 不信任的憑證問 `onReceivedSslError`）；client 也覆寫了 `onLoadResource` 時，每個經代理的載入都通知它。頁面仍是原本的 https origin（secure context、Secure cookie、cookie 由 WebKit 收送），`getCertificate` 是伺服器的憑證。限制：WebSocket 不問 client（與 Chromium 相同），直接接到伺服器；127.0.0.1、::1、裝置自己的位址與 169.254/16 不經代理，不問 client；WebRTC 不經代理；WebKit 的 HTTP 快取在代理之前，快取裡的回應不經代理、不問 client（Chromium 先問 client 再查快取）；client 看不到 request body（與 Android 相同）；同一個 app 有多個 WebView 時，請求依主框架的網址、Referer 與最近的導覽分給其中一個；WebKit 不採用經過委派接受的連線上的 HSTS，改由代理記住伺服器的 HSTS，iOS 內建的預載清單照常 |
| host 沒有代理（IPA 24 以前） | app 的 `loadUrl` 載入 http(s) 網址而 client 回答了主框架時，這個 origin 改用 `guest-https:`（WebViewAssetLoader、Capacitor、Cordova 的做法），頁面的相對網址都回到 client，client 不回答的才由 guest 上網抓。頁面的 `location` 看得到 `guest-` scheme，app 的回呼與 getter 都換回原本的網址。限制：一般網站的子資源不經過 client，頁面以絕對網址引用自服務 origin 的子資源時會走網路 |
| 輸入 | WKWebView 自己叫出 iOS 鍵盤；guest 的輸入法不參與 |
| 引擎差異（Blink 對 WebKit） | 只認 Chrome 的網站會有問題，無解 |

## 分階段

| 階段 | 內容 | 驗收 |
|---|---|---|
| W1 原生 layer | SurfaceView + sideband → `drm_hwcomposer` → 透明洞 + 每幀清單 → host 擺放一個原生 view；觸控穿透 | 一個測試 app 的 RecyclerView 裡有一塊 host 畫的色塊，捲動時對齊、被 dialog 蓋住時正確 |
| W2 最小 provider | `loadUrl`、導覽回呼、`evaluateJavascript`、基本 `WebSettings`、`WebViewClient`／`WebChromeClient` 常用回呼 | 範例 app 能瀏覽、捲動、回上一頁 |
| W3 完整 API | JS interface、Cookie、檔案選擇、下載、權限、`WebMessagePort`、資料隔離；頁面的問題先問 app、儲存、縮放、全螢幕 | 常見 app（登入頁、內嵌說明頁、Tauri 式 app）可用；Kernarium 的 WebView probe（`android-webview`）全部通過 |
| W4 收尾 | 映像拿掉 Chromium WebView；`ACTION_VIEW` http(s) 與 Custom Tabs 改走 Safari／SFSafariViewController，OAuth 走 ASWebAuthenticationSession | 映像驗證通過，沒有 Chromium |

W1 是整個設計的風險所在，先做。原生 layer 機制之後也給相機預覽、影片（AVSampleBufferDisplayLayer）和地圖用。

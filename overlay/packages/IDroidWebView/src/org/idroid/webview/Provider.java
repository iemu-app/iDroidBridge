// SPDX-License-Identifier: Apache-2.0
package org.idroid.webview;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.print.PrintDocumentAdapter;
import android.util.Base64;
import android.util.Log;
import android.util.SparseArray;
import android.view.DragEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewStructure;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewProvider;
import android.webkit.WebViewRenderProcess;
import android.webkit.WebViewRenderProcessClient;
import android.widget.AbsoluteLayout;

import org.idroid.pieces.Pieces;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * One Android WebView, shown with a web view of the device. A SurfaceView
 * fills the WebView and carries a sideband stream naming the region the host
 * fills; the page lives on the device, so it takes its own touches, scrolls
 * itself and draws nothing in Android. The device reports what the page does
 * (WebViewRelay in org.idroid.host), and the getters read the last report.
 */
final class Provider implements WebViewProvider, WebViewProvider.ViewDelegate,
        WebViewProvider.ScrollDelegate {
    private static final WebViewClient DEFAULT_CLIENT = new WebViewClient();
    private static final WebChromeClient DEFAULT_CHROME = new WebChromeClient();

    private final WebView mWebView;
    private final WebView.PrivateAccess mPrivate;
    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Messenger mMessenger = new Messenger(new Handler(Looper.getMainLooper(), this::onHost));
    private final Settings mSettings = new Settings(this::sendSettings);
    private final SparseArray<ValueCallback<String>> mResults = new SparseArray<>();
    private int mNextRequest = 1;
    /** The host's view, -1 without one. */
    private volatile int mId = -1;
    private SurfaceView mSurface;
    private volatile WebViewClient mClient;
    private WebChromeClient mChrome;
    private DownloadListener mDownloads;
    /** The objects the page's scripts reach (addJavascriptInterface), by name. */
    private final Map<String, Object> mInterfaces = new HashMap<>();
    /** Android calls an application's objects on a thread of their own. */
    private static Handler sBridge;
    /** Each load the application asks for; a later one wins over one still asking its client. */
    private int mLoadGeneration;
    /** The http: and https: origins the application serves itself (Local). */
    private final Set<String> mIntercepted = new HashSet<>();
    /** The page the application last gave as text, with its base, while no other load followed. */
    private String mDataPage;
    private String mDataBase;
    /** The client's answer for the main frame the WebView loads, asked before the load. */
    private WebResourceResponse mPrefetched;
    /** The scripts and message listeners AndroidX WebKit has the WebView inject. */
    private final Injection mInjection;
    private InvocationHandler mCompat;

    // The page as last reported.
    private String mUrl;
    private String mOriginalUrl;
    private String mTitle;
    private int mProgress;
    private boolean mCanGoBack;
    private boolean mCanGoForward;

    Provider(WebView webView, WebView.PrivateAccess privateAccess) {
        mWebView = webView;
        mPrivate = privateAccess;
        mContext = webView.getContext();
        mInjection = new Injection(webView, this::call);
    }

    /** The WebView's side of AndroidX WebKit's boundary (Compat). */
    synchronized InvocationHandler compat() {
        if (mCompat == null) mCompat = mInjection.boundary();
        return mCompat;
    }

    // ---- WebViewProvider ----

    @Override
    public void init(Map<String, Object> javaScriptInterfaces, boolean privateBrowsing) {
        // Android's default since API 30: an application's pages read its files only when it says so.
        mSettings.setAllowFileAccess(mContext.getApplicationInfo().targetSdkVersion < Build.VERSION_CODES.R);
        Bundle extras = new Bundle();
        extras.putParcelable("messenger", mMessenger);
        Bundle made = Host.call(mContext, "create", extras);
        if (javaScriptInterfaces != null) mInterfaces.putAll(javaScriptInterfaces);
        if (made == null) {
            Log.w(Host.TAG, "no host for a WebView: it shows nothing");
        } else {
            mId = made.getInt("id", -1);
            sendSettings();
            sendInterfaces();
        }
        mSurface = new SurfaceView(mContext);
        mSurface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (mId >= 0) Sideband.set(holder.getSurface(), mId);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {}
        });
        mWebView.addView(mSurface, new AbsoluteLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, 0, 0));
    }

    private void call(String method, Bundle extras) {
        if (mId >= 0) Host.call(mContext, method, mId, extras);
    }

    private void sendSettings() {
        Bundle extras = new Bundle();
        extras.putBoolean("js", mSettings.javaScript());
        String agent = mSettings.userAgentOverride();
        if (agent != null) extras.putString("ua", agent);
        call("settings", extras);
    }

    /** Whether the page may call `method`: Android asks applications for an annotation since API 17. */
    private boolean callable(Method method) {
        if (method.getDeclaringClass() == Object.class) return false;
        return mContext.getApplicationInfo().targetSdkVersion < 17
                || method.isAnnotationPresent(JavascriptInterface.class);
    }

    private void sendInterfaces() {
        JSONObject interfaces = new JSONObject();
        try {
            for (Map.Entry<String, Object> entry : mInterfaces.entrySet()) {
                Set<String> names = new LinkedHashSet<>();
                for (Method method : entry.getValue().getClass().getMethods()) {
                    if (callable(method)) names.add(method.getName());
                }
                interfaces.put(entry.getKey(), new JSONArray(names));
            }
        } catch (JSONException e) {
            return;
        }
        Bundle extras = new Bundle();
        extras.putString("interfaces", interfaces.toString());
        call("interfaces", extras);
    }

    /** A page's call of one of the objects, on the bridge thread; its result goes back as JSON. */
    private void invoke(int request, String object, String name, String arguments) {
        Object target = mInterfaces.get(object);
        String result = null;
        if (target != null) {
            try {
                JSONArray values = new JSONArray(arguments);
                for (Method method : target.getClass().getMethods()) {
                    if (!method.getName().equals(name) || method.getParameterCount() != values.length()
                            || !callable(method)) continue;
                    Object returned = method.invoke(target, Bridge.arguments(method.getParameterTypes(), values));
                    result = method.getReturnType() == void.class ? null : Bridge.json(returned);
                    break;
                }
            } catch (ReflectiveOperationException | JSONException | RuntimeException e) {
                Log.w(Host.TAG, "a page's call of " + object + "." + name + ": " + e);
            }
        }
        Bundle extras = new Bundle();
        extras.putInt("req", request);
        if (result != null) extras.putString("result", result);
        call("invoked", extras);
    }

    private static synchronized Handler bridge() {
        if (sBridge == null) {
            HandlerThread thread = new HandlerThread("JavaBridge");
            thread.start();
            sBridge = new Handler(thread.getLooper());
        }
        return sBridge;
    }

    private void navigate(String action) {
        Bundle extras = new Bundle();
        extras.putString("action", action);
        call("navigate", extras);
    }

    @Override
    public void destroy() {
        call("destroy", new Bundle());
        mId = -1;
        mClient = null;
        mChrome = null;
        mResults.clear();
        if (mSurface != null) mWebView.removeView(mSurface);
    }

    @Override
    public void loadUrl(String url, Map<String, String> additionalHttpHeaders) {
        if (url == null) return;
        if (url.startsWith("javascript:")) {
            evaluateJavaScript(Uri.decode(url.substring("javascript:".length())), null);
            return;
        }
        if (mOriginalUrl == null) mOriginalUrl = url;
        mDataPage = null;
        int generation = ++mLoadGeneration;
        synchronized (this) {
            mPrefetched = null;
        }
        String served = Local.served(url);
        if (served != null) {
            load(served, additionalHttpHeaders);
            return;
        }
        WebViewClient client = mClient;
        if (!Local.isWeb(url) || !intercepts(client)) {
            load(url, additionalHttpHeaders);
            return;
        }
        // Whether the application serves the page itself, it says on a thread
        // of its own, as Android's WebView asks it from its IO thread.
        Loader.execute(() -> {
            WebResourceResponse response = null;
            try {
                response = client.shouldInterceptRequest(mWebView, new Request(url, true, "GET",
                        additionalHttpHeaders));
            } catch (RuntimeException e) {
                Log.w(Host.TAG, "shouldInterceptRequest " + url + ": " + e);
            }
            WebResourceResponse answer = response;
            mMain.post(() -> {
                if (generation != mLoadGeneration) return;
                if (answer == null) {
                    load(url, additionalHttpHeaders);
                    return;
                }
                mIntercepted.add(Local.origin(url));
                synchronized (Provider.this) {
                    mPrefetched = answer;
                }
                load(Local.intercepted(url), additionalHttpHeaders);
            });
        });
    }

    private void load(String url, Map<String, String> additionalHttpHeaders) {
        Bundle extras = new Bundle();
        extras.putString("url", url);
        if (additionalHttpHeaders != null) {
            Bundle headers = new Bundle();
            for (Map.Entry<String, String> header : additionalHttpHeaders.entrySet()) {
                headers.putString(header.getKey(), header.getValue());
            }
            extras.putBundle("headers", headers);
        }
        call("load", extras);
    }

    /** Whether the client answers requests itself: most leave Android's to the network. */
    private static boolean intercepts(WebViewClient client) {
        if (client == null) return false;
        try {
            Class<?> type = client.getClass();
            return type.getMethod("shouldInterceptRequest", WebView.class, WebResourceRequest.class)
                            .getDeclaringClass() != WebViewClient.class
                    || type.getMethod("shouldInterceptRequest", WebView.class, String.class)
                            .getDeclaringClass() != WebViewClient.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }

    /**
     * The device's URL for a page's base URL: one the guest serves for the
     * application's files, and for an origin it has served a page of itself.
     * Another http: or https: base stays: the page's cookies and storage are
     * those of the web origin.
     */
    private String deviceBase(String baseUrl) {
        String served = Local.served(baseUrl);
        if (served != null) return served;
        if (Local.isWeb(baseUrl) && mIntercepted.contains(Local.origin(baseUrl))) return Local.intercepted(baseUrl);
        return baseUrl;
    }

    @Override
    public void loadUrl(String url) {
        loadUrl(url, null);
    }

    /** As Android's WebView: a URL that is not a network one loads without the data. */
    @Override
    public void postUrl(String url, byte[] postData) {
        if (url == null || postData == null || !Local.isWeb(url)) {
            loadUrl(url, null);
            return;
        }
        if (mOriginalUrl == null) mOriginalUrl = url;
        mDataPage = null;
        ++mLoadGeneration;
        Bundle extras = new Bundle();
        extras.putString("url", url);
        extras.putByteArray("body", postData);
        call("post", extras);
    }

    @Override
    public void loadData(String data, String mimeType, String encoding) {
        loadDataWithBaseURL(null, data, mimeType, encoding, null);
    }

    @Override
    public void loadDataWithBaseURL(String baseUrl, String data, String mimeType, String encoding,
            String historyUrl) {
        String text = data == null ? "" : data;
        if ("base64".equalsIgnoreCase(encoding)) {
            try {
                text = new String(Base64.decode(text, Base64.DEFAULT), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                text = "";
            }
        }
        ++mLoadGeneration;
        mDataPage = text;
        mDataBase = baseUrl;
        Bundle extras = new Bundle();
        extras.putString("html", text);
        if (baseUrl != null) extras.putString("base", deviceBase(baseUrl));
        call("html", extras);
    }

    @Override
    public void evaluateJavaScript(String script, ValueCallback<String> resultCallback) {
        if (mId < 0) {
            if (resultCallback != null) mMain.post(() -> resultCallback.onReceiveValue(null));
            return;
        }
        int request = mNextRequest++;
        if (resultCallback != null) mResults.put(request, resultCallback);
        Bundle extras = new Bundle();
        extras.putInt("req", request);
        extras.putString("script", script == null ? "" : script);
        call("eval", extras);
    }

    @Override
    public void stopLoading() {
        navigate("stop");
    }

    @Override
    public void reload() {
        navigate("reload");
    }

    @Override
    public boolean canGoBack() {
        return mCanGoBack;
    }

    @Override
    public void goBack() {
        navigate("back");
    }

    @Override
    public boolean canGoForward() {
        return mCanGoForward;
    }

    @Override
    public void goForward() {
        navigate("forward");
    }

    @Override
    public boolean canGoBackOrForward(int steps) {
        return steps == 0 || (steps == -1 && mCanGoBack) || (steps == 1 && mCanGoForward);
    }

    @Override
    public void goBackOrForward(int steps) {
        if (steps < 0) goBack();
        else if (steps > 0) goForward();
    }

    @Override
    public String getUrl() {
        return mUrl;
    }

    @Override
    public String getOriginalUrl() {
        return mOriginalUrl != null ? mOriginalUrl : mUrl;
    }

    @Override
    public String getTitle() {
        return mTitle;
    }

    @Override
    public int getProgress() {
        return mProgress;
    }

    @Override
    public int getContentHeight() {
        float density = mContext.getResources().getDisplayMetrics().density;
        return (int) (mWebView.getHeight() / density);
    }

    @Override
    public int getContentWidth() {
        float density = mContext.getResources().getDisplayMetrics().density;
        return (int) (mWebView.getWidth() / density);
    }

    @Override
    public float getScale() {
        return mContext.getResources().getDisplayMetrics().density;
    }

    @Override
    public void setWebViewClient(WebViewClient client) {
        mClient = client;
    }

    @Override
    public WebViewClient getWebViewClient() {
        return mClient != null ? mClient : DEFAULT_CLIENT;
    }

    @Override
    public void setWebChromeClient(WebChromeClient client) {
        mChrome = client;
    }

    @Override
    public WebChromeClient getWebChromeClient() {
        return mChrome != null ? mChrome : DEFAULT_CHROME;
    }

    @Override
    public WebSettings getSettings() {
        return mSettings;
    }

    @Override
    public WebBackForwardList copyBackForwardList() {
        return new History();
    }

    @Override
    public WebView.HitTestResult getHitTestResult() {
        return new WebView.HitTestResult();
    }

    @Override
    public void insertVisualStateCallback(long requestId, WebView.VisualStateCallback callback) {
        if (callback != null) mMain.post(() -> callback.onComplete(requestId));
    }

    @Override
    public void requestFocusNodeHref(Message hrefMsg) {
        if (hrefMsg != null) hrefMsg.sendToTarget();
    }

    @Override
    public void requestImageRef(Message msg) {
        if (msg != null) msg.sendToTarget();
    }

    @Override
    public void documentHasImages(Message response) {
        if (response != null) response.sendToTarget();
    }

    @Override
    public Picture capturePicture() {
        return new Picture();
    }

    @Override
    public WebMessagePort[] createWebMessageChannel() {
        return new WebMessagePort[0];
    }

    // What the device's web view does on its own, or iDroid does not offer yet.
    @Override public void setHorizontalScrollbarOverlay(boolean overlay) {}
    @Override public void setVerticalScrollbarOverlay(boolean overlay) {}
    @Override public boolean overlayHorizontalScrollbar() { return false; }
    @Override public boolean overlayVerticalScrollbar() { return false; }
    @Override public int getVisibleTitleHeight() { return 0; }
    @Override public SslCertificate getCertificate() { return null; }
    @Override public void setCertificate(SslCertificate certificate) {}
    @Override public void savePassword(String host, String username, String password) {}
    @Override public void setHttpAuthUsernamePassword(String host, String realm, String username, String password) {}
    @Override public String[] getHttpAuthUsernamePassword(String host, String realm) { return null; }
    @Override public void setNetworkAvailable(boolean networkUp) {}
    private static final String SAVED_URL = "org.idroid.webview.url";
    private static final String SAVED_PAGE = "org.idroid.webview.page";
    private static final String SAVED_BASE = "org.idroid.webview.base";
    /**
     * The longest page loadData gave that saveState keeps. The activity's
     * state reaches the system in one binder transaction (about 1 MiB with
     * everything else in it); a longer page is not saved, and the
     * application loads it again as it would without saved state.
     */
    private static final int SAVED_PAGE_CHARS = 128 * 1024;

    /**
     * What the page is, for an activity that comes back (a rotation): its URL,
     * or the text the application gave. The device's history stays behind.
     */
    @Override
    public WebBackForwardList saveState(Bundle outState) {
        if (outState == null) return null;
        boolean data = mDataPage != null && (mUrl == null || mUrl.isEmpty() || mUrl.equals("about:blank")
                || mUrl.equals(mDataBase));
        if (data && mDataPage.length() > SAVED_PAGE_CHARS) {
            return null;
        } else if (data) {
            outState.putString(SAVED_PAGE, mDataPage);
            if (mDataBase != null) outState.putString(SAVED_BASE, mDataBase);
        } else if (mUrl != null && !mUrl.isEmpty()) {
            outState.putString(SAVED_URL, mUrl);
        } else {
            return null;
        }
        return copyBackForwardList();
    }

    @Override
    public WebBackForwardList restoreState(Bundle inState) {
        if (inState == null) return null;
        String page = inState.getString(SAVED_PAGE);
        String url = inState.getString(SAVED_URL);
        if (page != null) loadDataWithBaseURL(inState.getString(SAVED_BASE), page, "text/html", "utf-8", null);
        else if (url != null) loadUrl(url);
        else return null;
        return copyBackForwardList();
    }
    @Override public boolean savePicture(Bundle b, File dest) { return false; }
    @Override public boolean restorePicture(Bundle b, File src) { return false; }
    @Override public void saveWebArchive(String filename) {}
    @Override public void saveWebArchive(String basename, boolean autoname, ValueCallback<String> callback) {
        if (callback != null) mMain.post(() -> callback.onReceiveValue(null));
    }
    @Override public boolean isPrivateBrowsingEnabled() { return false; }
    @Override public boolean pageUp(boolean top) { return false; }
    @Override public boolean pageDown(boolean bottom) { return false; }
    @Override public void clearView() {}
    @Override public PrintDocumentAdapter createPrintDocumentAdapter(String documentName) { return null; }
    @Override public void setInitialScale(int scaleInPercent) {}
    @Override public void invokeZoomPicker() {}
    @Override public Bitmap getFavicon() { return null; }
    @Override public String getTouchIconUrl() { return null; }
    @Override public void pauseTimers() {}
    @Override public void resumeTimers() {}
    @Override public void onPause() {}
    @Override public void onResume() {}
    @Override public boolean isPaused() { return false; }
    @Override public void freeMemory() {}
    @Override public void clearCache(boolean includeDiskFiles) {}
    @Override public void clearFormData() {}
    @Override public void clearHistory() {}
    @Override public void clearSslPreferences() {}
    @Override public void setFindListener(WebView.FindListener listener) {}
    @Override public void findNext(boolean forward) {}
    @Override public int findAll(String find) { return 0; }
    @Override public void findAllAsync(String find) {}
    @Override public boolean showFindDialog(String text, boolean showIme) { return false; }
    @Override public void clearMatches() {}
    @Override public WebViewRenderProcess getWebViewRenderProcess() { return null; }
    @Override public void setWebViewRenderProcessClient(Executor executor, WebViewRenderProcessClient client) {}
    @Override public WebViewRenderProcessClient getWebViewRenderProcessClient() { return null; }
    @Override public void setDownloadListener(DownloadListener listener) { mDownloads = listener; }
    @Override public void setPictureListener(WebView.PictureListener listener) {}
    @Override public void addJavascriptInterface(Object obj, String interfaceName) {
        if (obj == null || interfaceName == null) return;
        mInterfaces.put(interfaceName, obj);
        sendInterfaces();
    }
    @Override public void removeJavascriptInterface(String interfaceName) {
        if (mInterfaces.remove(interfaceName) != null) sendInterfaces();
    }
    @Override public void postMessageToMainFrame(WebMessage message, Uri targetOrigin) {}
    @Override public void setMapTrackballToArrowKeys(boolean setMap) {}
    @Override public void flingScroll(int vx, int vy) {}
    @Override public View getZoomControls() { return null; }
    @Override public boolean canZoomIn() { return false; }
    @Override public boolean canZoomOut() { return false; }
    @Override public boolean zoomBy(float zoomFactor) { return false; }
    @Override public boolean zoomIn() { return false; }
    @Override public boolean zoomOut() { return false; }
    @Override public void dumpViewHierarchyWithProperties(BufferedWriter out, int level) {}
    @Override public View findHierarchyView(String className, int hashCode) { return null; }
    @Override public void setRendererPriorityPolicy(int rendererRequestedPriority, boolean waivedWhenNotVisible) {}
    @Override public int getRendererRequestedPriority() { return WebView.RENDERER_PRIORITY_IMPORTANT; }
    @Override public boolean getRendererPriorityWaivedWhenNotVisible() { return false; }
    @Override public void notifyFindDialogDismissed() {}

    @Override
    public ViewDelegate getViewDelegate() {
        return this;
    }

    @Override
    public ScrollDelegate getScrollDelegate() {
        return this;
    }

    // ---- What the device reports ----

    private boolean onHost(Message message) {
        Bundle data = message.getData();
        // A large value (a script's result, a page's message) stays with the relay until taken.
        if (!Pieces.fetch(data, (token, offset) -> Host.take(mContext, token, offset))) {
            Log.w(Host.TAG, "a value in message " + message.what + " could not be taken");
        }
        switch (message.what) {
            case Host.STATE: {
                mUrl = Local.guest(data.getString("url"));
                String title = data.getString("title");
                int progress = data.getInt("progress");
                mCanGoBack = data.getBoolean("back");
                mCanGoForward = data.getBoolean("forward");
                boolean titled = title != null && !title.isEmpty() && !title.equals(mTitle);
                boolean advanced = progress != mProgress;
                mTitle = title;
                mProgress = progress;
                if (mChrome != null && titled) mChrome.onReceivedTitle(mWebView, title);
                if (mChrome != null && advanced) mChrome.onProgressChanged(mWebView, progress);
                break;
            }
            case Host.PAGE: {
                String url = Local.guest(data.getString("url"));
                mUrl = url;
                if (mClient == null) break;
                if (data.getBoolean("finished")) mClient.onPageFinished(mWebView, url);
                else mClient.onPageStarted(mWebView, url, null);
                break;
            }
            case Host.RESULT: {
                int request = data.getInt("req");
                ValueCallback<String> callback = mResults.get(request);
                mResults.remove(request);
                if (callback != null) callback.onReceiveValue(data.getString("value"));
                break;
            }
            case Host.ERROR:
                if (mClient != null) {
                    mClient.onReceivedError(mWebView, new Request(Local.guest(data.getString("url")), false, false),
                            new Failure(data.getInt("code"), data.getString("description")));
                }
                break;
            case Host.DECIDE: {
                String reported = data.getString("url");
                String url = Local.guest(reported);
                boolean gesture = data.getBoolean("gesture");
                boolean override;
                if (mClient != null) {
                    override = mClient.shouldOverrideUrlLoading(mWebView,
                            new Request(url, gesture, data.getBoolean("redirect")));
                } else {
                    // Without a client, a link the person follows leaves for
                    // the application that handles it, as in Android's WebView.
                    override = gesture && openElsewhere(url);
                }
                // A link that names an origin the application serves, rather
                // than reaching it relatively, goes to the application too.
                if (!override && !Local.isServed(reported) && mIntercepted.contains(Local.origin(url))) {
                    override = true;
                    mMain.post(() -> loadUrl(url));
                }
                Bundle extras = new Bundle();
                extras.putInt("req", data.getInt("req"));
                extras.putBoolean("override", override);
                call("decided", extras);
                break;
            }
            case Host.RECONNECTED:
                sendSettings();
                sendInterfaces();
                mInjection.resend();
                if (mUrl != null && !mUrl.isEmpty()) loadUrl(mUrl);
                break;
            case Host.INVOKE: {
                int request = data.getInt("req");
                String object = data.getString("object");
                String name = data.getString("method");
                String arguments = data.getString("args", "[]");
                bridge().post(() -> invoke(request, object, name, arguments));
                break;
            }
            case Host.DOWNLOAD:
                if (mDownloads != null) {
                    mDownloads.onDownloadStart(Local.guest(data.getString("url")), mSettings.getUserAgentString(),
                            data.getString("disposition"), data.getString("mime"), data.getLong("length", -1));
                }
                break;
            case Host.REQUEST: {
                Map<String, String> headers = new HashMap<>();
                Bundle given = data.getBundle("headers");
                if (given != null) for (String name : given.keySet()) headers.put(name, given.getString(name));
                Loader.serve(mLoaderOwner, data.getInt("req"), Local.guest(data.getString("url")),
                        data.getString("method", "GET"), headers, data.getBoolean("main"));
                break;
            }
            case Host.CANCEL:
                Loader.cancel(data.getInt("req"));
                break;
            case Host.MESSAGE:
                mInjection.deliver(data);
                break;
            default:
                return false;
        }
        return true;
    }

    /** What a page's request for a URL the guest serves reads of this WebView, from its own thread. */
    private final Loader.Owner mLoaderOwner = new Loader.Owner() {
        @Override public Context context() { return mContext; }
        @Override public WebView view() { return mWebView; }
        @Override public WebViewClient client() { return mClient; }
        @Override public boolean fileAccess() { return mSettings.getAllowFileAccess(); }
        @Override public boolean contentAccess() { return mSettings.getAllowContentAccess(); }

        @Override
        public WebResourceResponse takePrefetched() {
            synchronized (Provider.this) {
                WebResourceResponse prefetched = mPrefetched;
                mPrefetched = null;
                return prefetched;
            }
        }

        @Override
        public void send(String method, Bundle extras) {
            int id = mId;
            if (id >= 0) Host.call(mContext, method, id, extras);
        }
    };

    private boolean openElsewhere(String url) {
        try {
            mContext.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    // ---- ViewDelegate: the WebView is a plain view around its SurfaceView ----

    @Override public boolean shouldDelayChildPressedState() { return false; }
    @Override public void onProvideVirtualStructure(ViewStructure structure) {}
    @Override public AccessibilityNodeProvider getAccessibilityNodeProvider() { return null; }
    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {}
    @Override public void onInitializeAccessibilityEvent(AccessibilityEvent event) {}
    @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
        return mPrivate.super_performAccessibilityAction(action, arguments);
    }
    @Override public void setOverScrollMode(int mode) {}
    @Override public void setScrollBarStyle(int style) {}
    @Override public void onDrawVerticalScrollBar(Canvas canvas, Drawable scrollBar, int l, int t, int r, int b) {}
    @Override public void onOverScrolled(int scrollX, int scrollY, boolean clampedX, boolean clampedY) {}
    @Override public void onWindowVisibilityChanged(int visibility) {}
    @Override public void onDraw(Canvas canvas) {}
    @Override public void setLayoutParams(ViewGroup.LayoutParams layoutParams) {
        mPrivate.super_setLayoutParams(layoutParams);
    }
    @Override public boolean performLongClick() { return mPrivate.super_performLongClick(); }
    @Override public void onConfigurationChanged(Configuration newConfig) {}
    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) { return null; }
    @Override public boolean onDragEvent(DragEvent event) { return false; }
    @Override public boolean onKeyMultiple(int keyCode, int repeatCount, KeyEvent event) { return false; }
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) { return false; }
    @Override public boolean onKeyUp(int keyCode, KeyEvent event) { return false; }
    @Override public void onAttachedToWindow() {}
    @Override public void onDetachedFromWindow() {}
    @Override public void onVisibilityChanged(View changedView, int visibility) {}
    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {}
    @Override public void onFocusChanged(boolean focused, int direction, Rect previouslyFocusedRect) {}
    @Override public boolean setFrame(int left, int top, int right, int bottom) {
        return mPrivate.super_setFrame(left, top, right, bottom);
    }
    @Override public void onSizeChanged(int w, int h, int ow, int oh) {}
    @Override public void onScrollChanged(int l, int t, int oldl, int oldt) {}
    @Override public boolean dispatchKeyEvent(KeyEvent event) { return mPrivate.super_dispatchKeyEvent(event); }
    @Override public boolean onTouchEvent(MotionEvent ev) { return false; }
    @Override public boolean onHoverEvent(MotionEvent event) { return mPrivate.super_onHoverEvent(event); }
    @Override public boolean onGenericMotionEvent(MotionEvent event) {
        return mPrivate.super_onGenericMotionEvent(event);
    }
    @Override public boolean onTrackballEvent(MotionEvent ev) { return false; }
    @Override public boolean requestFocus(int direction, Rect previouslyFocusedRect) {
        return mPrivate.super_requestFocus(direction, previouslyFocusedRect);
    }
    @Override public void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {}
    @Override public boolean requestChildRectangleOnScreen(View child, Rect rect, boolean immediate) { return false; }
    @Override public void setBackgroundColor(int color) {}
    @Override public void setLayerType(int layerType, Paint paint) {}
    @Override public void preDispatchDraw(Canvas canvas) {}
    @Override public void onStartTemporaryDetach() {}
    @Override public void onFinishTemporaryDetach() {}
    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {}
    @Override public Handler getHandler(Handler originalHandler) { return originalHandler; }
    @Override public View findFocus(View originalFocusedView) { return originalFocusedView; }

    // ---- ScrollDelegate: the page scrolls on the device ----

    @Override public int computeHorizontalScrollRange() { return mWebView.getWidth(); }
    @Override public int computeHorizontalScrollOffset() { return 0; }
    @Override public int computeVerticalScrollRange() { return mWebView.getHeight(); }
    @Override public int computeVerticalScrollOffset() { return 0; }
    @Override public int computeVerticalScrollExtent() { return mWebView.getHeight(); }
    @Override public void computeScroll() {}
}

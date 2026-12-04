// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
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
import android.view.ViewParent;
import android.view.ViewStructure;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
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

import app.iemu.idroid.pieces.Pieces;
import app.iemu.idroid.sideband.Sideband;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/**
 * One Android WebView, shown with a web view of the device. A SurfaceView
 * fills the WebView and carries a sideband stream naming the region the host
 * fills; the page lives on the device, so it takes its own touches, scrolls
 * itself and draws nothing in Android. The device reports what the page does
 * (WebViewRelay in app.iemu.idroid.host), and the getters read the last report.
 */
final class Provider implements WebViewProvider, WebViewProvider.ViewDelegate,
        WebViewProvider.ScrollDelegate {
    static {
        // Sideband's native half is in the provider's own library.
        System.loadLibrary("idroidwebview");
    }

    private static final WebViewClient DEFAULT_CLIENT = new WebViewClient();
    private static final WebChromeClient DEFAULT_CHROME = new WebChromeClient();

    private final WebView mWebView;
    private final WebView.PrivateAccess mPrivate;
    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Messenger mMessenger = new Messenger(new Handler(Looper.getMainLooper(), this::onHost));
    private final Settings mSettings = new Settings(this::sendSettings, this::sendOptions);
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
    /** The WebView's message channels. */
    private final Ports mPorts = new Ports(this::call);
    /** Whether the client answers the pages' requests, through the device's proxy. */
    private final Interception mInterception = new Interception(this::ask);
    /** Where the back gesture starts, as the device hears it. */
    private final BackBands mBackBands;
    /** Where the page is scrolled and how large it is, as last reported, in the device's points:
     * x, y, content width and height, view width and height, zoom. */
    private double[] mScroll;
    /** A report of the page's scrolling is being applied to the view, not asked of the device. */
    private boolean mApplyingScroll;
    private SslCertificate mCertificate;
    private WebView.FindListener mFindListener;
    /** PDFs the device makes for printing, by request. */
    private final SparseArray<BiConsumer<byte[], String>> mPrints = new SparseArray<>();
    /** What the last long press was on. */
    private WebView.HitTestResult mHitTest;
    private String mHitHref = "";
    private String mHitSrc = "";
    private String mHitTitle = "";
    /** The windows the application shows, as its WebChromeClient's onCreateWindow hands them over. */
    private final Handler mWindows = new Handler(Looper.getMainLooper(), this::onWindowCreated);

    // The page as last reported.
    private String mUrl;
    private String mOriginalUrl;
    private String mTitle;
    private int mProgress;
    private boolean mCanGoBack;
    private boolean mCanGoForward;
    /** The back-forward list of the last state: its pages' addresses and titles, and the current one. */
    private List<String> mHistoryUrls = new ArrayList<>();
    private List<String> mHistoryTitles = new ArrayList<>();
    private int mHistoryIndex = -1;

    // What the newer messages (`webview.api`) carry.
    /** Every WebView of the process, for what applies to all of them: debugging and timers. */
    private static final Set<Provider> sLive = Collections.newSetFromMap(new WeakHashMap<>());
    private static boolean sDebugging;
    private static boolean sTimersPaused;
    private boolean mPaused;
    private boolean mMuted;
    private int mBackground = Color.WHITE;
    private boolean mBackgroundSet;
    /** The options last sent, so that a repeat sends nothing. */
    private String mOptionsSent;
    private Bitmap mFavicon;
    private String mTouchIcon;
    /** The page's zoom (device points per CSS pixel) and its limits, as last reported; 0 before a report. */
    private double mZoom;
    private double mZoomMin;
    private double mZoomMax;
    /** setInitialScale's percentage, 0 for the page's own; sent once the view's scale is known. */
    private int mInitialScale;
    private boolean mInitialScaleSent;
    /** What onShowCustomView gave the application while the page is in fullscreen. */
    private View mCustomView;

    Provider(WebView webView, WebView.PrivateAccess privateAccess) {
        mWebView = webView;
        mPrivate = privateAccess;
        mContext = webView.getContext();
        mInjection = new Injection(webView, this::call);
        mBackBands = new BackBands(webView, this::call);
    }

    /** The WebView's side of AndroidX WebKit's boundary (Compat): muting here, the rest in Injection. */
    synchronized InvocationHandler compat() {
        if (mCompat != null) return mCompat;
        Compat.Handler injected = (Compat.Handler) mInjection.boundary();
        mCompat = new Compat.Handler(false) {
            @Override
            Object call(String name, Object[] args) throws Exception {
                switch (name) {
                    case "setAudioMuted":
                        setMuted((Boolean) args[0]);
                        return null;
                    case "isAudioMuted":
                        return mMuted;
                    default:
                        return injected.call(name, args);
                }
            }
        };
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
        synchronized (sLive) {
            sLive.add(this);
        }
        if (made == null) {
            Log.w(Host.TAG, "no host for a WebView: it shows nothing");
        } else {
            mId = made.getInt("id", -1);
            sendSettings();
            sendInterfaces();
            sendOptions();
            if (sTimersPaused) sendFrame("webview.timers", Host.fields("paused", true));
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

    /** A newer message about the view (`webview.api`); false without a host and relay that take it. */
    private boolean sendFrame(String type, JSONObject header) {
        return sendFrame(type, header, null);
    }

    private boolean sendFrame(String type, JSONObject header, byte[] body) {
        int id = mId;
        return id >= 0 && Host.frame(mContext, id, type, header, body);
    }

    /**
     * What the device's view takes beyond `webview.settings`: pinch zoom,
     * text zoom, the background, Safari's Web Inspector, muting, playback
     * without a gesture, and whether the application chooses files itself.
     */
    private void sendOptions() {
        JSONObject options = Host.fields("zoom", mSettings.pinchZoom(), "textZoom", mSettings.getTextZoom(),
                "inspectable", sDebugging, "muted", mMuted,
                "autoplay", !mSettings.getMediaPlaybackRequiresUserGesture(),
                "files", Prompts.overrides(mChrome, WebChromeClient.class, "onShowFileChooser", WebView.class,
                        ValueCallback.class, WebChromeClient.FileChooserParams.class));
        try {
            if (mBackgroundSet) options.put("background", mBackground);
        } catch (JSONException e) {
            return;
        }
        String text = options.toString();
        if (text.equals(mOptionsSent)) return;
        if (sendFrame("webview.options", options)) mOptionsSent = text;
    }

    /** WebView.setWebContentsDebuggingEnabled: every WebView of the process can be inspected, or none. */
    static void setDebugging(boolean enable) {
        List<Provider> live;
        synchronized (sLive) {
            sDebugging = enable;
            live = new ArrayList<>(sLive);
        }
        for (Provider provider : live) provider.mMain.post(provider::sendOptions);
    }

    /** The muting of AndroidX WebViewCompat.setAudioMuted. */
    void setMuted(boolean muted) {
        mMuted = muted;
        sendOptions();
    }

    /** A call about this WebView with the relay's answer; null without one. */
    private Bundle ask(String method, Bundle extras) {
        if (mId < 0) return null;
        extras.putInt("id", mId);
        return Host.call(mContext, method, extras);
    }

    private void sendSettings() {
        Bundle extras = new Bundle();
        extras.putBoolean("js", mSettings.javaScript());
        extras.putBoolean("windows", mSettings.supportMultipleWindows());
        extras.putBoolean("popups", mSettings.getJavaScriptCanOpenWindowsAutomatically());
        extras.putBoolean("console", readsConsole(mChrome));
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
        synchronized (sLive) {
            sLive.remove(this);
        }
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
        if (!Local.isWeb(url) || !intercepts(client) || mInterception.proxied()) {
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

    /** Whether the client reads the pages' console: the device reports it only then. */
    private static boolean readsConsole(WebChromeClient chrome) {
        if (chrome == null) return false;
        try {
            Class<?> type = chrome.getClass();
            return type.getMethod("onConsoleMessage", ConsoleMessage.class).getDeclaringClass() != WebChromeClient.class
                    || type.getMethod("onConsoleMessage", String.class, int.class, String.class)
                            .getDeclaringClass() != WebChromeClient.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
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

    /** By the last reported back-forward list, which starts at clearHistory's floor. */
    @Override
    public boolean canGoBackOrForward(int steps) {
        if (steps == 0) return true;
        if (mHistoryIndex < 0) return (steps == -1 && mCanGoBack) || (steps == 1 && mCanGoForward);
        int target = mHistoryIndex + steps;
        return target >= 0 && target < mHistoryUrls.size();
    }

    @Override
    public void goBackOrForward(int steps) {
        if (steps == -1) goBack();
        else if (steps == 1) goForward();
        else if (steps != 0 && canGoBackOrForward(steps)) sendFrame("webview.go", Host.fields("steps", steps));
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

    /** The page's CSS pixels, as reported; the view's size before the first report. */
    @Override
    public int getContentHeight() {
        if (mScroll != null && mScroll[6] > 0) return (int) (mScroll[3] / mScroll[6]);
        float density = mContext.getResources().getDisplayMetrics().density;
        return (int) (mWebView.getHeight() / density);
    }

    @Override
    public int getContentWidth() {
        if (mScroll != null && mScroll[6] > 0) return (int) (mScroll[2] / mScroll[6]);
        float density = mContext.getResources().getDisplayMetrics().density;
        return (int) (mWebView.getWidth() / density);
    }

    /** The view's pixels per point of the device's web view. */
    private double pixelsPerPoint() {
        if (mScroll == null || mScroll[4] <= 0) return 1;
        return mWebView.getWidth() / mScroll[4];
    }

    /** Scrolls the page on the device to the view's pixels `x`, `y`. */
    private void scrollDevice(int x, int y) {
        double scale = pixelsPerPoint();
        Bundle extras = new Bundle();
        extras.putDouble("x", x / scale);
        extras.putDouble("y", y / scale);
        call("scrollto", extras);
    }

    /** A report of the page's scrolling: the view scrolls with it, which its listeners see. */
    private void scrolled(Bundle data) {
        mScroll = new double[] {data.getDouble("x"), data.getDouble("y"), data.getDouble("cw"), data.getDouble("ch"),
                data.getDouble("w"), data.getDouble("h"), data.getDouble("zoom")};
        double scale = pixelsPerPoint();
        int x = (int) Math.round(mScroll[0] * scale);
        int y = (int) Math.round(mScroll[1] * scale);
        int oldX = mWebView.getScrollX();
        int oldY = mWebView.getScrollY();
        if (x == oldX && y == oldY) return;
        mApplyingScroll = true;
        try {
            mPrivate.setScrollXRaw(x);
            mPrivate.setScrollYRaw(y);
            mPrivate.onScrollChanged(x, y, oldX, oldY);
        } finally {
            mApplyingScroll = false;
        }
        // The view's display list holds the scroll it was drawn with, and the
        // SurfaceView's translation applies at once: without a redraw in the
        // same frame the region, and the device's page with it, moves by the scroll.
        mWebView.invalidate();
    }

    /** The view's pixels per CSS pixel: the page's zoom on the device's points; the density before a report. */
    @Override
    public float getScale() {
        if (mZoom > 0 && mScroll != null) return (float) (mZoom * pixelsPerPoint());
        return mContext.getResources().getDisplayMetrics().density;
    }

    @Override
    public void setWebViewClient(WebViewClient client) {
        mClient = client;
        mInterception.update(client);
    }

    @Override
    public WebViewClient getWebViewClient() {
        return mClient != null ? mClient : DEFAULT_CLIENT;
    }

    @Override
    public void setWebChromeClient(WebChromeClient client) {
        boolean console = readsConsole(mChrome);
        mChrome = client;
        if (readsConsole(client) != console) sendSettings();
        sendOptions();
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
        return new History(mHistoryUrls, mHistoryTitles, mHistoryIndex);
    }

    @Override
    public WebView.HitTestResult getHitTestResult() {
        return mHitTest != null ? mHitTest : new WebView.HitTestResult();
    }

    @Override
    public void insertVisualStateCallback(long requestId, WebView.VisualStateCallback callback) {
        if (callback != null) mMain.post(() -> callback.onComplete(requestId));
    }

    @Override
    public void requestFocusNodeHref(Message hrefMsg) {
        if (hrefMsg == null) return;
        Bundle data = hrefMsg.getData();
        data.putString("url", mHitHref);
        data.putString("title", mHitTitle);
        data.putString("src", mHitSrc);
        hrefMsg.setData(data);
        hrefMsg.sendToTarget();
    }

    @Override
    public void requestImageRef(Message msg) {
        if (msg == null) return;
        Bundle data = msg.getData();
        data.putString("url", mHitSrc);
        msg.setData(data);
        msg.sendToTarget();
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
        return mPorts.channel();
    }

    @Override
    public void postMessageToMainFrame(WebMessage message, Uri targetOrigin) {
        if (message != null) mPorts.postToFrame(message, targetOrigin);
    }

    @Override
    public SslCertificate getCertificate() {
        return mCertificate;
    }

    @Override
    public void clearSslPreferences() {
        call("sslclear", new Bundle());
    }

    @Override
    public void setFindListener(WebView.FindListener listener) {
        mFindListener = listener;
    }

    @Override
    public void findAllAsync(String find) {
        Bundle extras = new Bundle();
        extras.putString("text", find == null ? "" : find);
        call("find", extras);
    }

    /** Android's synchronous find counts nothing; the listener hears the result. */
    @Override
    public int findAll(String find) {
        findAllAsync(find);
        return 0;
    }

    @Override
    public void findNext(boolean forward) {
        Bundle extras = new Bundle();
        extras.putBoolean("forward", forward);
        call("findnext", extras);
    }

    @Override
    public void clearMatches() {
        call("findclear", new Bundle());
    }

    @Override
    public PrintDocumentAdapter createPrintDocumentAdapter(String documentName) {
        return new Printing(documentName, (width, height, written) -> mMain.post(() -> {
            if (mId < 0) {
                written.accept(null, "no WebView");
                return;
            }
            int request = mNextRequest++;
            mPrints.put(request, written);
            Bundle extras = new Bundle();
            extras.putInt("req", request);
            extras.putDouble("width", width);
            extras.putDouble("height", height);
            call("print", extras);
        }));
    }

    @Override
    public boolean pageUp(boolean top) {
        if (mScroll == null) return false;
        scrollDevice(mWebView.getScrollX(), top ? 0 : Math.max(0, mWebView.getScrollY() - mWebView.getHeight()));
        return true;
    }

    @Override
    public boolean pageDown(boolean bottom) {
        if (mScroll == null) return false;
        int end = (int) Math.round(mScroll[3] * pixelsPerPoint()) - mWebView.getHeight();
        scrollDevice(mWebView.getScrollX(), bottom ? end : Math.min(end, mWebView.getScrollY() + mWebView.getHeight()));
        return true;
    }

    /** The WebView an application's onCreateWindow handed over shows the page's window. */
    private boolean onWindowCreated(Message message) {
        int window = message.arg1;
        WebView child = message.obj instanceof WebView.WebViewTransport
                ? ((WebView.WebViewTransport) message.obj).getWebView() : null;
        Object provider = child == null ? null : child.getWebViewProvider();
        if (provider instanceof Provider && provider != this && ((Provider) provider).mId >= 0) {
            Bundle extras = new Bundle();
            extras.putInt("window", window);
            ((Provider) provider).call("adopt", extras);
        } else {
            declineWindow(window);
        }
        return true;
    }

    private void declineWindow(int window) {
        Bundle extras = new Bundle();
        extras.putInt("window", window);
        call("decline", extras);
    }

    // What the device's web view does on its own, or iDroid does not offer yet.
    @Override public void setHorizontalScrollbarOverlay(boolean overlay) {}
    @Override public void setVerticalScrollbarOverlay(boolean overlay) {}
    @Override public boolean overlayHorizontalScrollbar() { return false; }
    @Override public boolean overlayVerticalScrollbar() { return false; }
    @Override public int getVisibleTitleHeight() { return 0; }
    @Override public void setCertificate(SslCertificate certificate) {}
    @Override public void savePassword(String host, String username, String password) {}
    @Override public void setHttpAuthUsernamePassword(String host, String realm, String username, String password) {
        Database.get(mContext).setHttpAuthUsernamePassword(host, realm, username, password);
    }
    @Override public String[] getHttpAuthUsernamePassword(String host, String realm) {
        return Database.get(mContext).getHttpAuthUsernamePassword(host, realm);
    }
    @Override public void setNetworkAvailable(boolean networkUp) {}
    private static final String SAVED_URL = "app.iemu.idroid.webview.url";
    private static final String SAVED_PAGE = "app.iemu.idroid.webview.page";
    private static final String SAVED_BASE = "app.iemu.idroid.webview.base";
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
    @Override public void clearView() {}
    @Override public void invokeZoomPicker() {}
    @Override public void freeMemory() {}
    @Override public void clearFormData() {}
    @Override public boolean showFindDialog(String text, boolean showIme) { return false; }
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
    @Override public void setMapTrackballToArrowKeys(boolean setMap) {}
    @Override public View getZoomControls() { return null; }
    @Override public void dumpViewHierarchyWithProperties(BufferedWriter out, int level) {}
    @Override public View findHierarchyView(String className, int hashCode) { return null; }
    @Override public void setRendererPriorityPolicy(int rendererRequestedPriority, boolean waivedWhenNotVisible) {}
    @Override public int getRendererRequestedPriority() { return WebView.RENDERER_PRIORITY_IMPORTANT; }
    @Override public boolean getRendererPriorityWaivedWhenNotVisible() { return false; }
    @Override public void notifyFindDialogDismissed() {}

    // ---- What the device's web view does for the newer messages (`webview.api`) ----

    /** As in Chromium, for the page's zoom on top of the scale (in percent of the density) its viewport gives. */
    @Override
    public void setInitialScale(int scaleInPercent) {
        mInitialScale = Math.max(0, scaleInPercent);
        mInitialScaleSent = false;
        sendInitialScale();
    }

    /** The initial scale in the device's zoom, once the view's pixels per point are known. */
    private void sendInitialScale() {
        if (mInitialScaleSent || mScroll == null) return;
        double density = mContext.getResources().getDisplayMetrics().density;
        double zoom = mInitialScale == 0 ? 0 : mInitialScale / 100.0 * density / pixelsPerPoint();
        mInitialScaleSent = sendFrame("webview.zoom", Host.fields("initial", zoom));
    }

    @Override public Bitmap getFavicon() { return mFavicon; }
    @Override public String getTouchIconUrl() { return mTouchIcon; }

    /** Android pauses the JavaScript timers of every WebView; the device suspends their media. */
    @Override
    public void pauseTimers() {
        sTimersPaused = true;
        sendFrame("webview.timers", Host.fields("paused", true));
    }

    @Override
    public void resumeTimers() {
        sTimersPaused = false;
        sendFrame("webview.timers", Host.fields("paused", false));
    }

    /** The device suspends the page's media and mutes its capture until onResume. */
    @Override
    public void onPause() {
        mPaused = true;
        sendFrame("webview.pause", Host.fields("paused", true));
    }

    @Override
    public void onResume() {
        mPaused = false;
        sendFrame("webview.pause", Host.fields("paused", false));
    }

    @Override public boolean isPaused() { return mPaused; }

    /** The HTTP cache of the application's pages, as in Chromium: in memory, and on disk with `includeDiskFiles`. */
    @Override
    public void clearCache(boolean includeDiskFiles) {
        sendFrame("webview.cache.clear", Host.fields("disk", includeDiskFiles));
    }

    /** The device keeps its list: the back list starts at the current page from now on. */
    @Override
    public void clearHistory() {
        sendFrame("webview.history.clear", Host.fields());
    }

    /** Pixels a second of the view, as the device scrolls the page by its points. */
    @Override
    public void flingScroll(int vx, int vy) {
        if (mScroll == null) return;
        double scale = pixelsPerPoint();
        sendFrame("webview.fling", Host.fields("vx", vx / scale, "vy", vy / scale));
    }

    private static final double ZOOM_SLACK = 1e-3;

    @Override
    public boolean canZoomIn() {
        return mZoom <= 0 || mZoom < mZoomMax - ZOOM_SLACK;
    }

    @Override
    public boolean canZoomOut() {
        return mZoom <= 0 || mZoom > mZoomMin + ZOOM_SLACK;
    }

    /** The page's zoom by `zoomFactor` (0.01 to 100, as WebView checks), within the page's limits. */
    @Override
    public boolean zoomBy(float zoomFactor) {
        return sendFrame("webview.zoom", Host.fields("by", (double) zoomFactor));
    }

    @Override
    public boolean zoomIn() {
        return canZoomIn() && zoomBy(1.25f);
    }

    @Override
    public boolean zoomOut() {
        return canZoomOut() && zoomBy(0.8f);
    }

    /** A newer report about the view, as the host sent it (Host.FRAME). */
    private void frame(String type, JSONObject header, byte[] body) {
        switch (type) {
            case "webview.visited":
                if (mClient != null) {
                    mClient.doUpdateVisitedHistory(mWebView, Local.guest(header.optString("url")),
                            header.optBoolean("reload"));
                }
                break;
            case "webview.visible":
                if (mClient != null) mClient.onPageCommitVisible(mWebView, Local.guest(header.optString("url")));
                break;
            case "webview.icon": {
                Bitmap icon = body == null ? null : BitmapFactory.decodeByteArray(body, 0, body.length);
                if (icon == null) break;
                mFavicon = icon;
                if (mChrome != null) mChrome.onReceivedIcon(mWebView, icon);
                break;
            }
            case "webview.touchicon":
                mTouchIcon = Local.guest(header.optString("url"));
                if (mChrome != null) {
                    mChrome.onReceivedTouchIconUrl(mWebView, mTouchIcon, header.optBoolean("precomposed"));
                }
                break;
            case "webview.zoomed":
                zoomed(header);
                break;
            case "webview.dialog":
                dialog(header);
                break;
            case "webview.files":
                files(header);
                break;
            case "webview.permission":
                permission(header);
                break;
            case "webview.geolocation":
                geolocation(header);
                break;
            case "webview.fullscreen":
                fullscreen(header.optBoolean("shown"));
                break;
            case "webview.gone":
                gone(header.optInt("req"));
                break;
            default:
                break;
        }
    }

    /** The page's zoom changed, or its limits: the client hears the view's new scale (onScaleChanged). */
    private void zoomed(JSONObject header) {
        double previous = mZoom;
        mZoom = header.optDouble("zoom", 0);
        mZoomMin = header.optDouble("min", 0);
        mZoomMax = header.optDouble("max", 0);
        sendInitialScale();
        if (previous <= 0 || mZoom <= 0 || Math.abs(previous - mZoom) < ZOOM_SLACK || mClient == null) return;
        double scale = pixelsPerPoint();
        mClient.onScaleChanged(mWebView, (float) (previous * scale), (float) (mZoom * scale));
    }

    /**
     * A page's alert, confirm or prompt: the client answers it
     * (WebChromeClient.onJsAlert, onJsConfirm, onJsPrompt), or, when it
     * leaves it, the device shows its own dialog. The page waits either way.
     */
    private void dialog(JSONObject header) {
        int request = header.optInt("req");
        String url = Local.guest(header.optString("url"));
        String message = header.optString("message");
        JsPromptResult result = Prompts.dialog((confirmed, text) -> {
            JSONObject answer = Host.fields("req", request, "handled", true, "ok", confirmed);
            try {
                if (text != null) answer.put("text", text);
            } catch (JSONException e) {
                return;
            }
            sendFrame("webview.dialog.answer", answer);
        });
        WebChromeClient chrome = mChrome;
        boolean handled = false;
        if (chrome != null) {
            switch (header.optString("kind")) {
                case "alert":
                    handled = chrome.onJsAlert(mWebView, url, message, result);
                    break;
                case "confirm":
                    handled = chrome.onJsConfirm(mWebView, url, message, result);
                    break;
                case "prompt":
                    handled = chrome.onJsPrompt(mWebView, url, message, header.optString("default"), result);
                    break;
                default:
                    break;
            }
        }
        if (!handled) sendFrame("webview.dialog.answer", Host.fields("req", request, "handled", false));
    }

    /**
     * A page's file input (WebChromeClient.onShowFileChooser): the files the
     * client chooses go to the device (Uploads). The device asks only an
     * application whose client chooses files; a client that declines leaves
     * the input without a file, as in Android.
     */
    private void files(JSONObject header) {
        int request = header.optInt("req");
        List<String> accept = strings(header.optJSONArray("accept"));
        boolean[] answered = {false};
        ValueCallback<Uri[]> callback = uris -> {
            synchronized (answered) {
                if (answered[0]) throw new IllegalStateException("Duplicate showFileChooser result");
                answered[0] = true;
            }
            Uploads.send(mContext, this::sendFrame, request, uris);
        };
        WebChromeClient chrome = mChrome;
        boolean handled = chrome != null && chrome.onShowFileChooser(mWebView, callback, new Prompts.FileChooser(
                header.optBoolean("multiple"), header.optBoolean("directory"), accept.toArray(new String[0]),
                header.optBoolean("capture")));
        if (handled) return;
        synchronized (answered) {
            if (answered[0]) return;
            answered[0] = true;
        }
        sendFrame("webview.files.answer", Host.fields("req", request, "handled", false));
    }

    private static List<String> strings(JSONArray values) {
        List<String> strings = new ArrayList<>();
        for (int i = 0; values != null && i < values.length(); i++) strings.add(values.optString(i));
        return strings;
    }

    /** Whether the application holds Android's permission for each of `resources` (camera, microphone). */
    private boolean holds(String[] resources) {
        for (String resource : resources) {
            String permission = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource) ? Manifest.permission.CAMERA
                    : PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource) ? Manifest.permission.RECORD_AUDIO
                    : null;
            if (permission != null && mContext.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    /**
     * A page asks for the camera or the microphone: the client grants or
     * denies it (onPermissionRequest), and a grant counts only for what the
     * application itself may use; a client that leaves it lets the device
     * ask the person. The device refuses at once where the person turned
     * the device off for Android.
     */
    private void permission(JSONObject header) {
        int request = header.optInt("req");
        String[] asked = Prompts.resources(strings(header.optJSONArray("resources")));
        Uri origin = Uri.parse(Local.guest(header.optString("origin")) + "/");
        WebChromeClient chrome = mChrome;
        if (asked.length > 0 && Prompts.overrides(chrome, WebChromeClient.class, "onPermissionRequest",
                PermissionRequest.class)) {
            chrome.onPermissionRequest(new Prompts.Permission(origin, asked, granted -> sendFrame(
                    "webview.permission.answer", Host.fields("req", request, "decision",
                            Prompts.covers(granted, asked) && holds(asked) ? "grant" : "deny"))));
        } else {
            sendFrame("webview.permission.answer", Host.fields("req", request, "decision",
                    asked.length > 0 && holds(asked) ? "prompt" : "deny"));
        }
    }

    /**
     * A page asks for the position (onGeolocationPermissionsShowPrompt): a
     * decision the application kept answers it, else its client does, else
     * the device asks the person. Without Android's location permission or
     * with setGeolocationEnabled(false) the page is refused.
     */
    private void geolocation(JSONObject header) {
        int request = header.optInt("req");
        String origin = Local.guest(header.optString("origin")) + "/";
        GeolocationPermissions permissions = GeolocationPermissions.getInstance();
        Geolocation kept = permissions instanceof Geolocation ? (Geolocation) permissions : null;
        boolean located = mContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED || mContext.checkSelfPermission(
                Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        Boolean decision = kept == null ? null : kept.decision(origin);
        WebChromeClient chrome = mChrome;
        if (!mSettings.geolocation() || !located) {
            answerGeolocation(request, "deny");
        } else if (decision != null) {
            answerGeolocation(request, decision ? "grant" : "deny");
        } else if (Prompts.overrides(chrome, WebChromeClient.class, "onGeolocationPermissionsShowPrompt",
                String.class, GeolocationPermissions.Callback.class)) {
            boolean[] answered = {false};
            chrome.onGeolocationPermissionsShowPrompt(origin, (asked, allow, retain) -> {
                synchronized (answered) {
                    if (answered[0]) return;
                    answered[0] = true;
                }
                if (retain && kept != null) kept.keep(origin, allow);
                answerGeolocation(request, allow ? "grant" : "deny");
            });
        } else {
            answerGeolocation(request, "prompt");
        }
    }

    private void answerGeolocation(int request, String decision) {
        sendFrame("webview.geolocation.answer", Host.fields("req", request, "decision", decision));
    }

    /**
     * An element of the page went fullscreen, which the device shows over
     * everything: the client gets a placeholder view (onShowCustomView), and
     * its callback ends the fullscreen. When it ends, the client hears it
     * (onHideCustomView).
     */
    private void fullscreen(boolean shown) {
        WebChromeClient chrome = mChrome;
        if (shown && mCustomView == null && chrome != null) {
            View placeholder = new View(mContext);
            placeholder.setBackgroundColor(Color.BLACK);
            mCustomView = placeholder;
            chrome.onShowCustomView(placeholder, () -> {
                if (mCustomView == placeholder) sendFrame("webview.fullscreen.exit", Host.fields());
            });
        } else if (!shown && mCustomView != null) {
            mCustomView = null;
            if (chrome != null) chrome.onHideCustomView();
        }
    }

    /**
     * The device ended the page's process. A client of onRenderProcessGone
     * hears it as Android reports a process the system killed, and the
     * application ends when it does not take it, as with Chromium; without
     * such a client the device loads the page again.
     */
    private void gone(int request) {
        WebViewClient client = mClient;
        if (!Prompts.overrides(client, WebViewClient.class, "onRenderProcessGone", WebView.class,
                RenderProcessGoneDetail.class)) {
            sendFrame("webview.gone.answer", Host.fields("req", request, "reload", true));
            return;
        }
        boolean handled = client.onRenderProcessGone(mWebView, new Prompts.Gone());
        sendFrame("webview.gone.answer", Host.fields("req", request, "reload", false));
        if (!handled) {
            Log.e(Host.TAG, "the page's process ended and the WebView's client did not take it: the application ends");
            Process.killProcess(Process.myPid());
        }
    }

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
                List<String> urls = new ArrayList<>();
                ArrayList<String> pages = data.getStringArrayList("historyUrls");
                if (pages != null) for (String page : pages) urls.add(Local.guest(page));
                ArrayList<String> titles = data.getStringArrayList("historyTitles");
                mHistoryUrls = urls;
                mHistoryTitles = titles != null ? titles : new ArrayList<>();
                mHistoryIndex = data.getInt("index", -1);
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
                mOptionsSent = null;
                sendOptions();
                if (mPaused) sendFrame("webview.pause", Host.fields("paused", true));
                if (sTimersPaused) sendFrame("webview.timers", Host.fields("paused", true));
                mInitialScaleSent = false;
                sendInitialScale();
                mInjection.resend();
                mBackBands.resend();
                mInterception.resend();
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
                String reported = data.getString("url");
                if (!Local.isServed(reported)) {
                    // The device's proxy asks about a page's http: or https: request.
                    Loader.serveProxied(mLoaderOwner, data.getInt("req"), reported, data.getString("method", "GET"),
                            headers, data.getBoolean("main"));
                    break;
                }
                Loader.serve(mLoaderOwner, data.getInt("req"), Local.guest(reported),
                        data.getString("method", "GET"), headers, data.getBoolean("main"));
                break;
            }
            case Host.CANCEL:
                Loader.cancel(data.getInt("req"));
                break;
            case Host.MESSAGE:
                mInjection.deliver(data);
                break;
            case Host.PORT_MESSAGE:
                mPorts.deliver(data);
                break;
            case Host.CONSOLE:
                console(data);
                break;
            case Host.HTTP_ERROR:
                if (mClient != null) {
                    Map<String, String> headers = new HashMap<>();
                    Bundle given = data.getBundle("headers");
                    if (given != null) for (String name : given.keySet()) headers.put(name, given.getString(name));
                    try {
                        mClient.onReceivedHttpError(mWebView,
                                new Request(Local.guest(data.getString("url")), data.getBoolean("main"), "GET", null),
                                new WebResourceResponse(data.getString("mime", ""), null, data.getInt("status"),
                                        data.getString("reason", "Error"), headers, null));
                    } catch (IllegalArgumentException e) {
                        Log.w(Host.TAG, "onReceivedHttpError: " + e);
                    }
                }
                break;
            case Host.SCROLL:
                scrolled(data);
                break;
            case Host.AUTH: {
                Questions.Auth handler = new Questions.Auth(this::call, data.getInt("req"));
                if (mClient != null) {
                    mClient.onReceivedHttpAuthRequest(mWebView, handler, data.getString("host"),
                            data.getString("realm"));
                } else {
                    handler.cancel();
                }
                break;
            }
            case Host.SSL: {
                Questions.Ssl handler = new Questions.Ssl(this::call, data.getInt("req"));
                SslCertificate certificate = Questions.certificate(data.getByteArray("certificate"));
                if (mClient != null && certificate != null) {
                    mClient.onReceivedSslError(mWebView, handler,
                            new SslError(data.getInt("error"), certificate, data.getString("url")));
                } else {
                    handler.cancel();
                }
                break;
            }
            case Host.CERTIFICATE:
                mCertificate = Questions.certificate(data.getByteArray("certificate"));
                break;
            case Host.FOUND:
                if (mFindListener != null) {
                    mFindListener.onFindResultReceived(data.getInt("active"), data.getInt("count"), true);
                }
                break;
            case Host.PRINTED: {
                int request = data.getInt("req");
                BiConsumer<byte[], String> written = mPrints.get(request);
                mPrints.remove(request);
                byte[] pdf = data.getByteArray("pdf");
                if (written != null) written.accept(pdf, pdf == null ? "the page could not be laid out" : null);
                break;
            }
            case Host.WINDOW: {
                int window = data.getInt("window");
                boolean shown = false;
                if (mChrome != null) {
                    WebView.WebViewTransport transport = mWebView.new WebViewTransport();
                    Message created = Message.obtain(mWindows, 0, window, 0, transport);
                    shown = mChrome.onCreateWindow(mWebView, data.getBoolean("dialog"), data.getBoolean("gesture"),
                            created);
                }
                if (!shown) declineWindow(window);
                break;
            }
            case Host.CLOSE:
                if (mChrome != null) mChrome.onCloseWindow(mWebView);
                break;
            case Host.FRAME:
                try {
                    frame(data.getString("t", ""), new JSONObject(data.getString("header", "{}")),
                            data.getByteArray("body"));
                } catch (JSONException e) {
                    Log.w(Host.TAG, "a report of the host: " + e);
                }
                break;
            case Host.LONG_PRESS: {
                WebView.HitTestResult hit = new WebView.HitTestResult();
                hit.setType(data.getInt("type"));
                String extra = data.getString("extra", "");
                hit.setExtra(extra.isEmpty() ? null : Local.guest(extra));
                mHitTest = hit;
                mHitHref = Local.guest(data.getString("href", ""));
                mHitSrc = Local.guest(data.getString("src", ""));
                mHitTitle = data.getString("title", "");
                boolean handled = mWebView.performLongClick();
                Bundle extras = new Bundle();
                extras.putInt("req", data.getInt("req"));
                extras.putBoolean("handled", handled);
                call("longpressanswer", extras);
                break;
            }
            case Host.RESOURCE:
                if (mClient != null) mClient.onLoadResource(mWebView, data.getString("url"));
                break;
            default:
                return false;
        }
        return true;
    }

    /** A console message of the page, for a client that reads them; Android logs what it leaves. */
    private void console(Bundle data) {
        ConsoleMessage.MessageLevel level;
        int priority;
        switch (data.getString("level", "log")) {
            case "debug":
                level = ConsoleMessage.MessageLevel.DEBUG;
                priority = Log.DEBUG;
                break;
            case "warn":
                level = ConsoleMessage.MessageLevel.WARNING;
                priority = Log.WARN;
                break;
            case "error":
                level = ConsoleMessage.MessageLevel.ERROR;
                priority = Log.ERROR;
                break;
            default:
                level = ConsoleMessage.MessageLevel.LOG;
                priority = Log.INFO;
                break;
        }
        String message = data.getString("message", "");
        String source = Local.guest(data.getString("source", ""));
        int line = data.getInt("line");
        if (mChrome != null && mChrome.onConsoleMessage(new ConsoleMessage(message, source, line, level))) return;
        Log.println(priority, "chromium", "[INFO:CONSOLE(" + line + ")] \"" + message + "\", source: " + source
                + " (" + line + ")");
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
    @Override public void onAttachedToWindow() { mBackBands.attached(); }
    @Override public void onDetachedFromWindow() { mBackBands.detached(); }
    @Override public void onVisibilityChanged(View changedView, int visibility) {}
    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        if (hasWindowFocus) mBackBands.update();
    }
    @Override public void onFocusChanged(boolean focused, int direction, Rect previouslyFocusedRect) {}
    @Override public boolean setFrame(int left, int top, int right, int bottom) {
        return mPrivate.super_setFrame(left, top, right, bottom);
    }
    @Override public void onSizeChanged(int w, int h, int ow, int oh) {}
    /**
     * The view scrolled: the SurfaceView moves with it so that the region
     * stays put, and a scroll the application made reaches the page.
     */
    @Override public void onScrollChanged(int l, int t, int oldl, int oldt) {
        if (mSurface != null) {
            mSurface.setTranslationX(l);
            mSurface.setTranslationY(t);
        }
        if (!mApplyingScroll && mScroll != null) scrollDevice(l, t);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event) { return mPrivate.super_dispatchKeyEvent(event); }
    /**
     * The page takes its touches on the device. Android gets a copy of one
     * that starts in a back gesture band (BackBands), for SystemUI; the WebView
     * takes it, as Chromium's takes every touch, and keeps its parents from
     * intercepting it, so the application does nothing with it.
     */
    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (mId < 0) return false;
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            ViewParent parent = mWebView.getParent();
            if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
        }
        return true;
    }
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
    /** The device's view shows an opaque colour under the page; a translucent one is laid over white. */
    @Override public void setBackgroundColor(int color) {
        mBackground = color;
        mBackgroundSet = true;
        sendOptions();
    }
    @Override public void setLayerType(int layerType, Paint paint) {}
    @Override public void preDispatchDraw(Canvas canvas) {}
    @Override public void onStartTemporaryDetach() {}
    @Override public void onFinishTemporaryDetach() {}
    @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {}
    @Override public Handler getHandler(Handler originalHandler) { return originalHandler; }
    @Override public View findFocus(View originalFocusedView) { return originalFocusedView; }

    // ---- ScrollDelegate: the page scrolls on the device ----

    @Override public int computeHorizontalScrollRange() {
        return mScroll == null ? mWebView.getWidth()
                : Math.max(mWebView.getWidth(), (int) Math.round(mScroll[2] * pixelsPerPoint()));
    }
    @Override public int computeHorizontalScrollOffset() { return mWebView.getScrollX(); }
    @Override public int computeVerticalScrollRange() {
        return mScroll == null ? mWebView.getHeight()
                : Math.max(mWebView.getHeight(), (int) Math.round(mScroll[3] * pixelsPerPoint()));
    }
    @Override public int computeVerticalScrollOffset() { return mWebView.getScrollY(); }
    @Override public int computeVerticalScrollExtent() { return mWebView.getHeight(); }
    @Override public void computeScroll() {}
}

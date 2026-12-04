// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.ServiceWorkerController;
import android.webkit.TokenBindingService;
import android.webkit.TracingController;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebIconDatabase;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewDatabase;
import android.webkit.WebViewDelegate;
import android.webkit.WebViewFactoryProvider;
import android.webkit.WebViewProvider;

import java.util.List;

/** iDroid's WebView provider: each WebView is a web view of the device (Provider). */
public final class Factory implements WebViewFactoryProvider {
    /** The agent the device's web view gives when an application sets none. */
    static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (iPhone; CPU iPhone OS 27_0 like Mac OS X) "
            + "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/27.0 Mobile/15E148 Safari/604.1";

    private final WebViewDelegate mDelegate;
    private final CookieManager mCookies;
    private final GeolocationPermissions mGeolocation;
    private final WebStorage mStorage;
    private final TracingController mTracing = new BaseTracingController();
    private final ServiceWorkerController mWorkers = new Workers();

    private final Statics mStatics = new Statics() {
        @Override
        public String findAddress(String address) {
            return null;
        }

        @Override
        public String getDefaultUserAgent(Context context) {
            return DEFAULT_USER_AGENT;
        }

        @Override
        public void freeMemoryForTests() {}

        @Override
        public void setWebContentsDebuggingEnabled(boolean enable) {
            Provider.setDebugging(enable);
        }

        @Override
        public void clearClientCertPreferences(Runnable onCleared) {
            if (onCleared != null) onCleared.run();
        }

        @Override
        public void enableSlowWholeDocumentDraw() {}

        @Override
        public Uri[] parseFileChooserResult(int resultCode, Intent intent) {
            if (intent == null || resultCode != android.app.Activity.RESULT_OK) return null;
            ClipData clip = intent.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                Uri[] uris = new Uri[clip.getItemCount()];
                for (int i = 0; i < uris.length; i++) uris[i] = clip.getItemAt(i).getUri();
                return uris;
            }
            Uri data = intent.getData();
            return data == null ? null : new Uri[] {data};
        }

        @Override
        public void initSafeBrowsing(Context context, ValueCallback<Boolean> callback) {
            if (callback != null) callback.onReceiveValue(false);
        }

        @Override
        public void setSafeBrowsingWhitelist(List<String> hosts, ValueCallback<Boolean> callback) {
            if (callback != null) callback.onReceiveValue(true);
        }

        @Override
        public Uri getSafeBrowsingPrivacyPolicyUrl() {
            return Uri.EMPTY;
        }
    };

    public Factory(WebViewDelegate delegate) {
        mDelegate = delegate;
        mCookies = new Cookies(delegate);
        mGeolocation = new Geolocation(delegate);
        mStorage = new Storage(delegate);
    }

    @Override
    public Statics getStatics() {
        return mStatics;
    }

    @Override
    public WebViewProvider createWebView(WebView webView, WebView.PrivateAccess privateAccess) {
        return new Provider(webView, privateAccess);
    }

    @Override
    public GeolocationPermissions getGeolocationPermissions() {
        return mGeolocation;
    }

    @Override
    public CookieManager getCookieManager() {
        return mCookies;
    }

    @Override
    public TokenBindingService getTokenBindingService() {
        return null;
    }

    @Override
    public TracingController getTracingController() {
        return mTracing;
    }

    @Override
    public ServiceWorkerController getServiceWorkerController() {
        return mWorkers;
    }

    @Override
    public WebIconDatabase getWebIconDatabase() {
        return null;
    }

    @Override
    public WebStorage getWebStorage() {
        return mStorage;
    }

    @Override
    public WebViewDatabase getWebViewDatabase(Context context) {
        return Database.get(context);
    }

    @Override
    public ClassLoader getWebViewClassLoader() {
        return Factory.class.getClassLoader();
    }
}

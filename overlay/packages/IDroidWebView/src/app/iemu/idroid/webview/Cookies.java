// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.webkit.WebViewDelegate;

/**
 * The application's cookies: those of its web views on the device, which
 * app.iemu.idroid.host keeps a copy of for the application to read at once.
 */
final class Cookies extends BaseCookieManager {
    private final WebViewDelegate mDelegate;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile boolean mAccept = true;
    private volatile boolean mThirdParty;

    Cookies(WebViewDelegate delegate) {
        mDelegate = delegate;
    }

    private Bundle call(String method, Bundle extras) {
        Application application = mDelegate.getApplication();
        return application == null ? null : Host.call(application, method, extras);
    }

    private void done(ValueCallback<Boolean> callback, boolean value) {
        if (callback != null) mMain.post(() -> callback.onReceiveValue(value));
    }

    @Override
    public String getCookie(String url) {
        Bundle extras = new Bundle();
        extras.putString("url", url);
        Bundle answer = call("getcookie", extras);
        return answer == null ? null : answer.getString("cookie");
    }

    @Override
    public String getCookie(String url, boolean privateBrowsing) {
        return getCookie(url);
    }

    @Override
    public void setCookie(String url, String value) {
        setCookie(url, value, null);
    }

    @Override
    public void setCookie(String url, String value, ValueCallback<Boolean> callback) {
        if (url == null || value == null) {
            done(callback, false);
            return;
        }
        Bundle extras = new Bundle();
        extras.putString("url", url);
        extras.putString("value", value);
        done(callback, call("setcookie", extras) != null);
    }

    private void remove(boolean sessionOnly, ValueCallback<Boolean> callback) {
        Bundle extras = new Bundle();
        extras.putBoolean("session", sessionOnly);
        done(callback, call("removecookies", extras) != null);
    }

    @Override
    public void removeSessionCookie() {
        remove(true, null);
    }

    @Override
    public void removeSessionCookies(ValueCallback<Boolean> callback) {
        remove(true, callback);
    }

    @Override
    public void removeAllCookie() {
        remove(false, null);
    }

    @Override
    public void removeAllCookies(ValueCallback<Boolean> callback) {
        remove(false, callback);
    }

    /** Each cookie a request for `url` carries, with its attributes (AndroidX getCookieInfo). */
    java.util.List<String> info(String url) {
        Bundle extras = new Bundle();
        extras.putString("url", url == null ? "" : url);
        Bundle answer = call("getcookieinfo", extras);
        java.util.List<String> info = answer == null ? null : answer.getStringArrayList("info");
        return info == null ? new java.util.ArrayList<>() : info;
    }

    @Override
    public boolean hasCookies() {
        Bundle answer = call("hascookies", new Bundle());
        return answer != null && answer.getBoolean("has");
    }

    @Override
    public boolean hasCookies(boolean privateBrowsing) {
        return hasCookies();
    }

    @Override public void setAcceptCookie(boolean accept) { mAccept = accept; }
    @Override public boolean acceptCookie() { return mAccept; }
    @Override public void setAcceptThirdPartyCookies(WebView webview, boolean accept) { mThirdParty = accept; }
    @Override public boolean acceptThirdPartyCookies(WebView webview) { return mThirdParty; }
    @Override protected boolean allowFileSchemeCookiesImpl() { return false; }
}

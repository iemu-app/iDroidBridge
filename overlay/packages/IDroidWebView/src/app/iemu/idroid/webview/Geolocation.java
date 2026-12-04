// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.webkit.GeolocationPermissions;
import android.webkit.ValueCallback;
import android.webkit.WebViewDelegate;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The origins the application let have the position, or refused, for good
 * (GeolocationPermissions, and the `retain` of a prompt's answer), kept in
 * its own data; a page of such an origin is answered without asking.
 */
final class Geolocation extends GeolocationPermissions {
    private static final String FILE = "app.iemu.idroid.webview.geolocation";
    private final WebViewDelegate mDelegate;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private SharedPreferences mStore;

    Geolocation(WebViewDelegate delegate) {
        mDelegate = delegate;
    }

    private synchronized SharedPreferences store() {
        if (mStore == null && mDelegate.getApplication() != null) {
            mStore = mDelegate.getApplication().getSharedPreferences(FILE, Context.MODE_PRIVATE);
        }
        return mStore;
    }

    /** The origin as Chromium keys it: scheme, host and port, lower case, without a path. */
    static String origin(String url) {
        if (url == null) return "";
        Uri uri = Uri.parse(url);
        if (uri.getScheme() == null || uri.getHost() == null) return url;
        String origin = uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getHost().toLowerCase(Locale.ROOT);
        return uri.getPort() == -1 ? origin : origin + ":" + uri.getPort();
    }

    /** The decision kept for `origin`; null for none. */
    Boolean decision(String origin) {
        SharedPreferences store = store();
        if (store == null) return null;
        String key = origin(origin);
        return store.contains(key) ? store.getBoolean(key, false) : null;
    }

    void keep(String origin, boolean allow) {
        SharedPreferences store = store();
        if (store != null) store.edit().putBoolean(origin(origin), allow).apply();
    }

    @Override
    public void getOrigins(ValueCallback<Set<String>> callback) {
        if (callback == null) return;
        Set<String> origins = new HashSet<>();
        SharedPreferences store = store();
        if (store != null) origins.addAll(store.getAll().keySet());
        mMain.post(() -> callback.onReceiveValue(origins));
    }

    @Override
    public void getAllowed(String origin, ValueCallback<Boolean> callback) {
        if (callback == null) return;
        Boolean decision = decision(origin);
        mMain.post(() -> callback.onReceiveValue(decision != null && decision));
    }

    @Override
    public void clear(String origin) {
        SharedPreferences store = store();
        if (store != null) store.edit().remove(origin(origin)).apply();
    }

    @Override
    public void allow(String origin) {
        keep(origin, true);
    }

    @Override
    public void clearAll() {
        SharedPreferences store = store();
        if (store != null) store.edit().clear().apply();
    }
}

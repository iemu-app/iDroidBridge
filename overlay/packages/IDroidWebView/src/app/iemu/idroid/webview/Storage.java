// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebStorage;
import android.webkit.WebViewDelegate;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * The storage of the application's pages (localStorage, IndexedDB, caches
 * and the like), which the device keeps in the application's data store
 * (`webview.storage`). The device lists and removes it by site, the
 * registrable domain WebKit records it under: an origin's deletion takes the
 * rest of its site's storage too, and the listed origins are https: ones of
 * those sites. It reports no sizes, so usage and quota read 0.
 */
final class Storage extends WebStorage {
    private final WebViewDelegate mDelegate;
    private final Handler mMain = new Handler(Looper.getMainLooper());

    Storage(WebViewDelegate delegate) {
        mDelegate = delegate;
    }

    private static final class Stored extends WebStorage.Origin {
        Stored(String origin) {
            super(origin, 0, 0);
        }
    }

    /** The host's answer to `op`, on a thread of its own; null without one. */
    private JSONObject ask(String op, String origin) {
        Application application = mDelegate.getApplication();
        if (application == null) return null;
        JSONObject header = origin == null ? Host.fields("op", op) : Host.fields("op", op, "origin", origin);
        return Host.appFrame(application, "webview.storage", header, true);
    }

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void getOrigins(ValueCallback<Map> callback) {
        if (callback == null) return;
        Loader.execute(() -> {
            Map origins = new HashMap<String, Origin>();
            JSONObject answer = ask("origins", null);
            JSONArray listed = answer == null ? null : answer.optJSONArray("origins");
            for (int i = 0; listed != null && i < listed.length(); i++) {
                String origin = listed.optString(i);
                origins.put(origin, new Stored(origin));
            }
            mMain.post(() -> callback.onReceiveValue(origins));
        });
    }

    @Override
    public void getUsageForOrigin(String origin, ValueCallback<Long> callback) {
        if (callback != null) mMain.post(() -> callback.onReceiveValue(0L));
    }

    @Override
    public void getQuotaForOrigin(String origin, ValueCallback<Long> callback) {
        if (callback != null) mMain.post(() -> callback.onReceiveValue(0L));
    }

    @Override
    public void setQuotaForOrigin(String origin, long quota) {}

    @Override
    public void deleteOrigin(String origin) {
        if (origin != null) Loader.execute(() -> ask("delete", origin));
    }

    @Override
    public void deleteAllData() {
        Loader.execute(() -> ask("deleteAll", null));
    }
}

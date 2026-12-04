// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

/**
 * The application's WebView database: the HTTP authentication credentials it
 * saves (setHttpAuthUsernamePassword), kept in its own data as Chromium keeps
 * them. The device's web views save no form data and no site passwords.
 */
final class Database extends BaseWebViewDatabase {
    private static final String FILE = "app.iemu.idroid.webview.httpauth";
    private static Database sInstance;
    private final SharedPreferences mStore;

    private Database(Context context) {
        mStore = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static synchronized Database get(Context context) {
        if (sInstance == null) sInstance = new Database(context.getApplicationContext());
        return sInstance;
    }

    private static String key(String host, String realm) {
        return new JSONArray().put(host == null ? "" : host).put(realm == null ? "" : realm).toString();
    }

    @Override
    public boolean hasHttpAuthUsernamePassword() {
        return !mStore.getAll().isEmpty();
    }

    @Override
    public void clearHttpAuthUsernamePassword() {
        mStore.edit().clear().apply();
    }

    @Override
    public void setHttpAuthUsernamePassword(String host, String realm, String username, String password) {
        if (host == null || realm == null) return;
        mStore.edit().putString(key(host, realm), new JSONArray().put(username).put(password).toString()).apply();
    }

    @Override
    public String[] getHttpAuthUsernamePassword(String host, String realm) {
        if (host == null || realm == null) return null;
        String kept = mStore.getString(key(host, realm), null);
        if (kept == null) return null;
        try {
            JSONArray pair = new JSONArray(kept);
            return new String[] {pair.isNull(0) ? null : pair.getString(0), pair.isNull(1) ? null : pair.getString(1)};
        } catch (JSONException e) {
            return null;
        }
    }
}

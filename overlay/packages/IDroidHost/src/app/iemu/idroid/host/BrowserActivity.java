// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The image's browser: an http(s) link an application opens goes to the
 * host, which opens it in iOS's default browser, or signs in with it when it is an OAuth
 * request whose redirect an Android application takes. Applications that
 * use Custom Tabs fall back to this without a Custom Tabs provider.
 */
public final class BrowserActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = getIntent().getData();
        String scheme = uri == null ? null : uri.getScheme();
        if (scheme != null && (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            try {
                JSONObject header = Frame.header("open").put("url", uri.toString());
                String callback = callbackScheme(this, uri);
                if (callback != null) header.put("callback", callback);
                if (!HostLink.get(this).send(header, null)) {
                    Toast.makeText(this, R.string.open_unavailable, Toast.LENGTH_SHORT).show();
                }
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "open: " + e);
            }
        }
        finish();
    }

    /**
     * The custom scheme of an OAuth request's redirect_uri, when an Android
     * application takes that redirect; null otherwise.
     */
    static String callbackScheme(Context context, Uri uri) {
        String redirect;
        try {
            redirect = uri.getQueryParameter("redirect_uri");
        } catch (UnsupportedOperationException e) {
            return null;
        }
        if (redirect == null) return null;
        Uri target = Uri.parse(redirect);
        String scheme = target.getScheme();
        if (scheme == null || scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) {
            return null;
        }
        Intent view = new Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE);
        boolean taken = !context.getPackageManager()
                .queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
        return taken ? scheme : null;
    }

    /** The host's redirect after a sign-in, for the application that takes it. */
    static void deliver(Context context, String url) {
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (scheme == null || scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) {
            return;
        }
        Intent view = new Intent(Intent.ACTION_VIEW, uri)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(view);
        } catch (ActivityNotFoundException e) {
            Log.w(HostLink.TAG, "no application takes the sign-in redirect");
        }
    }
}

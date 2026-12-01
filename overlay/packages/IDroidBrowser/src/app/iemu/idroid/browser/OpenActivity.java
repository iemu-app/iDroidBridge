// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.browser;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * Hands a link to app.iemu.idroid.host's BrowserActivity, which sends it to the
 * host: iOS opens it in its default browser, or signs in with it when it is an
 * OAuth request whose redirect an Android application takes. The host
 * services hold the connection to the host, so the link goes through them.
 */
public final class OpenActivity extends Activity {
    private static final String TAG = "IDroidBrowser";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent link = getIntent();
        if (link != null && link.getData() != null) {
            Intent open = new Intent(Intent.ACTION_VIEW, link.getData())
                    .setClassName("app.iemu.idroid.host", "app.iemu.idroid.host.BrowserActivity");
            try {
                startActivity(open);
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "no host services to open " + link.getData() + ": " + e);
            }
        }
        finish();
    }
}

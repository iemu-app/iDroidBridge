// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONException;

import java.io.IOException;

/**
 * "Share via iOS", for an application that sends without the system chooser:
 * reads what was shared while the grant to it lasts, sends it to the host,
 * and finishes without a window. The chooser itself is ChooserActivity.
 */
public final class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        HostLink link = HostLink.get(this);
        if (!link.connected()) {
            finishWith(R.string.share_unavailable);
            return;
        }
        Intent intent = getIntent();
        Thread worker = new Thread(() -> {
            int message = 0;
            try {
                SharePayload share = SharePayload.collect(this, intent, "share", Frame.MAX_BODY);
                if (!link.send(share.header, share.body)) message = R.string.share_unavailable;
            } catch (SharePayload.TooLarge e) {
                message = R.string.share_too_large;
            } catch (IOException | JSONException | SecurityException e) {
                Log.w(HostLink.TAG, "share: " + e);
                message = R.string.share_failed;
            }
            int result = message;
            runOnUiThread(() -> finishWith(result));
        }, "idroid-host-share");
        worker.start();
    }

    private void finishWith(int message) {
        if (message != 0) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        finish();
    }
}

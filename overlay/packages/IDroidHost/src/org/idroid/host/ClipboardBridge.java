// SPDX-License-Identifier: Apache-2.0
package org.idroid.host;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;
import android.util.Log;

import org.json.JSONException;

import java.nio.charset.StandardCharsets;

/** Text on Android's clipboard goes to the host, and the host's comes in. */
final class ClipboardBridge implements ClipboardManager.OnPrimaryClipChangedListener {
    static final int MAX_TEXT = 1024 * 1024;
    private static final String LABEL = "iOS";

    private final ClipboardManager mClipboard;
    private final HostLink mLink;
    /** The last text the host put on the clipboard, which is not sent back. */
    private String mFromHost;

    ClipboardBridge(Context context, HostLink link) {
        mClipboard = context.getSystemService(ClipboardManager.class);
        mLink = link;
    }

    void start() {
        mClipboard.addPrimaryClipChangedListener(this);
    }

    @Override
    public void onPrimaryClipChanged() {
        ClipData clip = mClipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).getText();
        if (text == null) return;
        String value = text.toString();
        if (value.equals(mFromHost)) return;
        mFromHost = null;
        byte[] body = value.getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_TEXT) return;
        ClipDescription description = clip.getDescription();
        PersistableBundle extras = description == null ? null : description.getExtras();
        boolean sensitive = extras != null
                && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
        try {
            mLink.send(Frame.header("clipboard").put("mime", "text/plain")
                    .put("sensitive", sensitive), body);
        } catch (JSONException e) {
            Log.w(HostLink.TAG, "clipboard header: " + e);
        }
    }

    void applyFromHost(Frame frame) {
        if (frame.body.length > MAX_TEXT) return;
        String value = new String(frame.body, StandardCharsets.UTF_8);
        mFromHost = value;
        mClipboard.setPrimaryClip(ClipData.newPlainText(LABEL, value));
    }
}

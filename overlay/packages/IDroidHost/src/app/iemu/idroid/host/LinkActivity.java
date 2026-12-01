// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Text messages, calls and emails: the image has no messaging, phone or mail
 * application, so an sms:, smsto:, mms:, mmsto:, tel: or mailto: link an
 * application opens (ACTION_SENDTO, ACTION_VIEW, ACTION_DIAL) goes to the
 * host with what the intent adds (`link`), which opens the device's Messages,
 * Phone or Mail; iOS asks before it places a call. ACTION_CALL is not taken.
 * This activity finishes at once, whether or not the device could open it.
 */
public final class LinkActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        Uri uri = intent.getData();
        // ACTION_DIAL with no number opens the dialer, which the device has no link for.
        String url = uri != null ? uri.toString() : Intent.ACTION_DIAL.equals(intent.getAction()) ? "tel:" : null;
        HostLink link = HostLink.get(this);
        if (url != null) {
            try {
                if (!link.offers("link") || !link.send(header(intent, url), null)) {
                    Toast.makeText(this, R.string.open_unavailable, Toast.LENGTH_SHORT).show();
                }
            } catch (JSONException e) {
                Log.w(HostLink.TAG, "link: " + e);
            }
        }
        finish();
    }

    private static JSONObject header(Intent intent, String url) throws JSONException {
        JSONObject header = Frame.header("link").put("url", url);
        CharSequence body = intent.getCharSequenceExtra("sms_body");
        if (body == null) body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (body != null) header.put("body", body.toString());
        CharSequence subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
        if (subject != null) header.put("subject", subject.toString());
        putAddresses(header, "to", intent, Intent.EXTRA_EMAIL);
        putAddresses(header, "cc", intent, Intent.EXTRA_CC);
        putAddresses(header, "bcc", intent, Intent.EXTRA_BCC);
        return header;
    }

    /** An address extra, a String[] as Intent documents it or a single String as some applications send it. */
    private static void putAddresses(JSONObject header, String field, Intent intent, String extra)
            throws JSONException {
        if (!intent.hasExtra(extra)) return;
        String[] addresses = intent.getStringArrayExtra(extra);
        if (addresses == null) {
            String one = intent.getStringExtra(extra);
            if (one != null) addresses = new String[] {one};
        }
        if (addresses == null || addresses.length == 0) return;
        JSONArray list = new JSONArray();
        for (String address : addresses) {
            if (address != null && !address.trim().isEmpty()) list.put(address.trim());
        }
        if (list.length() > 0) header.put(field, list);
    }
}

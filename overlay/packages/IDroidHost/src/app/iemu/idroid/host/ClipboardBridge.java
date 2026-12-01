// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;
import android.util.Log;

import org.json.JSONException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Text on Android's clipboard goes to the host, and the host's comes in. The
 * host's comes as an offer: the clip holds a URI of ClipboardProvider and
 * marks its text deferred, and the framework's clipboard service reads it
 * when an application first reads the clip. The host reads its own
 * clipboard only then, because the device asks the person before an
 * application reads what another one copied.
 */
final class ClipboardBridge implements ClipboardManager.OnPrimaryClipChangedListener {
    static final int MAX_TEXT = 1024 * 1024;
    private static final String LABEL = "iOS";
    /** ClipboardService reads the clip's one text/plain URI when an application reads it. */
    private static final String EXTRA_DEFERRED_TEXT = "com.kernarium.clipboard.DEFERRED_TEXT";
    /** How long the host may take, which includes the person answering the device. */
    private static final long READ_TIMEOUT_MS = 60_000;

    /** The host's offer the clip stands for, and its text once read; guarded by this. */
    private long mOffer = -1;
    private String mOfferText;
    /** One read of the host's clipboard at a time; held while the host answers. */
    private final Object mReadLock = new Object();

    private final ClipboardManager mClipboard;
    private final HostLink mLink;
    /** The last text the host put on the clipboard, which is not sent back. */
    private volatile String mFromHost;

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

    /** The host has new text: the clip stands for it until something reads it. */
    void offerFromHost(Frame frame) {
        long id = frame.header.optLong("id", -1);
        synchronized (this) {
            mOffer = id;
            mOfferText = null;
        }
        ClipDescription description = new ClipDescription(LABEL,
                new String[] {ClipDescription.MIMETYPE_TEXT_PLAIN});
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(EXTRA_DEFERRED_TEXT, true);
        description.setExtras(extras);
        mClipboard.setPrimaryClip(new ClipData(description, new ClipData.Item(ClipboardProvider.uri(id))));
    }

    /**
     * The text of the host's offer `id`, read from the host the first time;
     * empty for an offer that was replaced, or when the host or the person
     * gives none.
     */
    String readOffer(long id) {
        synchronized (mReadLock) {
            synchronized (this) {
                if (id != mOffer) return "";
                if (mOfferText != null) return mOfferText;
            }
            String text = "";
            try {
                Frame reply = mLink.request(Frame.header("clipboard.read").put("id", id), null,
                        READ_TIMEOUT_MS);
                if (reply.body.length <= MAX_TEXT) text = new String(reply.body, StandardCharsets.UTF_8);
            } catch (IOException | JSONException e) {
                Log.w(HostLink.TAG, "clipboard.read: " + e.getMessage());
            }
            synchronized (this) {
                if (id == mOffer) mOfferText = text;
            }
            // The clip becomes this text; it came from the host and does not go back.
            mFromHost = text;
            return text;
        }
    }

    void applyFromHost(Frame frame) {
        if (frame.body.length > MAX_TEXT) return;
        String value = new String(frame.body, StandardCharsets.UTF_8);
        mFromHost = value;
        mClipboard.setPrimaryClip(ClipData.newPlainText(LABEL, value));
    }
}

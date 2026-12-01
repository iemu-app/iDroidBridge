// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * A WebView's message channels (`createWebMessageChannel`, `postWebMessage`).
 * Both ends of a new channel are the application's, and a message on one
 * reaches the other here. When the application sends one end to the page,
 * the device makes the channel in the page (WebViewPage on the host): the
 * page gets a port of its own, and the end the application kept is bound to
 * the device's other end, by a token, from then on.
 */
final class Ports {
    private final BiConsumer<String, Bundle> mSend;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** The application's ends bound to the page, by token. */
    private final Map<String, End> mEnds = new HashMap<>();

    /** `send` makes a call of the WebView to the relay. */
    Ports(BiConsumer<String, Bundle> send) {
        mSend = send;
    }

    final class End extends WebMessagePort {
        final String mToken = UUID.randomUUID().toString();
        End mPeer;
        boolean mClosed;
        boolean mTransferred;
        boolean mInPage;
        private WebMessageCallback mCallback;
        private Handler mHandler;
        /** What arrived before the application set a callback. */
        private final List<WebMessage> mWaiting = new ArrayList<>();

        @Override
        public void postMessage(WebMessage message) {
            if (mClosed || mTransferred) throw new IllegalStateException("Port is already closed or transferred");
            WebMessagePort[] ports = message.getPorts();
            if (mInPage) {
                Bundle extras = new Bundle();
                extras.putString("port", mToken);
                extras.putString("message", message.getData() == null ? "" : message.getData());
                extras.putStringArray("ports", transfer(ports));
                mSend.accept("portpost", extras);
            } else if (mPeer != null && !mPeer.mClosed) {
                mPeer.receive(new WebMessage(message.getData(), ports));
            }
        }

        @Override
        public void close() {
            if (mClosed) return;
            mClosed = true;
            if (mInPage) {
                mEnds.remove(mToken);
                Bundle extras = new Bundle();
                extras.putString("port", mToken);
                mSend.accept("portclose", extras);
            }
        }

        @Override
        public void setWebMessageCallback(WebMessageCallback callback) {
            setWebMessageCallback(callback, null);
        }

        @Override
        public void setWebMessageCallback(WebMessageCallback callback, Handler handler) {
            mCallback = callback;
            mHandler = handler;
            if (callback == null) return;
            List<WebMessage> waiting = new ArrayList<>(mWaiting);
            mWaiting.clear();
            for (WebMessage message : waiting) receive(message);
        }

        void receive(WebMessage message) {
            WebMessageCallback callback = mCallback;
            if (callback == null) {
                mWaiting.add(message);
                return;
            }
            (mHandler != null ? mHandler : mMain).post(() -> {
                if (!mClosed) callback.onMessage(this, message);
            });
        }
    }

    WebMessagePort[] channel() {
        End first = new End();
        End second = new End();
        first.mPeer = second;
        second.mPeer = first;
        return new WebMessagePort[] {first, second};
    }

    /**
     * Gives the page `ports`: each stops being the application's, and the end
     * it pairs with is bound to the page. Answers the bound ends' tokens.
     */
    private String[] transfer(WebMessagePort[] ports) {
        if (ports == null) return new String[0];
        List<End> kept = new ArrayList<>();
        for (WebMessagePort port : ports) {
            if (!(port instanceof End)) throw new IllegalArgumentException("Not a port of this WebView");
            End end = (End) port;
            if (end.mClosed || end.mTransferred) {
                throw new IllegalStateException("Port is already closed or transferred");
            }
            end.mTransferred = true;
            End keep = end.mPeer;
            if (keep == null || keep.mClosed) continue;
            keep.mInPage = true;
            mEnds.put(keep.mToken, keep);
            kept.add(keep);
        }
        String[] tokens = new String[kept.size()];
        for (int i = 0; i < tokens.length; i++) tokens[i] = kept.get(i).mToken;
        // What the kept end sent before it was bound waits on the end now in the page.
        for (End keep : kept) {
            List<WebMessage> waiting = new ArrayList<>(keep.mPeer.mWaiting);
            keep.mPeer.mWaiting.clear();
            mMain.post(() -> {
                for (WebMessage message : waiting) if (!keep.mClosed) keep.postMessage(message);
            });
        }
        return tokens;
    }

    /** `postWebMessage`: Uri.EMPTY or "*" for a page of any origin. */
    void postToFrame(WebMessage message, Uri targetOrigin) {
        String origin = targetOrigin == null || Uri.EMPTY.equals(targetOrigin) ? "*" : targetOrigin.toString();
        Bundle extras = new Bundle();
        extras.putString("origin", origin.isEmpty() ? "*" : origin);
        extras.putString("message", message.getData() == null ? "" : message.getData());
        extras.putStringArray("ports", transfer(message.getPorts()));
        mSend.accept("framepost", extras);
    }

    /** A message the page posted on its end of the channel `port` names. */
    void deliver(Bundle data) {
        End end = mEnds.get(data.getString("port"));
        if (end != null && !end.mClosed) end.receive(new WebMessage(data.getString("message", "")));
    }
}

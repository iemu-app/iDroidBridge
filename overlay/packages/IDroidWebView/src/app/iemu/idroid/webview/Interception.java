// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.function.BiFunction;

/**
 * Whether the WebView's client answers its pages' requests itself
 * (shouldInterceptRequest) and follows their loads (onLoadResource), as
 * the device hears it ("intercept", host services capability
 * `webview.proxy`). The device then loads the application's pages through
 * its proxy, which asks the client about every request of every page
 * (Loader.serveProxied); a host without the proxy does not answer, and the
 * WebView serves the application's own origins as before (Local).
 */
final class Interception {
    /** A call to the relay about this WebView: its answer, null without one. */
    private final BiFunction<String, Bundle, Bundle> mCall;
    private boolean mRequests;
    private boolean mResources;
    private volatile boolean mProxied;

    Interception(BiFunction<String, Bundle, Bundle> call) {
        mCall = call;
    }

    /** Whether the device's proxy carries the pages' requests to the client. */
    boolean proxied() {
        return mProxied;
    }

    /** The application set `client`: the device hears of a change. */
    void update(WebViewClient client) {
        boolean requests = answersRequests(client);
        boolean resources = followsLoads(client);
        if (requests == mRequests && resources == mResources) return;
        mRequests = requests;
        mResources = resources;
        send();
    }

    /** The host came back without the views: it hears again. */
    void resend() {
        if (mRequests || mResources) send();
    }

    private void send() {
        Bundle extras = new Bundle();
        extras.putBoolean("requests", mRequests);
        extras.putBoolean("resources", mResources);
        Bundle answer = mCall.apply("intercept", extras);
        mProxied = mRequests && answer != null && answer.getBoolean("proxy");
    }

    /** Whether the client answers requests itself: most leave Android's to the network. */
    static boolean answersRequests(WebViewClient client) {
        return overrides(client, "shouldInterceptRequest", WebView.class, WebResourceRequest.class)
                || overrides(client, "shouldInterceptRequest", WebView.class, String.class);
    }

    static boolean followsLoads(WebViewClient client) {
        return overrides(client, "onLoadResource", WebView.class, String.class);
    }

    private static boolean overrides(WebViewClient client, String name, Class<?>... parameters) {
        if (client == null) return false;
        try {
            return client.getClass().getMethod(name, parameters).getDeclaringClass() != WebViewClient.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }
}

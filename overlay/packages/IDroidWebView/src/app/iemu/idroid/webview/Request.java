// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.net.Uri;
import android.webkit.WebResourceRequest;

import java.util.Collections;
import java.util.Map;

/** A navigation or a request of a page, as the device's web view reported it. */
final class Request implements WebResourceRequest {
    private final Uri mUrl;
    private final boolean mMainFrame;
    private final boolean mGesture;
    private final boolean mRedirect;
    private final String mMethod;
    private final Map<String, String> mHeaders;

    /** A main-frame navigation. */
    Request(String url, boolean gesture, boolean redirect) {
        this(url, true, gesture, redirect, "GET", null);
    }

    /** A request for a URL the guest serves (Loader). */
    Request(String url, boolean mainFrame, String method, Map<String, String> headers) {
        this(url, mainFrame, false, false, method, headers);
    }

    private Request(String url, boolean mainFrame, boolean gesture, boolean redirect, String method,
            Map<String, String> headers) {
        mUrl = Uri.parse(url == null ? "" : url);
        mMainFrame = mainFrame;
        mGesture = gesture;
        mRedirect = redirect;
        mMethod = method == null ? "GET" : method;
        mHeaders = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
    }

    @Override
    public Uri getUrl() {
        return mUrl;
    }

    @Override
    public boolean isForMainFrame() {
        return mMainFrame;
    }

    @Override
    public boolean isRedirect() {
        return mRedirect;
    }

    @Override
    public boolean hasGesture() {
        return mGesture;
    }

    @Override
    public String getMethod() {
        return mMethod;
    }

    @Override
    public Map<String, String> getRequestHeaders() {
        return mHeaders;
    }
}

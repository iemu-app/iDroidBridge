// SPDX-License-Identifier: Apache-2.0
package org.idroid.webview;

import android.net.Uri;
import android.webkit.WebResourceRequest;

import java.util.Collections;
import java.util.Map;

/** A main-frame navigation, as the device's web view reported it. */
final class Request implements WebResourceRequest {
    private final Uri mUrl;
    private final boolean mGesture;
    private final boolean mRedirect;

    Request(String url, boolean gesture, boolean redirect) {
        mUrl = Uri.parse(url == null ? "" : url);
        mGesture = gesture;
        mRedirect = redirect;
    }

    @Override
    public Uri getUrl() {
        return mUrl;
    }

    @Override
    public boolean isForMainFrame() {
        return true;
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
        return "GET";
    }

    @Override
    public Map<String, String> getRequestHeaders() {
        return Collections.emptyMap();
    }
}

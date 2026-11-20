// SPDX-License-Identifier: Apache-2.0
package com.android.webview.chromium;

import android.webkit.WebViewDelegate;
import android.webkit.WebViewFactoryProvider;

/**
 * The class Android's WebViewFactory loads from the WebView package, by this
 * name, and asks for the provider: iDroid's, which shows each WebView with a
 * web view of the device.
 */
public final class WebViewChromiumFactoryProviderForT {
    private WebViewChromiumFactoryProviderForT() {}

    public static WebViewFactoryProvider create(WebViewDelegate delegate) {
        return new org.idroid.webview.Factory(delegate);
    }
}

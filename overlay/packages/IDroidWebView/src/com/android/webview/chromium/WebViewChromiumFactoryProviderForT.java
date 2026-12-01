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
        return new app.iemu.idroid.webview.Factory(delegate);
    }

    /**
     * What the WebView zygote, which forks a multiprocess provider's renderer
     * processes, calls to load what they share. This provider's WebViews are
     * the device's and start no renderer, so there is nothing to load.
     */
    public static boolean preloadInZygote() {
        return true;
    }
}

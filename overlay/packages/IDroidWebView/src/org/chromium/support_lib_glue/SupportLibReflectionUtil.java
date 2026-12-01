// SPDX-License-Identifier: Apache-2.0
package org.chromium.support_lib_glue;

import java.lang.reflect.InvocationHandler;

/**
 * Where AndroidX WebKit (androidx.webkit) looks in the WebView package for
 * the features it may use beyond the framework's WebView: it loads this class
 * from the provider's class loader and calls this method by name.
 */
public final class SupportLibReflectionUtil {
    private SupportLibReflectionUtil() {}

    public static InvocationHandler createWebViewProviderFactory() {
        return app.iemu.idroid.webview.Compat.factory();
    }
}

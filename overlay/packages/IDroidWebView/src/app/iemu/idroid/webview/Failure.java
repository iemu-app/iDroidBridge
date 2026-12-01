// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.webkit.WebResourceError;

/** A failed load, with WebViewClient's code for it. */
final class Failure extends WebResourceError {
    private final int mCode;
    private final String mDescription;

    Failure(int code, String description) {
        mCode = code;
        mDescription = description == null ? "" : description;
    }

    @Override
    public int getErrorCode() {
        return mCode;
    }

    @Override
    public CharSequence getDescription() {
        return mDescription;
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.webkit.WebBackForwardList;
import android.webkit.WebHistoryItem;

/** The back-forward list: the device's web view keeps it, so the guest sees none of its items. */
final class History extends WebBackForwardList {
    @Override
    public WebHistoryItem getCurrentItem() {
        return null;
    }

    @Override
    public int getCurrentIndex() {
        return -1;
    }

    @Override
    public WebHistoryItem getItemAtIndex(int index) {
        return null;
    }

    @Override
    public int getSize() {
        return 0;
    }

    @Override
    protected History clone() {
        return new History();
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.graphics.Bitmap;
import android.webkit.WebBackForwardList;
import android.webkit.WebHistoryItem;

import java.util.ArrayList;
import java.util.List;

/**
 * The back-forward list: the device's web view keeps it, and its last
 * webview.state carries a copy, the pages nearest the current one.
 */
final class History extends WebBackForwardList {
    private final List<String> mUrls;
    private final List<String> mTitles;
    private final int mIndex;

    History(List<String> urls, List<String> titles, int index) {
        mUrls = new ArrayList<>(urls);
        mTitles = new ArrayList<>(titles);
        mIndex = index >= 0 && index < mUrls.size() ? index : -1;
    }

    @Override
    public WebHistoryItem getCurrentItem() {
        return getItemAtIndex(mIndex);
    }

    @Override
    public int getCurrentIndex() {
        return mIndex;
    }

    @Override
    public WebHistoryItem getItemAtIndex(int index) {
        if (index < 0 || index >= mUrls.size()) return null;
        String title = index < mTitles.size() ? mTitles.get(index) : "";
        return new Item(index, mUrls.get(index), title);
    }

    @Override
    public int getSize() {
        return mUrls.size();
    }

    @Override
    protected History clone() {
        return new History(mUrls, mTitles, mIndex);
    }

    private static final class Item extends WebHistoryItem {
        private final int mId;
        private final String mUrl;
        private final String mTitle;

        Item(int id, String url, String title) {
            mId = id;
            mUrl = url;
            mTitle = title;
        }

        @Override
        @Deprecated
        public int getId() {
            return mId;
        }

        @Override
        public String getUrl() {
            return mUrl;
        }

        @Override
        public String getOriginalUrl() {
            return mUrl;
        }

        @Override
        public String getTitle() {
            return mTitle;
        }

        @Override
        public Bitmap getFavicon() {
            return null;
        }

        @Override
        protected Item clone() {
            return new Item(mId, mUrl, mTitle);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerWebSettings;
import android.webkit.WebSettings;

/**
 * The application's service workers. The device's web views run none (a
 * page sees no navigator.serviceWorker), so the client is never asked; the
 * settings keep what the application set, which it reads back.
 */
final class Workers extends BaseServiceWorkerController {
    private final Settings mSettings = new Settings();
    private volatile ServiceWorkerClient mClient;

    @Override
    public ServiceWorkerWebSettings getServiceWorkerWebSettings() {
        return mSettings;
    }

    @Override
    public void setServiceWorkerClient(ServiceWorkerClient client) {
        mClient = client;
    }

    private static final class Settings extends ServiceWorkerWebSettings {
        private volatile int mCacheMode = WebSettings.LOAD_DEFAULT;
        private volatile boolean mContentAccess = true;
        private volatile boolean mFileAccess;
        private volatile boolean mBlockNetworkLoads;

        @Override public void setCacheMode(int mode) { mCacheMode = mode; }
        @Override public int getCacheMode() { return mCacheMode; }
        @Override public void setAllowContentAccess(boolean allow) { mContentAccess = allow; }
        @Override public boolean getAllowContentAccess() { return mContentAccess; }
        @Override public void setAllowFileAccess(boolean allow) { mFileAccess = allow; }
        @Override public boolean getAllowFileAccess() { return mFileAccess; }
        @Override public void setBlockNetworkLoads(boolean flag) { mBlockNetworkLoads = flag; }
        @Override public boolean getBlockNetworkLoads() { return mBlockNetworkLoads; }
    }
}

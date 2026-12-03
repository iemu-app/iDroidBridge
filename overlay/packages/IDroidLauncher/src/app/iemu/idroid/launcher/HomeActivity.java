// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import app.iemu.idroid.sideband.Sideband;

/**
 * The home screen. With a host that shows the native launcher, the window is
 * transparent, edge to edge and under the system bars, and one surface fills
 * it whose sideband stream names the display-layer region NativeHome.REGION:
 * the host draws its native Home there, and Android's status bar, shade,
 * dialogs and keyboard draw over it. With a host that does not, it is
 * Android's grid of applications (AppGrid). Until a host says which, it is
 * the region, as the host connects only once Android has booted and draws a
 * region before it hears what fills it; the grid follows when no host has
 * connected for a while after the first home screen of the process, so a
 * window made again later shows it at once.
 */
public final class HomeActivity extends Activity implements NativeHome.Home {
    private static final long NO_HOST_MS = 20000;
    private static final int MODE_REGION = 1;
    private static final int MODE_GRID = 2;

    /** The region could not be named (no library): the grid stands in for good. */
    private static boolean sNoRegion;
    /** When the process stops waiting for a host (uptime), from its first home screen on. */
    private static long sNoHostAt;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private boolean mHostSaid;
    private final Runnable mNoHost = () -> {
        if (!mHostSaid) show(MODE_GRID);
    };
    private NativeHome mNative;
    private FrameLayout mRoot;
    private int mMode = -1;
    private AppGrid mGrid;
    private boolean mDarkIcons;
    /** Back closes the host's cards while they are open over the home screen. */
    private final OnBackInvokedCallback mCardsBack = () -> mNative.back();
    private boolean mCardsBackRegistered;
    /** Whether the home screen shows, from its resumption to its stop: HOME then is Home again. */
    private boolean mShown;
    /**
     * A HOME that came while the home screen was paused for it, told to the
     * host once the home screen is resumed and shown again.
     */
    private Intent mHomeIntent;
    private boolean mHomeAgain;

    /** The native half of Sideband, in the home screen's own library. */
    private static final class Region {
        static {
            System.loadLibrary("idroidlauncher");
        }

        static void name(Surface surface) {
            Sideband.set(surface, NativeHome.REGION);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Edge to edge, the display cutout included (the theme's windowLayoutInDisplayCutoutMode).
        getWindow().setDecorFitsSystemWindows(false);
        mRoot = new FrameLayout(this);
        mRoot.setOnApplyWindowInsetsListener((view, insets) -> {
            mNative.insets(this, insets);
            return view.onApplyWindowInsets(insets);
        });
        setContentView(mRoot);
        mNative = NativeHome.get(this);
        mNative.attach(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        // Android starts the home screen: the native launcher runs, again after HOME was another's.
        mNative.start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mShown = true;
        mNative.resumed(this, true);
        if (mHomeIntent != null) {
            Intent intent = mHomeIntent;
            mHomeIntent = null;
            mNative.homeIntent(intent, mHomeAgain);
        }
    }

    @Override
    protected void onPause() {
        mNative.resumed(this, false);
        super.onPause();
    }

    @Override
    protected void onStop() {
        mShown = false;
        mHomeIntent = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        mHandler.removeCallbacks(mNoHost);
        mNative.detach(this);
        if (mGrid != null) mGrid.destroy();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (mGrid != null) mGrid.configurationChanged(configuration);
    }

    /** Home again while showing. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (mGrid != null) mGrid.scrollToTop();
        mHomeIntent = intent;
        mHomeAgain = mShown;
    }

    /** The home screen has nothing to go back to, but the host's cards close. */
    @Override
    public void onBackPressed() {
        mNative.back();
    }

    @Override
    public void cards(boolean shown) {
        if (shown == mCardsBackRegistered) return;
        mCardsBackRegistered = shown;
        OnBackInvokedDispatcher dispatcher = getOnBackInvokedDispatcher();
        if (shown) {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, mCardsBack);
        } else {
            dispatcher.unregisterOnBackInvokedCallback(mCardsBack);
        }
    }

    @Override
    public void hostChanged(Boolean nativeLauncher) {
        if (nativeLauncher != null) {
            mHostSaid = true;
            mHandler.removeCallbacks(mNoHost);
            show(nativeLauncher ? MODE_REGION : MODE_GRID);
        } else if (mMode < 0) {
            long now = SystemClock.uptimeMillis();
            if (sNoHostAt == 0) sNoHostAt = now + NO_HOST_MS;
            if (now >= sNoHostAt) {
                show(MODE_GRID);
                return;
            }
            show(MODE_REGION);
            mHandler.postDelayed(mNoHost, sNoHostAt - now);
        }
    }

    @Override
    public void appearance(boolean darkIcons) {
        mDarkIcons = darkIcons;
        applyAppearance();
    }

    private void show(int mode) {
        if (sNoRegion) mode = MODE_GRID;
        if (mode == mMode) return;
        mMode = mode;
        mRoot.removeAllViews();
        if (mGrid != null) {
            mGrid.destroy();
            mGrid = null;
        }
        Window window = getWindow();
        if (mode == MODE_REGION) {
            // The region covers the whole window: no wallpaper to draw beneath it.
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            SurfaceView region = new SurfaceView(this);
            region.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    try {
                        Region.name(holder.getSurface());
                    } catch (LinkageError e) {
                        // No library to name the region with: Android's grid is a home screen still.
                        Log.e(NativeHome.TAG, "the home screen's region: " + e);
                        sNoRegion = true;
                        mHandler.post(() -> show(MODE_GRID));
                    }
                }

                @Override
                public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

                @Override
                public void surfaceDestroyed(SurfaceHolder holder) {}
            });
            mRoot.addView(region, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            mGrid = new AppGrid(this);
            mRoot.addView(mGrid.view(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        applyAppearance();
        mNative.region(this, mode == MODE_REGION);
        mRoot.requestApplyInsets();
    }

    /** The bars' icons: as the host asks over the native Home, light over the wallpaper. */
    private void applyAppearance() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller == null) return;
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(mMode == MODE_REGION && mDarkIcons ? light : 0, light);
    }
}

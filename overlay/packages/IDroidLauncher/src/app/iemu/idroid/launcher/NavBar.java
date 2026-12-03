// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.InsetsFrameProvider;
import android.view.InsetsSource;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;

import java.util.Objects;

/**
 * The navigation bar of a large screen. Where the smallest width is 600 dp
 * or more, SystemUI draws none: it leaves the display's navigation bar
 * window to the recents component's taskbar (NavigationBarControllerImpl,
 * TaskbarDelegate), as Launcher3's is. This is that window, added while
 * SystemUI binds the recents service (RecentsService) and the screen is
 * large: it gives the applications the navigation bar's insets, and the host
 * draws the bar over it (NativeHome: `launcher.mode` from the host,
 * `launcher.bar` to it), three buttons or the gesture pill as the person
 * chose in Settings, or in PC mode the taskbar. Until a host says it draws,
 * and once it goes, the window draws three buttons of its own. Everything
 * runs on the main thread.
 */
final class NavBar {
    interface Listener {
        /** What the host draws changed (`launcher.bar`). */
        void barChanged();
    }

    /** QuickStepContract.SYSUI_STATE_*: SystemUI's state, as ILauncherProxy.onSystemUiStateChanged gives it. */
    private static final long STATE_NAV_BAR_HIDDEN = 1L << 1;
    private static final long STATE_IME_VISIBLE = 1L << 18;
    /** Utilities.isLargeScreen: SystemUI hands the bar to the taskbar from this smallest width on. */
    static final int LARGE_SCREEN_DP = 600;
    private static final String NAVIGATION_MODE = "navigation_mode";
    private static final int NAVIGATION_GESTURES = 2;
    /** SystemUI may still have its own bar while the screen grows: the window is tried again. */
    private static final long RETRY_MS = 1000;
    private static final int MAX_RETRIES = 10;

    private static NavBar sCurrent;
    private static Listener sListener;

    private final Context mContext;
    private final Display mDisplay;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Binder mInsetsOwner = new Binder();
    /** The window's context, made the first time the screen is large. */
    private Context mWindowContext;
    private WindowManager mWindows;
    private Buttons mButtons;
    private WindowManager.LayoutParams mParams;
    private boolean mAdded;
    private int mRetries;
    private boolean mLarge;
    private boolean mLandscape;
    private int mSmallestWidthDp;
    private boolean mGestures;
    /** What the host draws: "tablet", "pc", or null while no host draws the bar. */
    private String mHostMode;
    private boolean mHidden;
    private boolean mImeShown;
    private boolean mDark;

    private final Runnable mRetry = this::update;

    private final ContentObserver mNavigationMode = new ContentObserver(mMain) {
        @Override
        public void onChange(boolean selfChange) {
            update();
        }
    };

    /** The service SystemUI bound made it; null while none is bound. */
    static NavBar current() {
        return sCurrent;
    }

    /** NativeHome hears what the host is to draw. */
    static void setListener(Listener listener) {
        sListener = listener;
    }

    NavBar(Context context) {
        mContext = context;
        mDisplay = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    }

    void start() {
        sCurrent = this;
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(NAVIGATION_MODE), false, mNavigationMode);
        mHostMode = drawnMode(NativeHome.hostMode());
        update();
    }

    void stop() {
        if (sCurrent == this) sCurrent = null;
        mContext.getContentResolver().unregisterContentObserver(mNavigationMode);
        mMain.removeCallbacks(mRetry);
        remove();
        changed();
    }

    /** The screen's size or density, or the navigation mode's resources, changed. */
    void configurationChanged() {
        update();
    }

    /** The host draws the bar in this mode ("tablet", "pc"), or no host does (null). */
    void setHostMode(String mode) {
        mode = drawnMode(mode);
        if (Objects.equals(mode, mHostMode)) return;
        mHostMode = mode;
        update();
    }

    /** The modes the host draws a large screen's bar in; null for any other. */
    private static String drawnMode(String mode) {
        return "tablet".equals(mode) || "pc".equals(mode) ? mode : null;
    }

    /** SystemUI's state: the bar hidden (an application's immersive mode), the keyboard shown. */
    void systemUiState(long flags) {
        boolean hidden = (flags & STATE_NAV_BAR_HIDDEN) != 0;
        boolean ime = (flags & STATE_IME_VISIBLE) != 0;
        if (hidden == mHidden && ime == mImeShown) return;
        mHidden = hidden;
        mImeShown = ime;
        if (mButtons != null) mButtons.invalidate();
        changed();
    }

    /** The bar's buttons are dark over a light application (LightBarTransitionsController). */
    void darkIntensity(float intensity) {
        boolean dark = intensity > 0.5f;
        if (dark == mDark) return;
        mDark = dark;
        if (mButtons != null) mButtons.invalidate();
        changed();
    }

    // ---- What the host hears (`launcher.bar`) ----

    int smallestWidthDp() {
        return mSmallestWidthDp;
    }

    /** What the host draws: "buttons", "gestures", "taskbar", or "none" on a screen SystemUI draws the bar of. */
    String kind() {
        if (!mLarge) return "none";
        if (taskbar()) return "taskbar";
        return mGestures ? "gestures" : "buttons";
    }

    /** PC mode's taskbar, which the host draws: it has the buttons in either navigation mode. */
    private boolean taskbar() {
        return "pc".equals(mHostMode);
    }

    /** Whether the host draws the bar now: its window is there, shown, and left to the host. */
    boolean shown() {
        return mAdded && mHostMode != null && !mHidden;
    }

    /** The height the bar takes at the bottom of the screen, in pixels. */
    int height() {
        return mParams != null ? navigationInset() : 0;
    }

    boolean dark() {
        return mDark;
    }

    /**
     * Whether WM Shell's split screen places its two applications side by
     * side on the screen as it stands, else one above the other: as
     * SplitScreenUtils.isLeftRightSplit decides, from the framework's
     * config_leftRightSplitInPortrait, the smallest width and the orientation.
     */
    boolean splitLeftRight() {
        Resources res = mContext.getResources();
        int id = res.getIdentifier("config_leftRightSplitInPortrait", "bool", "android");
        boolean inPortrait = id != 0 && res.getBoolean(id);
        return inPortrait && mLarge ? !mLandscape : mLandscape;
    }

    boolean imeShown() {
        return mImeShown;
    }

    // ---- The window ----

    private void update() {
        mMain.removeCallbacks(mRetry);
        Point size = new Point();
        mDisplay.getRealSize(size);
        float density = mContext.getResources().getConfiguration().densityDpi / 160f;
        mSmallestWidthDp = Math.round(Math.min(size.x, size.y) / density);
        mLarge = mSmallestWidthDp >= LARGE_SCREEN_DP;
        mLandscape = size.x >= size.y;
        mGestures = gestures();
        if (!mLarge) {
            remove();
            changed();
            return;
        }
        if (mWindowContext == null) {
            try {
                mWindowContext = mContext.createDisplayContext(mDisplay)
                        .createWindowContext(WindowManager.LayoutParams.TYPE_NAVIGATION_BAR, null);
            } catch (RuntimeException e) {
                Log.e(NativeHome.TAG, "navigation bar: no window of the type: " + e);
                mLarge = false;
                changed();
                return;
            }
            mWindows = mWindowContext.getSystemService(WindowManager.class);
            mButtons = new Buttons(mWindowContext);
        }
        WindowManager.LayoutParams params = params();
        mButtons.setVisibility(mHostMode == null ? View.VISIBLE : View.INVISIBLE);
        mButtons.invalidate();
        try {
            if (mAdded) {
                mWindows.updateViewLayout(mButtons, params);
            } else {
                mWindows.addView(mButtons, params);
                mAdded = true;
                mRetries = 0;
                Log.i(NativeHome.TAG, "navigation bar: added for a screen " + mSmallestWidthDp + " dp wide");
            }
            mParams = params;
        } catch (RuntimeException e) {
            // Another navigation bar is the display's still (SystemUI's, going as the screen grew).
            Log.w(NativeHome.TAG, "navigation bar: " + e);
            if (!mAdded && mRetries++ < MAX_RETRIES) mMain.postDelayed(mRetry, RETRY_MS);
        }
        changed();
    }

    private void remove() {
        if (!mAdded) return;
        try {
            mWindows.removeViewImmediate(mButtons);
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "navigation bar: " + e);
        }
        mAdded = false;
        mParams = null;
    }

    private void changed() {
        Listener listener = sListener;
        if (listener != null) listener.barChanged();
    }

    /**
     * The window: as tall as what it gives the applications, at the bottom.
     * While the host draws, Android draws nothing there and never gets a
     * touch: the host takes the bar's touches.
     */
    private WindowManager.LayoutParams params() {
        int navigation = navigationInset();
        int gestures = gestureBar() ? dimension("navigation_bar_gesture_height", 32) : navigation;
        int height = Math.max(navigation, gestures);
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if (mHostMode != null) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, height,
                WindowManager.LayoutParams.TYPE_NAVIGATION_BAR, flags, PixelFormat.TRANSLUCENT);
        params.setTitle("IDroidNavigationBar");
        params.packageName = mContext.getPackageName();
        params.gravity = Gravity.BOTTOM;
        params.setFitInsetsTypes(0);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.privateFlags |= WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION;
        params.receiveInsetsIgnoringZOrder = true;
        // The same five sources in every state: WindowManager keeps a window's set.
        boolean gestureBar = gestureBar();
        int side = mHostMode != null && mGestures ? backGestureInset() : 0;
        params.providedInsets = new InsetsFrameProvider[] {
                new InsetsFrameProvider(mInsetsOwner, 0, WindowInsets.Type.navigationBars())
                        .setInsetsSize(Insets.of(0, 0, 0, navigation))
                        .setFlags(gestureBar ? InsetsSource.FLAG_SUPPRESS_SCRIM : 0, InsetsSource.FLAG_SUPPRESS_SCRIM),
                new InsetsFrameProvider(mInsetsOwner, 0, WindowInsets.Type.tappableElement())
                        .setInsetsSize(Insets.of(0, 0, 0, gestureBar ? 0 : navigation)),
                new InsetsFrameProvider(mInsetsOwner, 0, WindowInsets.Type.mandatorySystemGestures())
                        .setInsetsSize(Insets.of(0, 0, 0, gestures)),
                new InsetsFrameProvider(mInsetsOwner, 0, WindowInsets.Type.systemGestures())
                        .setSource(InsetsFrameProvider.SOURCE_DISPLAY).setInsetsSize(Insets.of(side, 0, 0, 0)),
                new InsetsFrameProvider(mInsetsOwner, 1, WindowInsets.Type.systemGestures())
                        .setSource(InsetsFrameProvider.SOURCE_DISPLAY).setInsetsSize(Insets.of(0, 0, side, 0)),
        };
        return params;
    }

    /** Whether the person chose gesture navigation (SystemUI keeps the choice; the platform's default before). */
    private boolean gestures() {
        int mode = Settings.Secure.getInt(mContext.getContentResolver(), NAVIGATION_MODE, -1);
        if (mode < 0) {
            Resources resources = mContext.getResources();
            int id = resources.getIdentifier("config_navBarInteractionMode", "integer", "android");
            if (id != 0) mode = resources.getInteger(id);
        }
        return mode == NAVIGATION_GESTURES;
    }

    /** The host draws the gesture pill. */
    private boolean gestureBar() {
        return mHostMode != null && mGestures && !taskbar();
    }

    /**
     * The bar's own height: the taskbar's, the gesture pill's, or the
     * buttons' (Android's own resources, which the mode overlays).
     */
    private int navigationInset() {
        if (taskbar()) return dimension("taskbar_frame_height", 56);
        return gestureBar() ? dimension("navigation_bar_height", 24) : buttonsHeight();
    }

    private int buttonsHeight() {
        // In gesture navigation the resources are the pill's; the buttons drawn here are three-button high.
        return mGestures ? dp(48) : dimension("navigation_bar_height", 48);
    }

    /** The back gesture's width at either edge (GestureNavigationSettingsObserver). */
    private int backGestureInset() {
        int inset = dimension("config_backGestureInset", 18);
        float scale = Settings.Secure.getFloat(mContext.getContentResolver(), "back_gesture_inset_scale_left", 1f);
        return Math.round(inset * scale);
    }

    private int dimension(String name, int fallbackDp) {
        Resources resources = mWindowContext.getResources();
        int id = resources.getIdentifier(name, "dimen", "android");
        return id != 0 ? resources.getDimensionPixelSize(id) : dp(fallbackDp);
    }

    private int dp(int value) {
        return Math.round(value * mWindowContext.getResources().getDisplayMetrics().density);
    }

    // ---- The window's own three buttons, while no host draws them ----

    private void back() {
        if (!Shell.back()) Log.w(NativeHome.TAG, "navigation bar: no SystemUI to go back with");
    }

    private void home() {
        try {
            mContext.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "navigation bar: " + e);
        }
    }

    private void recents() {
        if (!NativeHome.overview("toggle")) RecentsActivity.toggle(mContext);
    }

    /** Back, Home and Recents, centred, as SystemUI's bar draws them. */
    private final class Buttons extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private int mPressed = -1;

        Buttons(Context context) {
            super(context);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeJoin(Paint.Join.ROUND);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        /** The middle of button `index` (0 Back, 1 Home, 2 Recents) and its width. */
        private float centre(int index) {
            float spacing = Math.min(getWidth() / 3f, getHeight() * 2.5f);
            return getWidth() / 2f + (index - 1) * spacing;
        }

        private int button(float x) {
            float spacing = Math.min(getWidth() / 3f, getHeight() * 2.5f);
            for (int index = 0; index < 3; index++) {
                if (Math.abs(x - centre(index)) <= spacing / 2) return index;
            }
            return -1;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float size = getHeight() * 0.36f;
            float y = getHeight() / 2f;
            mPaint.setStrokeWidth(size * 0.14f);
            mPaint.setColor(mDark ? 0xff3c4043 : 0xffffffff);
            for (int index = 0; index < 3; index++) {
                mPaint.setAlpha(index == mPressed ? 0x80 : 0xff);
                float x = centre(index);
                mPath.reset();
                if (index == 0) {
                    if (mImeShown) {
                        // Back hides the keyboard: a chevron down.
                        mPath.moveTo(x - size / 2, y - size / 4);
                        mPath.lineTo(x, y + size / 4);
                        mPath.lineTo(x + size / 2, y - size / 4);
                    } else {
                        mPath.moveTo(x + size * 0.4f, y - size / 2);
                        mPath.lineTo(x - size * 0.45f, y);
                        mPath.lineTo(x + size * 0.4f, y + size / 2);
                        mPath.close();
                    }
                    canvas.drawPath(mPath, mPaint);
                } else if (index == 1) {
                    canvas.drawCircle(x, y, size / 2, mPaint);
                } else {
                    canvas.drawRoundRect(x - size * 0.42f, y - size * 0.42f, x + size * 0.42f, y + size * 0.42f,
                            size * 0.1f, size * 0.1f, mPaint);
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mPressed = button(event.getX());
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    int pressed = mPressed;
                    mPressed = -1;
                    invalidate();
                    if (pressed == button(event.getX())) {
                        if (pressed == 0) back();
                        else if (pressed == 1) home();
                        else if (pressed == 2) recents();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    mPressed = -1;
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }
    }
}

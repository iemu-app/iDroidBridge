// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import android.graphics.Insets;
import android.os.Bundle;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;

import java.util.function.BiConsumer;

/**
 * Where SystemUI's back gesture starts across the display, as the WebView's
 * window sees it, for the device (`webview.edges`): a touch that starts there
 * on the page goes to Android's touchscreen as well, and the WebView takes
 * that copy (Provider.onTouchEvent). The bands are the window's left and right
 * system gesture insets, as edges in the display's pixels, which SystemUI
 * gives only while it takes the back gesture (gesture navigation); a side
 * whose inset is a navigation bar's (a mandatory one: three-button navigation
 * along that side) has none. They go to the device when they change: as the
 * window attaches, lays out, or gains the focus (the navigation settings are
 * another application's).
 */
final class BackBands implements ViewTreeObserver.OnGlobalLayoutListener {
    private final View mView;
    private final BiConsumer<String, Bundle> mSend;
    private final int[] mWindow = new int[2];
    /** The bands last sent; -1 before any. */
    private int mLeft = -1;
    private int mRight = -1;

    /** `send` makes a call of the WebView to the relay. */
    BackBands(View view, BiConsumer<String, Bundle> send) {
        mView = view;
        mSend = send;
    }

    void attached() {
        mView.getViewTreeObserver().addOnGlobalLayoutListener(this);
        update();
    }

    void detached() {
        mView.getViewTreeObserver().removeOnGlobalLayoutListener(this);
    }

    /** A new host hears them again. */
    void resend() {
        mLeft = -1;
        mRight = -1;
        update();
    }

    @Override
    public void onGlobalLayout() {
        update();
    }

    void update() {
        WindowInsets insets = mView.getRootWindowInsets();
        if (insets == null) return;
        Insets gestures = insets.getInsets(WindowInsets.Type.systemGestures());
        Insets bars = insets.getInsets(WindowInsets.Type.mandatorySystemGestures());
        View root = mView.getRootView();
        root.getLocationOnScreen(mWindow);
        int left = gestures.left > 0 && bars.left == 0 ? mWindow[0] + gestures.left : 0;
        int right = gestures.right > 0 && bars.right == 0 ? mWindow[0] + root.getWidth() - gestures.right : 0;
        if (left == mLeft && right == mRight) return;
        mLeft = left;
        mRight = right;
        Bundle extras = new Bundle();
        extras.putInt("left", left);
        extras.putInt("right", Math.max(0, right));
        mSend.accept("edges", extras);
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;

/**
 * The home screen while the user is still locked and the home the person chose
 * cannot run before its storage is unlocked (iDroid's own launcher can, and
 * the system then starts it instead): the wallpaper shows until then and this
 * activity leaves once the user is unlocked and a real home is there. It
 * replaces Settings' FallbackHome, which started Settings at every boot only
 * for this; the host services process is running from the boot's start.
 */
public final class FallbackHomeActivity extends Activity {
    private static final long RETRY_MS = 500;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final BroadcastReceiver mUnlocked = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            maybeFinish();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        registerReceiver(mUnlocked, new IntentFilter(Intent.ACTION_USER_UNLOCKED), RECEIVER_EXPORTED);
        maybeFinish();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(mUnlocked);
        mHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void maybeFinish() {
        if (isFinishing() || !getSystemService(UserManager.class).isUserUnlocked()) return;
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = getPackageManager().resolveActivity(home, 0);
        if (info == null || info.activityInfo == null
                || getPackageName().equals(info.activityInfo.packageName)) {
            mHandler.postDelayed(this::maybeFinish, RETRY_MS);
            return;
        }
        getSystemService(PowerManager.class).userActivity(SystemClock.uptimeMillis(), false);
        finish();
    }
}

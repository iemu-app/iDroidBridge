// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.UserHandle;
import android.os.UserManager;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;

/**
 * The home screen: every launchable application of every profile in one
 * grid over the wallpaper, sorted by name, kept current through
 * LauncherApps. The icons load as the activity is created, so its first
 * frame already shows them. A long press offers the application's info and,
 * for one the person installed, its removal.
 *
 * It runs before the user is unlocked (direct boot), when LauncherApps
 * already lists every application. An application tapped before the unlock,
 * which follows within a second, opens once the user is unlocked.
 */
public final class HomeActivity extends Activity {
    private static final int CELL_DP = 88;
    private static final int ICON_DP = 56;

    private LauncherApps mLauncherApps;
    private GridView mGrid;
    private final Apps mApps = new Apps();
    private Entry mPending;
    private Rect mPendingBounds;
    private Bundle mPendingOptions;
    private boolean mWaitingForUnlock;
    private final BroadcastReceiver mUnlocked = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            stopWaitingForUnlock();
            reload();
            if (mPending != null) {
                start(mPending, mPendingBounds, mPendingOptions);
                mPending = null;
            }
        }
    };
    private final LauncherApps.Callback mChanges = new LauncherApps.Callback() {
        @Override
        public void onPackageRemoved(String packageName, UserHandle user) {
            reload();
        }

        @Override
        public void onPackageAdded(String packageName, UserHandle user) {
            reload();
        }

        @Override
        public void onPackageChanged(String packageName, UserHandle user) {
            reload();
        }

        @Override
        public void onPackagesAvailable(String[] packageNames, UserHandle user, boolean replacing) {
            reload();
        }

        @Override
        public void onPackagesUnavailable(String[] packageNames, UserHandle user, boolean replacing) {
            reload();
        }
    };

    private static final class Entry {
        final LauncherActivityInfo info;
        final CharSequence label;
        final Drawable icon;

        Entry(LauncherActivityInfo info, CharSequence label, Drawable icon) {
            this.info = info;
            this.label = label;
            this.icon = icon;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        mLauncherApps = getSystemService(LauncherApps.class);
        getWindow().setDecorFitsSystemWindows(false);
        mGrid = new GridView(this);
        mGrid.setAdapter(mApps);
        mGrid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        mGrid.setGravity(Gravity.CENTER);
        mGrid.setSelector(android.R.color.transparent);
        mGrid.setClipToPadding(false);
        mGrid.setVerticalSpacing(px(12));
        mGrid.setOnItemClickListener((parent, view, position, id) -> open(mApps.get(position), view));
        mGrid.setOnItemLongClickListener((parent, view, position, id) -> {
            menu(mApps.get(position), view);
            return true;
        });
        mGrid.setOnApplyWindowInsetsListener((view, insets) -> {
            Rect bars = insets.getInsets(WindowInsets.Type.systemBars()).toRect();
            view.setPadding(bars.left + px(8), bars.top + px(16), bars.right + px(8), bars.bottom + px(16));
            return insets;
        });
        setContentView(mGrid);
        columns(getResources().getConfiguration());
        UserManager users = getSystemService(UserManager.class);
        if (!users.isUserUnlocked()) {
            registerReceiver(mUnlocked, new IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    RECEIVER_EXPORTED);
            mWaitingForUnlock = true;
            // Unlocked while the receiver was being registered: nothing to wait for.
            if (users.isUserUnlocked()) stopWaitingForUnlock();
        }
        reload();
        mLauncherApps.registerCallback(mChanges);
    }

    @Override
    protected void onDestroy() {
        stopWaitingForUnlock();
        mLauncherApps.unregisterCallback(mChanges);
        super.onDestroy();
    }

    private void stopWaitingForUnlock() {
        if (mWaitingForUnlock) {
            unregisterReceiver(mUnlocked);
            mWaitingForUnlock = false;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        columns(configuration);
    }

    /** Home again while showing: back to the top of the grid. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        mGrid.smoothScrollToPosition(0);
    }

    /** The home screen has nothing to go back to. */
    @Override
    public void onBackPressed() {
    }

    private void columns(Configuration configuration) {
        mGrid.setNumColumns(Math.max(3, configuration.screenWidthDp / CELL_DP));
    }

    private void reload() {
        List<Entry> entries = new ArrayList<>();
        float density = getResources().getDisplayMetrics().density;
        int iconDensity = getResources().getDisplayMetrics().densityDpi;
        for (UserHandle user : getSystemService(UserManager.class).getUserProfiles()) {
            for (LauncherActivityInfo info : mLauncherApps.getActivityList(null, user)) {
                entries.add(new Entry(info, info.getLabel(), info.getBadgedIcon(iconDensity)));
            }
        }
        Collator collator = Collator.getInstance();
        entries.sort((a, b) -> collator.compare(a.label.toString(), b.label.toString()));
        mApps.set(entries);
    }

    private void open(Entry entry, View view) {
        int[] origin = new int[2];
        view.getLocationOnScreen(origin);
        Rect bounds = new Rect(origin[0], origin[1], origin[0] + view.getWidth(), origin[1] + view.getHeight());
        Bundle options = ActivityOptions.makeClipRevealAnimation(view, 0, 0, view.getWidth(), view.getHeight())
                .toBundle();
        if (mWaitingForUnlock) {
            mPending = entry;
            mPendingBounds = bounds;
            mPendingOptions = options;
            return;
        }
        start(entry, bounds, options);
    }

    private void start(Entry entry, Rect bounds, Bundle options) {
        mLauncherApps.startMainActivity(entry.info.getComponentName(), entry.info.getUser(), bounds, options);
    }

    private void menu(Entry entry, View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.app_info);
        boolean installed = (entry.info.getApplicationInfo().flags & ApplicationInfo.FLAG_SYSTEM) == 0;
        if (installed) menu.getMenu().add(0, 2, 1, R.string.uninstall);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                mLauncherApps.startAppDetailsActivity(entry.info.getComponentName(), entry.info.getUser(), null, null);
            } else {
                Intent delete = new Intent(Intent.ACTION_DELETE,
                        Uri.fromParts("package", entry.info.getComponentName().getPackageName(), null))
                        .putExtra(Intent.EXTRA_USER, entry.info.getUser());
                startActivity(delete);
            }
            return true;
        });
        menu.show();
    }

    private int px(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    private final class Apps extends BaseAdapter {
        private List<Entry> mEntries = new ArrayList<>();

        void set(List<Entry> entries) {
            mEntries = entries;
            notifyDataSetChanged();
        }

        Entry get(int position) {
            return mEntries.get(position);
        }

        @Override
        public int getCount() {
            return mEntries.size();
        }

        @Override
        public Object getItem(int position) {
            return mEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell = (LinearLayout) convertView;
            if (cell == null) {
                cell = new LinearLayout(HomeActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(0, px(4), 0, px(4));
                ImageView icon = new ImageView(HomeActivity.this);
                cell.addView(icon, new LinearLayout.LayoutParams(px(ICON_DP), px(ICON_DP)));
                TextView label = new TextView(HomeActivity.this);
                label.setTextColor(Color.WHITE);
                label.setShadowLayer(px(2), 0, px(1), 0xB0000000);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                label.setGravity(Gravity.CENTER_HORIZONTAL);
                label.setMaxLines(2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                labelParams.topMargin = px(4);
                cell.addView(label, labelParams);
            }
            Entry entry = mEntries.get(position);
            ((ImageView) cell.getChildAt(0)).setImageDrawable(entry.icon);
            TextView label = (TextView) cell.getChildAt(1);
            label.setText(entry.label);
            cell.setContentDescription(entry.label);
            return cell;
        }
    }
}

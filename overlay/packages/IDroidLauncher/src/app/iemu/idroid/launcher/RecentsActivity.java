// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The recent tasks, most recent first, for the navigation bar's Recents
 * button (RecentsService): a tap returns to a task, a long press removes it,
 * and Clear all removes every one. The Recents button again, Back, or
 * opening a task closes the list.
 */
public final class RecentsActivity extends Activity {
    private static final String TAG = "IDroidLauncher";
    private static final int MAX_TASKS = 32;
    private static RecentsActivity sShowing;

    private final Tasks mTasks = new Tasks();
    private TextView mEmpty;

    private static final class Task {
        final int id;
        final CharSequence label;
        final Drawable icon;

        Task(int id, CharSequence label, Drawable icon) {
            this.id = id;
            this.label = label;
            this.icon = icon;
        }
    }

    /** Shows the list, or closes it when it already shows. */
    static void toggle(android.content.Context context) {
        if (sShowing != null) {
            sShowing.finish();
            return;
        }
        show(context);
    }

    static void show(android.content.Context context) {
        if (sShowing != null) return;
        context.startActivity(new Intent(context, RecentsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
    }

    static void hide() {
        if (sShowing != null) sShowing.finish();
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Rect bars = insets.getInsets(WindowInsets.Type.systemBars()).toRect();
            view.setPadding(bars.left, bars.top + px(8), bars.right, bars.bottom + px(8));
            return insets;
        });
        ListView list = new ListView(this);
        list.setAdapter(mTasks);
        list.setDivider(null);
        list.setOnItemClickListener((parent, view, position, id) -> open(mTasks.get(position)));
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            remove(mTasks.get(position));
            return true;
        });
        mEmpty = new TextView(this);
        mEmpty.setText(R.string.recents_empty);
        mEmpty.setTextColor(Color.WHITE);
        mEmpty.setGravity(Gravity.CENTER);
        list.setEmptyView(mEmpty);
        root.addView(mEmpty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        Button clear = new Button(this);
        clear.setText(R.string.recents_clear);
        clear.setOnClickListener(view -> {
            try {
                ActivityTaskManager.getService().removeAllVisibleRecentTasks();
            } catch (RemoteException e) {
                Log.w(TAG, "clear: " + e);
            }
            finish();
        });
        LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearParams.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(clear, clearParams);
        root.setOnClickListener(view -> finish());
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        sShowing = this;
        load();
    }

    @Override
    protected void onPause() {
        if (sShowing == this) sShowing = null;
        super.onPause();
        // A list left behind would show stale tasks the next time.
        finish();
    }

    private void load() {
        List<Task> tasks = new ArrayList<>();
        PackageManager manager = getPackageManager();
        List<ActivityManager.RecentTaskInfo> recent = ActivityTaskManager.getInstance().getRecentTasks(
                MAX_TASKS, ActivityManager.RECENT_IGNORE_UNAVAILABLE, UserHandle.myUserId());
        for (ActivityManager.RecentTaskInfo info : recent) {
            ComponentName component = info.baseActivity != null ? info.baseActivity
                    : info.baseIntent != null ? info.baseIntent.getComponent() : null;
            if (component == null || getPackageName().equals(component.getPackageName())) continue;
            CharSequence label = info.taskDescription != null ? info.taskDescription.getLabel() : null;
            Drawable icon = null;
            try {
                if (label == null) label = manager.getActivityInfo(component, 0).loadLabel(manager);
                icon = manager.getActivityIcon(component);
            } catch (PackageManager.NameNotFoundException e) {
                if (label == null) label = component.getPackageName();
            }
            tasks.add(new Task(info.taskId, label, icon));
        }
        mTasks.set(tasks);
    }

    private void open(Task task) {
        try {
            ActivityTaskManager.getService().startActivityFromRecents(task.id, null);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "open task " + task.id + ": " + e);
        }
        finish();
    }

    private void remove(Task task) {
        try {
            ActivityTaskManager.getService().removeTask(task.id);
        } catch (RemoteException e) {
            Log.w(TAG, "remove task " + task.id + ": " + e);
        }
        load();
    }

    private int px(int dp) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics()));
    }

    private final class Tasks extends BaseAdapter {
        private List<Task> mList = new ArrayList<>();

        void set(List<Task> list) {
            mList = list;
            notifyDataSetChanged();
        }

        Task get(int position) {
            return mList.get(position);
        }

        @Override
        public int getCount() {
            return mList.size();
        }

        @Override
        public Object getItem(int position) {
            return mList.get(position);
        }

        @Override
        public long getItemId(int position) {
            return mList.get(position).id;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row = (LinearLayout) convertView;
            if (row == null) {
                row = new LinearLayout(RecentsActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(px(24), px(12), px(24), px(12));
                ImageView icon = new ImageView(RecentsActivity.this);
                row.addView(icon, new LinearLayout.LayoutParams(px(40), px(40)));
                TextView label = new TextView(RecentsActivity.this);
                label.setTextColor(Color.WHITE);
                label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                label.setSingleLine(true);
                LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                labelParams.leftMargin = px(16);
                row.addView(label, labelParams);
            }
            Task task = mList.get(position);
            ((ImageView) row.getChildAt(0)).setImageDrawable(task.icon);
            ((TextView) row.getChildAt(1)).setText(task.label);
            return row;
        }
    }
}

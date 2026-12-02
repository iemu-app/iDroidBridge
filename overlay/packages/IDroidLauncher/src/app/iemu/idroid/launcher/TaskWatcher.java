// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.RemoteException;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Android's recent tasks and the one in front, for the native launcher's
 * cards (`launcher.tasks`): a task stack listener asks for them again after
 * every change, and only a list or front task that differs from the last one
 * sent goes to the host. The host's commands act on a task of that list only.
 * Everything but start and stop runs on the handler's thread.
 */
final class TaskWatcher {
    /** Changes come in bursts (an application starting moves several activities). */
    private static final long SETTLE_MS = 50;

    interface Sink {
        /** Sends the message; false when no host takes it. */
        boolean send(JSONObject header);
    }

    private final Context mContext;
    private final Handler mHandler;
    private final Sink mSink;
    private final Runnable mRefresh = this::refresh;
    /** Activity labels by component, for tasks that name none of their own. */
    private final Map<ComponentName, String> mLabels = new HashMap<>();
    private volatile Set<Integer> mListed = Collections.emptySet();
    private String mLastSent;
    private boolean mRegistered;

    private final TaskStackListener mListener = new TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            changed();
        }

        @Override
        public void onRecentTaskListUpdated() {
            changed();
        }

        @Override
        public void onTaskRemoved(int taskId) {
            changed();
        }

        @Override
        public void onTaskDescriptionChanged(ActivityManager.RunningTaskInfo taskInfo) {
            changed();
        }
    };

    TaskWatcher(Context context, Handler handler, Sink sink) {
        mContext = context;
        mHandler = handler;
        mSink = sink;
    }

    void start() {
        mHandler.post(() -> {
            if (mRegistered) return;
            try {
                ActivityTaskManager.getService().registerTaskStackListener(mListener);
                mRegistered = true;
            } catch (RemoteException | RuntimeException e) {
                Log.w(NativeHome.TAG, "tasks: " + e);
            }
            mLastSent = null;
            refresh();
        });
    }

    void stop() {
        mHandler.post(() -> {
            mHandler.removeCallbacks(mRefresh);
            if (!mRegistered) return;
            try {
                ActivityTaskManager.getService().unregisterTaskStackListener(mListener);
            } catch (RemoteException | RuntimeException e) {
                Log.w(NativeHome.TAG, "tasks: " + e);
            }
            mRegistered = false;
            mListed = Collections.emptySet();
        });
    }

    /** A new host: it hears the list whether or not it changed. */
    void resend() {
        mHandler.post(() -> {
            mLastSent = null;
            refresh();
        });
    }

    /** Applications changed: their labels may have. */
    void packagesChanged() {
        mHandler.post(() -> {
            mLabels.clear();
            changed();
        });
    }

    private void changed() {
        mHandler.removeCallbacks(mRefresh);
        mHandler.postDelayed(mRefresh, SETTLE_MS);
    }

    private void refresh() {
        if (!mRegistered) return;
        List<RecentTasks.Entry> entries;
        Integer front = null;
        try {
            entries = RecentTasks.load(mContext);
            List<ActivityManager.RunningTaskInfo> running =
                    mContext.getSystemService(ActivityManager.class).getRunningTasks(1);
            if (!running.isEmpty()) front = running.get(0).taskId;
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "tasks: " + e);
            return;
        }
        Set<Integer> listed = new HashSet<>();
        JSONArray tasks = new JSONArray();
        try {
            for (RecentTasks.Entry entry : entries) {
                listed.add(entry.id);
                JSONObject task = new JSONObject().put("id", entry.id).put("label", label(entry)).put("user", entry.user);
                if (entry.component != null) task.put("component", entry.component.flattenToString());
                tasks.put(task);
            }
            mListed = listed;
            // HOME, or a task the list leaves out, in front: none of the cards is.
            JSONObject header = new JSONObject().put("t", "launcher.tasks").put("tasks", tasks)
                    .put("foreground", front != null && listed.contains(front) ? front : JSONObject.NULL);
            String text = header.toString();
            if (text.equals(mLastSent)) return;
            if (mSink.send(header)) mLastSent = text;
        } catch (JSONException e) {
            Log.w(NativeHome.TAG, "tasks: " + e);
        }
    }

    private String label(RecentTasks.Entry entry) {
        if (entry.label != null && entry.label.length() > 0) return entry.label.toString();
        if (entry.component == null) return "";
        String label = mLabels.get(entry.component);
        if (label == null) {
            PackageManager manager = mContext.getPackageManager();
            try {
                label = manager.getActivityInfo(entry.component, 0).loadLabel(manager).toString();
            } catch (PackageManager.NameNotFoundException e) {
                label = entry.component.getPackageName();
            }
            mLabels.put(entry.component, label);
        }
        return label;
    }

    /** The host's `launcher.task`: brings a listed task to the front, or removes it. */
    void command(int id, String action) {
        mHandler.post(() -> {
            if (!mListed.contains(id)) {
                Log.w(NativeHome.TAG, "launcher.task: task " + id + " is not one of the cards");
                return;
            }
            try {
                if ("front".equals(action)) {
                    ActivityTaskManager.getService().startActivityFromRecents(id, null);
                } else if ("remove".equals(action)) {
                    ActivityTaskManager.getService().removeTask(id);
                }
            } catch (RemoteException | RuntimeException e) {
                Log.w(NativeHome.TAG, "launcher.task " + action + " " + id + ": " + e);
            }
        });
    }
}

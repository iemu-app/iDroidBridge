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

import com.android.wm.shell.splitscreen.ISplitScreen;
import com.android.wm.shell.splitscreen.ISplitScreenListener;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Android's recent tasks and the one in front, for the native launcher's
 * cards (`launcher.tasks`): a task stack listener asks for them again after
 * every change, and only a list or front task that differs from the last one
 * sent goes to the host. The host's commands act on a task of that list only.
 * The two tasks WM Shell's split screen shows together are each other's
 * `split`, as its listener tells their stages. Everything but start and stop
 * runs on the handler's thread.
 */
final class TaskWatcher implements Shell.Listener {
    /** Changes come in bursts (an application starting moves several activities). */
    private static final long SETTLE_MS = 50;
    // WM Shell's split screen (SplitScreen.STAGE_TYPE_*, SplitScreenConstants).
    private static final int STAGE_MAIN = 0;
    private static final int STAGE_SIDE = 1;
    private static final int SPLIT_POSITION_TOP_OR_LEFT = 0;
    private static final int SNAP_TO_2_50_50 = 1;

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
    /** The split screen the listener is registered with; null without one. */
    private ISplitScreen mSplitScreen;
    /** The tasks in a split screen stage, by id, the one placed last at the end. */
    private final LinkedHashMap<Integer, Integer> mStages = new LinkedHashMap<>();

    private final ISplitScreenListener.Stub mSplitListener = new ISplitScreenListener.Stub() {
        @Override
        public void onStagePositionChanged(int stage, int position) {
        }

        @Override
        public void onTaskStageChanged(int taskId, int stage, boolean visible) {
            mHandler.post(() -> {
                mStages.remove(taskId);
                if (stage == STAGE_MAIN || stage == STAGE_SIDE) mStages.put(taskId, stage);
                changed();
            });
        }
    };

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
            Shell.addListener(this);
            listenToSplitScreen();
            mLastSent = null;
            refresh();
        });
    }

    void stop() {
        Shell.removeListener(this);
        mHandler.post(() -> {
            mHandler.removeCallbacks(mRefresh);
            if (!mRegistered) return;
            try {
                ActivityTaskManager.getService().unregisterTaskStackListener(mListener);
            } catch (RemoteException | RuntimeException e) {
                Log.w(NativeHome.TAG, "tasks: " + e);
            }
            if (mSplitScreen != null) {
                try {
                    mSplitScreen.unregisterSplitScreenListener(mSplitListener);
                } catch (RemoteException | RuntimeException e) {
                    Shell.failed("unregisterSplitScreenListener", e);
                }
                mSplitScreen = null;
            }
            mStages.clear();
            mRegistered = false;
            mListed = Collections.emptySet();
        });
    }

    /** SystemUI handed new interfaces: the split screen listener goes to the new one. */
    @Override
    public void shellChanged() {
        mHandler.post(this::listenToSplitScreen);
    }

    /** Handler thread: registers the listener with the split screen SystemUI handed last. */
    private void listenToSplitScreen() {
        ISplitScreen split = Shell.splitScreen();
        if (!mRegistered || split == mSplitScreen) return;
        // The old one went with the SystemUI that handed it; so did its stages.
        mSplitScreen = null;
        mStages.clear();
        if (split == null) return;
        try {
            split.registerSplitScreenListener(mSplitListener);
            mSplitScreen = split;
        } catch (RemoteException | RuntimeException e) {
            Shell.failed("registerSplitScreenListener", e);
        }
        changed();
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
        for (RecentTasks.Entry entry : entries) listed.add(entry.id);
        int[] pair = splitPair(listed);
        JSONArray tasks = new JSONArray();
        try {
            for (RecentTasks.Entry entry : entries) {
                JSONObject task = new JSONObject().put("id", entry.id).put("label", label(entry)).put("user", entry.user);
                if (entry.component != null) task.put("component", entry.component.flattenToString());
                if (pair != null && (entry.id == pair[0] || entry.id == pair[1])) {
                    task.put("split", entry.id == pair[0] ? pair[1] : pair[0]);
                }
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

    /**
     * The two listed tasks the split screen shows together: the one placed in
     * each stage last. Null while either stage has no listed task.
     */
    private int[] splitPair(Set<Integer> listed) {
        Integer main = null;
        Integer side = null;
        for (Map.Entry<Integer, Integer> stage : mStages.entrySet()) {
            if (!listed.contains(stage.getKey())) continue;
            if (stage.getValue() == STAGE_MAIN) main = stage.getKey();
            else side = stage.getKey();
        }
        return main != null && side != null ? new int[] {side, main} : null;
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

    /**
     * The host's `launcher.split`: WM Shell's split screen shows two listed
     * tasks, `first` on the left (or the top) and `second` beside it, at half
     * the screen each.
     */
    void split(int first, int second) {
        mHandler.post(() -> {
            if (first == second || !mListed.contains(first) || !mListed.contains(second)) {
                Log.w(NativeHome.TAG, "launcher.split: tasks " + first + " and " + second + " are not two of the cards");
                return;
            }
            ISplitScreen split = Shell.splitScreen();
            if (split == null) {
                Log.w(NativeHome.TAG, "launcher.split: SystemUI handed no split screen");
                return;
            }
            try {
                // The first task goes to the side stage at the position given, the second to the main one.
                split.startTasks(first, null, second, null, SPLIT_POSITION_TOP_OR_LEFT, SNAP_TO_2_50_50, null, null);
            } catch (RemoteException | RuntimeException e) {
                Shell.failed("startTasks", e);
            }
        });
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

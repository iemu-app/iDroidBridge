// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.PendingIntent;
import android.app.TaskStackListener;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;

import com.android.wm.shell.desktopmode.IDesktopTaskListener;
import com.android.wm.shell.desktopmode.api.IDesktopMode;
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource;
import com.android.wm.shell.shared.desktopmode.DesktopTaskToFrontReason;
import com.android.wm.shell.splitscreen.ISplitScreen;
import com.android.wm.shell.splitscreen.ISplitScreenListener;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashMap;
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
 * `split`, as its listener tells their stages. In PC mode each task says its
 * window too, and the host's commands go to WM Shell's desktop windows; a
 * task in front as PC mode begins becomes a desktop window, and every desktop
 * window fills the screen again as it ends. Everything but start and stop runs
 * on the handler's thread.
 */
final class TaskWatcher implements Shell.Listener {
    /** Changes come in bursts (an application starting moves several activities). */
    private static final long SETTLE_MS = 50;
    /** The running tasks read for the one in front: an app in Slide Over may come first. */
    private static final int FRONT_CANDIDATES = 4;
    // WM Shell's split screen (SplitScreen.STAGE_TYPE_*, SplitScreenConstants).
    private static final int STAGE_MAIN = 0;
    private static final int STAGE_SIDE = 1;
    static final int SPLIT_POSITION_TOP_OR_LEFT = 0;
    static final int SPLIT_POSITION_BOTTOM_OR_RIGHT = 1;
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
    private volatile Map<Integer, RecentTasks.Entry> mListed = Collections.emptyMap();
    private String mLastSent;
    private boolean mRegistered;
    /** The split screen the listener is registered with; null without one. */
    private ISplitScreen mSplitScreen;
    /** The tasks in a split screen stage, by id, the one placed last at the end. */
    private final LinkedHashMap<Integer, Integer> mStages = new LinkedHashMap<>();
    /** PC mode: the tasks are desktop windows. */
    private volatile boolean mDesktop;
    /** The desktop windows the listener is set on; null without one. */
    private IDesktopMode mDesktopMode;

    private final IDesktopTaskListener.Stub mDesktopListener = new IDesktopTaskListener.Stub() {
        @Override
        public void onTasksVisibilityChanged(int displayId, int visibleTasksCount) {
            mHandler.post(TaskWatcher.this::changed);
        }

        @Override
        public void onActiveDeskChanged(int displayId, int newActiveDesk, int oldActiveDesk) {
            mHandler.post(TaskWatcher.this::changed);
        }
    };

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

        @Override
        public void onTaskFocusChanged(int taskId, boolean focused) {
            // A touch moves the focus between Slide Over and the app under it, in place.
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
            listenToDesktop(null);
            mRegistered = false;
            mListed = Collections.emptyMap();
        });
    }

    /** SystemUI handed new interfaces: the listeners go to the new ones. */
    @Override
    public void shellChanged() {
        mHandler.post(() -> {
            listenToSplitScreen();
            if (mRegistered && mDesktop) listenToDesktop(Shell.desktopMode());
        });
    }

    /** Handler thread: the desktop listener is set on `desktop` alone (none for null). */
    private void listenToDesktop(IDesktopMode desktop) {
        if (desktop == mDesktopMode) return;
        if (mDesktopMode != null) {
            try {
                mDesktopMode.setTaskListener(null);
            } catch (RemoteException | RuntimeException e) {
                Shell.failed("setTaskListener", e);
            }
        }
        mDesktopMode = null;
        if (desktop == null) return;
        try {
            desktop.setTaskListener(mDesktopListener);
            mDesktopMode = desktop;
        } catch (RemoteException | RuntimeException e) {
            Shell.failed("setTaskListener", e);
        }
    }

    /**
     * PC mode begins (true) or ends: as it begins, the application in front
     * becomes a desktop window; as it ends, every desktop window fills the
     * screen again, the one in front last.
     */
    void setDesktop(boolean desktop) {
        mHandler.post(() -> {
            if (desktop == mDesktop) return;
            mDesktop = desktop;
            IDesktopMode shell = Shell.desktopMode();
            listenToDesktop(desktop && mRegistered ? shell : null);
            changed();
            if (shell == null) {
                Log.w(NativeHome.TAG, "desktop: SystemUI handed no desktop windows");
                return;
            }
            try {
                List<ActivityManager.RunningTaskInfo> running =
                        mContext.getSystemService(ActivityManager.class).getRunningTasks(1);
                RunningTaskFront front = RunningTaskFront.of(running, mContext.getPackageName());
                if (desktop) {
                    if (front != null && !front.freeform) {
                        shell.moveToDesktop(front.id, DesktopModeTransitionSource.TASKBAR, null, null);
                    }
                    return;
                }
                List<RecentTasks.Entry> entries = RecentTasks.load(mContext);
                for (int index = entries.size() - 1; index >= 0; index--) {
                    RecentTasks.Entry entry = entries.get(index);
                    if (entry.running && entry.freeform) {
                        shell.moveToFullscreen(entry.id, DesktopModeTransitionSource.TASKBAR, null);
                    }
                }
            } catch (RemoteException | RuntimeException e) {
                Shell.failed(desktop ? "moveToDesktop" : "moveToFullscreen", e);
            }
        });
    }

    /** The task in front, if it is an application's of the list's kind. */
    private static final class RunningTaskFront {
        final int id;
        final boolean freeform;

        private RunningTaskFront(int id, boolean freeform) {
            this.id = id;
            this.freeform = freeform;
        }

        static RunningTaskFront of(List<ActivityManager.RunningTaskInfo> running, String ownPackage) {
            if (running.isEmpty()) return null;
            ActivityManager.RunningTaskInfo info = running.get(0);
            if (info.getActivityType() != WindowConfiguration.ACTIVITY_TYPE_STANDARD) return null;
            ComponentName component = info.baseActivity;
            if (component != null && ownPackage.equals(component.getPackageName())) return null;
            return new RunningTaskFront(info.taskId,
                    info.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FREEFORM);
        }
    }

    /**
     * PC mode's launcher.open: the launcher activity opens in a desktop
     * window (as Launcher3's taskbar opens one); false when it cannot be,
     * for the caller to open it as ever.
     */
    boolean openInDesktop(ComponentName component, UserHandle user) {
        IDesktopMode shell = Shell.desktopMode();
        if (!mDesktop || shell == null) return false;
        mHandler.post(() -> {
            try {
                PendingIntent intent = mContext.getSystemService(LauncherApps.class)
                        .getMainActivityLaunchIntent(component, null, user);
                if (intent == null) {
                    Log.w(NativeHome.TAG, "desktop: no launch intent for " + component.flattenToShortString());
                    return;
                }
                shell.startLaunchIntentTransition(intent, ActivityOptions.makeBasic().toBundle(),
                        Display.DEFAULT_DISPLAY);
            } catch (RemoteException | RuntimeException e) {
                Shell.failed("startLaunchIntentTransition", e);
            }
        });
        return true;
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
        List<ActivityManager.RunningTaskInfo> running;
        try {
            entries = RecentTasks.load(mContext);
            running = mContext.getSystemService(ActivityManager.class).getRunningTasks(FRONT_CANDIDATES);
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "tasks: " + e);
            return;
        }
        Map<Integer, RecentTasks.Entry> byId = new HashMap<>();
        for (RecentTasks.Entry entry : entries) byId.put(entry.id, entry);
        // The focused task comes first. An app in Slide Over (one of WM Shell's bubbles: a
        // multi-window task the list leaves out) floats over the task in front.
        Integer front = null;
        for (ActivityManager.RunningTaskInfo info : running) {
            if (info.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW
                    && !byId.containsKey(info.taskId)) {
                continue;
            }
            front = info.taskId;
            break;
        }
        Set<Integer> listed = byId.keySet();
        int[] pair = splitPair(listed);
        JSONArray tasks = new JSONArray();
        try {
            for (RecentTasks.Entry entry : entries) {
                JSONObject task = new JSONObject().put("id", entry.id).put("label", label(entry)).put("user", entry.user);
                if (entry.component != null) task.put("component", entry.component.flattenToString());
                if (pair != null && (entry.id == pair[0] || entry.id == pair[1])) {
                    task.put("split", entry.id == pair[0] ? pair[1] : pair[0]);
                }
                if (mDesktop) {
                    task.put("running", entry.running).put("visible", entry.visible).put("freeform", entry.freeform);
                }
                tasks.put(task);
            }
            mListed = byId;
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
            if (first == second || !mListed.containsKey(first) || !mListed.containsKey(second)) {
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

    /**
     * The host's `launcher.split.open`: WM Shell's split screen shows a
     * launcher activity at `position` (SPLIT_POSITION_*), beside the
     * application in front, which takes the other side, or in place of the
     * application at that side of the split screen shown. Shell finds the
     * activity's task in the background, or starts one. Where it cannot be
     * (no split screen from SystemUI, PC mode, no application in front, no
     * launch intent), `fullScreen` opens it as launcher.open does.
     */
    void splitOpen(ComponentName component, UserHandle user, int position, Runnable fullScreen) {
        mHandler.post(() -> {
            ISplitScreen split = Shell.splitScreen();
            String refused;
            if (split == null) {
                refused = "SystemUI handed no split screen";
            } else if (mDesktop) {
                refused = "PC mode has desktop windows";
            } else if (!applicationInFront()) {
                refused = "no application is in front";
            } else {
                try {
                    PendingIntent intent = mContext.getSystemService(LauncherApps.class)
                            .getMainActivityLaunchIntent(component, null, user);
                    if (intent != null) {
                        split.startIntent(intent, user.getIdentifier(), null, position, null, null);
                        return;
                    }
                    refused = "no launch intent";
                } catch (RemoteException | RuntimeException e) {
                    Shell.failed("startIntent", e);
                    refused = e.toString();
                }
            }
            Log.w(NativeHome.TAG, "launcher.split.open " + component.flattenToShortString() + ": " + refused
                    + "; it opens full screen");
            fullScreen.run();
        });
    }

    /** Handler thread: whether an application's task is in front (not HOME, not this launcher's). */
    private boolean applicationInFront() {
        try {
            return RunningTaskFront.of(mContext.getSystemService(ActivityManager.class).getRunningTasks(1),
                    mContext.getPackageName()) != null;
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "tasks: " + e);
            return false;
        }
    }

    /**
     * The host's `launcher.task`: brings a listed task to the front, removes
     * it, or in PC mode minimizes its desktop window. In PC mode a desktop
     * window comes to the front restored, and another open task comes to the
     * front as one. Outside it `options` start the task (NativeHome.transition).
     */
    void command(int id, String action, Bundle options) {
        mHandler.post(() -> {
            RecentTasks.Entry entry = mListed.get(id);
            if (entry == null) {
                Log.w(NativeHome.TAG, "launcher.task: task " + id + " is not one of the cards");
                return;
            }
            IDesktopMode desktop = mDesktop ? Shell.desktopMode() : null;
            try {
                if ("front".equals(action)) {
                    if (desktop != null && entry.freeform) {
                        desktop.showDesktopApp(id, null, DesktopTaskToFrontReason.TASKBAR_TAP);
                    } else if (desktop != null && entry.running) {
                        desktop.moveToDesktop(id, DesktopModeTransitionSource.TASKBAR, null, null);
                    } else {
                        ActivityTaskManager.getService().startActivityFromRecents(id, options);
                    }
                } else if ("remove".equals(action)) {
                    ActivityTaskManager.getService().removeTask(id);
                } else if ("minimize".equals(action) && desktop != null && entry.freeform) {
                    desktop.minimizeDesktopApp(id);
                }
            } catch (RemoteException | RuntimeException e) {
                Log.w(NativeHome.TAG, "launcher.task " + action + " " + id + ": " + e);
            }
        });
    }
}

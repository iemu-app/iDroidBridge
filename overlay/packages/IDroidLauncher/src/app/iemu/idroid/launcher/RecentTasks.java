// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.os.UserHandle;

import java.util.ArrayList;
import java.util.List;

/**
 * The recent tasks the person can return to, most recent first, but the home
 * screen's own and the wallpaper WM Shell puts behind desktop windows:
 * Android's list (RecentsActivity) and the native launcher's cards
 * (TaskWatcher) show the same ones.
 */
final class RecentTasks {
    static final int MAX_TASKS = 32;
    /** WM Shell's DesktopWallpaperActivity, which SystemUI runs behind desktop windows. */
    private static final String DESKTOP_WALLPAPER = "com.android.wm.shell.desktopmode.DesktopWallpaperActivity";

    static final class Entry {
        final int id;
        /** What the task was started for (its base intent's), or its root activity; null without either. */
        final ComponentName component;
        final int user;
        /** The label the task gave itself (TaskDescription), null without one. */
        final CharSequence label;
        /** It has an activity (it is open), shows, and is a desktop window (freeform). */
        final boolean running;
        final boolean visible;
        final boolean freeform;

        Entry(int id, ComponentName component, int user, CharSequence label, boolean running, boolean visible,
                boolean freeform) {
            this.id = id;
            this.component = component;
            this.user = user;
            this.label = label;
            this.running = running;
            this.visible = visible;
            this.freeform = freeform;
        }
    }

    private RecentTasks() {}

    static List<Entry> load(Context context) {
        List<Entry> entries = new ArrayList<>();
        List<ActivityManager.RecentTaskInfo> recent = ActivityTaskManager.getInstance().getRecentTasks(
                MAX_TASKS, ActivityManager.RECENT_IGNORE_UNAVAILABLE, UserHandle.myUserId());
        for (ActivityManager.RecentTaskInfo info : recent) {
            ComponentName component = info.baseIntent != null && info.baseIntent.getComponent() != null
                    ? info.baseIntent.getComponent() : info.baseActivity;
            if (component != null && context.getPackageName().equals(component.getPackageName())) continue;
            if (component != null && DESKTOP_WALLPAPER.equals(component.getClassName())) continue;
            CharSequence label = info.taskDescription != null ? info.taskDescription.getLabel() : null;
            entries.add(new Entry(info.taskId, component, info.userId, label, info.isRunning, info.isVisible,
                    info.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_FREEFORM));
        }
        return entries;
    }
}

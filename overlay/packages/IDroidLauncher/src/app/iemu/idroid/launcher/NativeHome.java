// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.ActivityOptions;
import android.app.SearchManager;
import android.app.role.OnRoleHoldersChangedListener;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowInsets;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Set;
import java.util.function.Supplier;

/**
 * The home screen's side of the device's native launcher (host services
 * capability `launcher`, protocol/host-services.md): while it is Android's
 * running HOME it tells the host about its window (`launcher.home`), its
 * files (AppFiles, `launcher.files`), the recent tasks (TaskWatcher) and the
 * Recents button, and does what the host asks. Its window is the display-layer
 * region REGION, which the host fills with the native Home. On a large screen
 * the host draws the navigation bar (NavBar) in the mode it says
 * (`launcher.mode`), and hears what to draw (`launcher.bar`); in PC mode the
 * applications are WM Shell's desktop windows (TaskWatcher) and the bar is the
 * host's taskbar. In tablet mode, where the host asks (`launcher.slideover`),
 * it is WM Shell's bubble bar, whose panel is Slide Over (SlideOver).
 *
 * HomeActivity starts it, as Android starts the home screen; once HOME is
 * another application's, it tells the host (`launcher.role`) and stops
 * everything, and only what SystemUI binds for Recents (RecentsService) runs.
 * Its state lives on the main thread; the files and the tasks have threads of
 * their own.
 */
final class NativeHome implements HostRelay.Listener, NavBar.Listener {
    static final String TAG = "IDroidLauncher";
    /** The display-layer region of the home screen's window, below the WebViews' (0x10000 on). */
    static final int REGION = 0xC000;
    /** Settings.Secure.NAVIGATION_MODE, which SystemUI keeps: 0 three buttons, 1 two, 2 gestures. */
    private static final String NAVIGATION_MODE = "navigation_mode";
    private static final int NAVIGATION_GESTURES = 2;
    /** The longest web search query the host sends (`launcher.search`), in UTF-16 units. */
    private static final int MAX_QUERY = 1024;
    /** Applications change in bursts (an update removes and adds). */
    private static final long PACKAGES_SETTLE_MS = 300;

    /** Marks the HOME intent that brings the home screen in front of an application for the host's cards. */
    static final String EXTRA_CARDS = "app.iemu.idroid.launcher.extra.CARDS";

    /** The home screen's window, as HomeActivity shows it. */
    interface Home {
        /** Whether a host shows the native launcher: true, false, or null while no host has said. */
        void hostChanged(Boolean nativeLauncher);

        /** Dark status bar icons over the native Home, as the host asks. */
        void appearance(boolean darkIcons);

        /** The host's cards opened or closed over the home screen: Back closes them while they are open. */
        void cards(boolean shown);
    }

    private static volatile NativeHome sInstance;

    private final Context mContext;
    private final HostRelay mRelay;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Handler mFiles;
    private final AppFiles mAppFiles;
    private final TaskWatcher mTasks;
    private final SlideOver mSlideOver;
    private final LauncherApps mLauncherApps;
    private final RoleManager mRoles;

    private boolean mRunning;
    /** Whether the host shows the native launcher; null while no host has said. */
    private Boolean mNativeLauncher;
    private boolean mDarkIcons;
    private Home mHome;
    private boolean mResumed;
    private boolean mRegion;
    private String mNavigation = "buttons";
    private int mGestureInset;
    private String mLastHome;
    private boolean mWaitingForUnlock;
    /** A launcher.open, launcher.split.open or launcher.search the host sent before the user was unlocked. */
    private JSONObject mPendingOpen;
    /**
     * The host shows its cards (launcher.cards): the home screen is in front
     * under them, as Launcher3's is under its overview, so Android's Home and
     * Back close them.
     */
    private boolean mCards;
    /** The host's mode (`launcher.mode`): "phone", "tablet", "pc"; null while no host said. */
    private String mMode;
    private String mLastBar;
    /** The host asks for Slide Over (`launcher.slideover`), which tablet mode has. */
    private boolean mHostSlideOver;

    private final Runnable mReload = this::reload;

    private final LauncherApps.Callback mPackages = new LauncherApps.Callback() {
        @Override
        public void onPackageRemoved(String packageName, UserHandle user) {
            packagesChanged();
        }

        @Override
        public void onPackageAdded(String packageName, UserHandle user) {
            packagesChanged();
        }

        @Override
        public void onPackageChanged(String packageName, UserHandle user) {
            packagesChanged();
        }

        @Override
        public void onPackagesAvailable(String[] packageNames, UserHandle user, boolean replacing) {
            packagesChanged();
        }

        @Override
        public void onPackagesUnavailable(String[] packageNames, UserHandle user, boolean replacing) {
            packagesChanged();
        }
    };

    private final OnRoleHoldersChangedListener mRoleListener = (role, user) -> {
        if (RoleManager.ROLE_HOME.equals(role) && !homeIsLauncher()) release();
    };

    /** Labels follow the language. */
    private final BroadcastReceiver mLocale = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            packagesChanged();
        }
    };

    private final BroadcastReceiver mUnlocked = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            stopWaitingForUnlock();
            unlocked();
        }
    };

    private final ContentObserver mNavigationMode = new ContentObserver(mMain) {
        @Override
        public void onChange(boolean selfChange) {
            mNavigation = navigation();
            sendHome();
        }
    };

    static synchronized NativeHome get(Context context) {
        if (sInstance == null) sInstance = new NativeHome(context.getApplicationContext());
        return sInstance;
    }

    /**
     * The Recents button (RecentsService): true when the native launcher
     * shows the cards, false when Android's list should. Main thread.
     */
    static boolean overview(String action) {
        NativeHome home = sInstance;
        if (home == null || !home.mRunning || !Boolean.TRUE.equals(home.mNativeLauncher)) return false;
        try {
            return home.mRelay.send(new JSONObject().put("t", "launcher.overview").put("action", action), null);
        } catch (JSONException e) {
            return false;
        }
    }

    /** What the host draws the navigation bar for (NavBar): its mode, or null while no host draws it. */
    static String hostMode() {
        NativeHome home = sInstance;
        if (home == null || !home.mRunning || !Boolean.TRUE.equals(home.mNativeLauncher)) return null;
        return home.mMode;
    }

    private NativeHome(Context context) {
        mContext = context;
        mRelay = new HostRelay(context, this);
        HandlerThread files = new HandlerThread("launcher-files", Process.THREAD_PRIORITY_BACKGROUND);
        files.start();
        mFiles = new Handler(files.getLooper());
        HandlerThread tasks = new HandlerThread("launcher-tasks");
        tasks.start();
        Handler tasksHandler = new Handler(tasks.getLooper());
        mAppFiles = new AppFiles(context);
        mTasks = new TaskWatcher(context, tasksHandler, header -> mRelay.send(header, null));
        mSlideOver = new SlideOver(context, tasksHandler, header -> mRelay.send(header, null));
        mLauncherApps = context.getSystemService(LauncherApps.class);
        mRoles = context.getSystemService(RoleManager.class);
    }

    /** Android started the home screen: everything runs until HOME is another application's. */
    void start() {
        if (mRunning) return;
        mRunning = true;
        Log.i(TAG, "native launcher: started");
        mRelay.bind();
        mLauncherApps.registerCallback(mPackages, mMain);
        try {
            mRoles.addOnRoleHoldersChangedListenerAsUser(mContext.getMainExecutor(), mRoleListener,
                    Process.myUserHandle());
        } catch (SecurityException e) {
            // Without OBSERVE_ROLE_HOLDERS it runs on when HOME is another's; the home screen must not fail.
            Log.w(TAG, "native launcher: HOME changes go unheard: " + e);
        }
        mContext.registerReceiver(mLocale, new IntentFilter(Intent.ACTION_LOCALE_CHANGED), Context.RECEIVER_NOT_EXPORTED);
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(NAVIGATION_MODE), false, mNavigationMode);
        mNavigation = navigation();
        mTasks.start();
        mSlideOver.start();
        NavBar.setListener(this);
        UserManager users = mContext.getSystemService(UserManager.class);
        if (users.isUserUnlocked()) {
            unlocked();
        } else {
            mContext.registerReceiver(mUnlocked, new IntentFilter(Intent.ACTION_USER_UNLOCKED),
                    Context.RECEIVER_NOT_EXPORTED);
            mWaitingForUnlock = true;
            // Unlocked while the receiver was being registered.
            if (users.isUserUnlocked()) mUnlocked.onReceive(mContext, null);
        }
    }

    /** HOME is another application's: the host lets the native launcher go, and nothing here runs. */
    private void release() {
        if (!mRunning) return;
        Log.i(TAG, "native launcher: HOME is another application's, stopping");
        send("launcher.role", "home", false);
        mRunning = false;
        mRelay.unbind();
        mLauncherApps.unregisterCallback(mPackages);
        try {
            mRoles.removeOnRoleHoldersChangedListenerAsUser(mRoleListener, Process.myUserHandle());
        } catch (SecurityException e) {
            Log.w(TAG, "native launcher: " + e);
        }
        mContext.unregisterReceiver(mLocale);
        mContext.getContentResolver().unregisterContentObserver(mNavigationMode);
        stopWaitingForUnlock();
        mTasks.stop();
        mFiles.removeCallbacks(mReload);
        mPendingOpen = null;
        mLastHome = null;
        setCards(false);
        NavBar.setListener(null);
        mHostSlideOver = false;
        setMode(null);
        mSlideOver.stop();
    }

    private boolean homeIsLauncher() {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = mContext.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return info != null && info.activityInfo != null
                && mContext.getPackageName().equals(info.activityInfo.packageName);
    }

    private void stopWaitingForUnlock() {
        if (mWaitingForUnlock) {
            mContext.unregisterReceiver(mUnlocked);
            mWaitingForUnlock = false;
        }
    }

    /** The user's storage is there: the files, and what the host asked meanwhile. */
    private void unlocked() {
        mFiles.post(mReload);
        if (mPendingOpen != null) {
            JSONObject open = mPendingOpen;
            mPendingOpen = null;
            received(open, null);
        }
    }

    private void packagesChanged() {
        mTasks.packagesChanged();
        if (mWaitingForUnlock) return;
        mFiles.removeCallbacks(mReload);
        mFiles.postDelayed(mReload, PACKAGES_SETTLE_MS);
    }

    /** Files thread. */
    private void reload() {
        files(mAppFiles::reload);
    }

    /** Files thread: rewrites files and tells the host which; a failure costs the files, not the home screen. */
    private void files(Supplier<Set<String>> work) {
        try {
            announce(work.get());
        } catch (RuntimeException e) {
            Log.w(TAG, "files: " + e);
        }
    }

    /** Files thread: the host reads the files again. */
    private void announce(Set<String> changed) {
        if (changed.isEmpty()) return;
        try {
            mRelay.send(new JSONObject().put("t", "launcher.files").put("changed", new JSONArray(changed))
                    .put("generation", mAppFiles.generation()), null);
        } catch (JSONException e) {
            Log.w(TAG, "launcher.files: " + e);
        }
    }

    // ---- The home screen's window (HomeActivity), main thread ----

    void attach(Home home) {
        mHome = home;
        home.hostChanged(mNativeLauncher);
        home.appearance(mDarkIcons);
        home.cards(mCards);
    }

    private void setCards(boolean shown) {
        if (mCards == shown) return;
        mCards = shown;
        if (mHome != null) mHome.cards(shown);
    }

    /**
     * A HOME intent reached the home screen. Unless it is the one that brings
     * the home screen under the host's cards, it is Android's Home (the
     * button, the gesture's result, an application's intent): the cards
     * close, and over the home screen shown (`again`) the host goes back to
     * its first page.
     */
    void homeIntent(Intent intent, boolean again) {
        if (intent != null && intent.getBooleanExtra(EXTRA_CARDS, false)) return;
        if (!mCards && !again) return;
        setCards(false);
        overview("hide");
    }

    /** Back over the host's cards: they close and the task they opened over returns. */
    void back() {
        if (!mCards) return;
        setCards(false);
        overview("back");
    }

    void detach(Home home) {
        if (mHome != home) return;
        mHome = null;
        mResumed = false;
        mRegion = false;
        sendHome();
    }

    void resumed(Home home, boolean resumed) {
        if (mHome != home) return;
        mResumed = resumed;
        sendHome();
        // The App Library's suggestions follow the apps' use.
        if (resumed && !mWaitingForUnlock) mFiles.post(() -> files(mAppFiles::refreshUsage));
    }

    /** Whether the window shows the region (not Android's grid). */
    void region(Home home, boolean region) {
        if (mHome != home) return;
        mRegion = region;
        sendHome();
    }

    void insets(Home home, WindowInsets insets) {
        if (mHome != home) return;
        mGestureInset = insets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom;
        mNavigation = navigation();
        sendHome();
    }

    private String navigation() {
        int mode = Settings.Secure.getInt(mContext.getContentResolver(), NAVIGATION_MODE, -1);
        if (mode < 0) {
            int id = mContext.getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
            if (id != 0) mode = mContext.getResources().getInteger(id);
        }
        return mode == NAVIGATION_GESTURES ? "gestures" : "buttons";
    }

    private void sendHome() {
        if (!mRunning) return;
        try {
            JSONObject header = new JSONObject().put("t", "launcher.home").put("visible", mResumed && mRegion)
                    .put("region", REGION).put("nav", mNavigation).put("gestureInset", mGestureInset);
            String text = header.toString();
            if (text.equals(mLastHome)) return;
            if (mRelay.send(header, null)) mLastHome = text;
        } catch (JSONException e) {
            Log.w(TAG, "launcher.home: " + e);
        }
    }

    // ---- The navigation bar of a large screen (NavBar), main thread ----

    /**
     * The host's mode: the host draws the navigation bar while it says one.
     * PC mode begins and ends as a host says so; a host that goes leaves
     * the windows as they are.
     */
    private void setMode(String mode) {
        mMode = mode;
        mLastBar = null;
        if (mode != null) mTasks.setDesktop(mode.equals("pc"));
        NavBar bar = NavBar.current();
        if (bar != null) bar.setHostMode(hostMode());
        updateSlideOver();
    }

    @Override
    public void barChanged() {
        sendBar();
        mSlideOver.navigationChanged(navigationHeight());
    }

    /** The home screen is WM Shell's bubble bar while it runs and the host asks for Slide Over in tablet mode. */
    private void updateSlideOver() {
        mSlideOver.setWanted(mRunning && mHostSlideOver && "tablet".equals(mMode), navigationHeight());
    }

    /** The height of the navigation bar the host draws, in pixels; 0 while it does not show. */
    private static int navigationHeight() {
        NavBar bar = NavBar.current();
        return bar != null && bar.shown() ? bar.height() : 0;
    }

    private void sendBar() {
        NavBar bar = NavBar.current();
        if (!mRunning || bar == null) return;
        try {
            JSONObject header = new JSONObject().put("t", "launcher.bar").put("sw", bar.smallestWidthDp())
                    .put("kind", bar.kind()).put("shown", bar.shown()).put("height", bar.height())
                    .put("dark", bar.dark()).put("ime", bar.imeShown())
                    .put("split", bar.splitLeftRight() ? "leftright" : "topbottom");
            String text = header.toString();
            if (text.equals(mLastBar)) return;
            if (mRelay.send(header, null)) mLastBar = text;
        } catch (JSONException e) {
            Log.w(TAG, "launcher.bar: " + e);
        }
    }

    private void send(String type, String key, boolean value) {
        try {
            mRelay.send(new JSONObject().put("t", type).put(key, value), null);
        } catch (JSONException e) {
            Log.w(TAG, type + ": " + e);
        }
    }

    // ---- The host, through IDroidHost (HostRelay), main thread ----

    @Override
    public void hostChanged(boolean connected, boolean nativeLauncher) {
        if (!mRunning) return;
        // A host that went away leaves the window as it is; the next one decides.
        if (connected) mNativeLauncher = nativeLauncher;
        if (!connected) setCards(false);
        // The navigation bar is the window's own until the new host says its
        // mode; Slide Over waits for the new host to ask.
        mHostSlideOver = false;
        setMode(null);
        if (mHome != null) mHome.hostChanged(mNativeLauncher);
        if (connected && nativeLauncher) {
            Log.i(TAG, "native launcher: the host shows it");
            send("launcher.role", "home", true);
            mLastHome = null;
            sendHome();
            mTasks.resend();
            sendBar();
        }
    }

    @Override
    public void received(JSONObject header, byte[] body) {
        if (!mRunning) return;
        String type = header.optString("t", "");
        switch (type) {
            case "launcher.open":
            case "launcher.info":
                if (!mContext.getSystemService(UserManager.class).isUserUnlocked()) {
                    if (type.equals("launcher.open")) mPendingOpen = header;
                    return;
                }
                app(type, header.optString("component", ""), header.optInt("user", -1), transition(mContext, header));
                break;
            case "launcher.search":
                if (!mContext.getSystemService(UserManager.class).isUserUnlocked()) {
                    mPendingOpen = header;
                    return;
                }
                search(header.optString("query", ""));
                break;
            case "launcher.task":
                mTasks.command(header.optInt("id", -1), header.optString("action", ""), transition(mContext, header));
                break;
            case "launcher.split":
                mTasks.split(header.optInt("first", -1), header.optInt("second", -1));
                break;
            case "launcher.split.open":
                if (!mContext.getSystemService(UserManager.class).isUserUnlocked()) {
                    mPendingOpen = header;
                    return;
                }
                splitOpen(header);
                break;
            case "launcher.mode":
                setMode(header.optString("mode", null));
                break;
            case "launcher.back":
                if (!Shell.back()) Log.w(TAG, "launcher.back: no SystemUI to go back with");
                break;
            case "launcher.panel":
                Shell.panel(mContext, header.optString("panel", ""));
                break;
            case "launcher.slideover":
                mHostSlideOver = header.optBoolean("enabled", false);
                updateSlideOver();
                break;
            case "launcher.bubble":
                bubble(header);
                break;
            case "launcher.home.go":
                goHome(false, transition(mContext, header));
                break;
            case "launcher.cards":
                setCards(header.optBoolean("shown", false));
                // Home comes to the front under the cards; a home screen in
                // front stays, so a panel the host opens over it stays too.
                if (mCards && !mResumed) goHome(true, null);
                break;
            case "launcher.layout":
                mFiles.post(() -> files(() -> mAppFiles.writeLayout(body) ? Set.of(AppFiles.LAYOUT) : Set.of()));
                break;
            case "launcher.appearance":
                mDarkIcons = header.optBoolean("darkIcons", false);
                if (mHome != null) mHome.appearance(mDarkIcons);
                break;
            default:
                break;
        }
    }

    @Override
    public void badges(JSONObject counts) {
        if (!mRunning) return;
        mFiles.post(() -> files(() -> mAppFiles.badges(counts)));
    }

    /**
     * The start options of what the host asks with `animate` false
     * (`launcher.motion`): the host draws the motion, so WM Shell plays none
     * of its own (a custom task transition without resources is none). Null,
     * Android's own transition, otherwise.
     */
    static Bundle transition(Context context, JSONObject header) {
        if (header.optBoolean("animate", true)) return null;
        return ActivityOptions.makeCustomTaskAnimation(context, 0, 0, null, null, null).toBundle();
    }

    /** Opens an application, or its details, for a launcher activity of one of the user's profiles. */
    private void app(String type, String flattened, int user, Bundle options) {
        ComponentName component = ComponentName.unflattenFromString(flattened);
        UserHandle profile = launcherProfile(type, component, flattened, user);
        if (profile == null) return;
        try {
            if (type.equals("launcher.open")) {
                if (!mTasks.openInDesktop(component, profile)) {
                    mLauncherApps.startMainActivity(component, profile, null, options);
                }
            } else {
                mLauncherApps.startAppDetailsActivity(component, profile, null, null);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, type + " " + flattened + ": " + e);
        }
    }

    /**
     * The host's `launcher.split.open`: a launcher activity opens in WM
     * Shell's split screen at `position` ("first", the left or the top;
     * "second"), beside the application in front or in place of the one on
     * that side of the split screen shown (TaskWatcher); where it cannot, it
     * opens as launcher.open opens it.
     */
    private void splitOpen(JSONObject header) {
        String flattened = header.optString("component", "");
        int user = header.optInt("user", -1);
        ComponentName component = ComponentName.unflattenFromString(flattened);
        UserHandle profile = launcherProfile("launcher.split.open", component, flattened, user);
        if (profile == null) return;
        String position = header.optString("position", "");
        Runnable fullScreen = () -> mMain.post(() -> {
            if (mRunning) app("launcher.open", flattened, user, null);
        });
        if (position.equals("first")) {
            mTasks.splitOpen(component, profile, TaskWatcher.SPLIT_POSITION_TOP_OR_LEFT, fullScreen);
        } else if (position.equals("second")) {
            mTasks.splitOpen(component, profile, TaskWatcher.SPLIT_POSITION_BOTTOM_OR_RIGHT, fullScreen);
        } else {
            Log.w(TAG, "launcher.split.open: no side " + position + "; it opens full screen");
            fullScreen.run();
        }
    }

    /**
     * The profile of `user`, when `component` is a launcher activity of that
     * profile of the user's; null otherwise, which is logged.
     */
    private UserHandle launcherProfile(String type, ComponentName component, String flattened, int user) {
        UserHandle profile = null;
        for (UserHandle candidate : mContext.getSystemService(UserManager.class).getUserProfiles()) {
            if (candidate.getIdentifier() == user) profile = candidate;
        }
        if (component == null || profile == null) {
            Log.w(TAG, type + ": no application " + flattened + " of user " + user);
            return null;
        }
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component);
        LauncherActivityInfo info = mLauncherApps.resolveActivity(intent, profile);
        if (info == null) {
            Log.w(TAG, type + ": " + flattened + " is no launcher activity of user " + user);
            return null;
        }
        return profile;
    }

    /**
     * The host's `launcher.bubble`: a launcher activity opens in Slide Over
     * (open, once the user is unlocked), or a request acts on its bubbles.
     */
    private void bubble(JSONObject header) {
        String action = header.optString("action", "");
        String side = header.optString("side", null);
        if (!action.equals("open")) {
            mSlideOver.command(action, header.optString("key", null), side);
            return;
        }
        if (!mContext.getSystemService(UserManager.class).isUserUnlocked()) {
            Log.w(TAG, "launcher.bubble open: the user is locked");
            return;
        }
        String flattened = header.optString("component", "");
        ComponentName component = ComponentName.unflattenFromString(flattened);
        UserHandle profile = launcherProfile("launcher.bubble open", component, flattened, header.optInt("user", -1));
        if (profile != null) mSlideOver.open(component, profile, side);
    }

    /** A web search, which the application that takes ACTION_WEB_SEARCH performs. */
    private void search(String query) {
        String text = query.trim();
        if (text.isEmpty() || text.length() > MAX_QUERY) {
            Log.w(TAG, "launcher.search: no query of at most " + MAX_QUERY + " characters");
            return;
        }
        Intent search = new Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            mContext.startActivity(search);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "launcher.search: no application performs a web search");
        } catch (RuntimeException e) {
            Log.w(TAG, "launcher.search: " + e);
        }
    }

    private void goHome(boolean cards, Bundle options) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (cards) home.putExtra(EXTRA_CARDS, true);
        try {
            mContext.startActivity(home, options);
        } catch (RuntimeException e) {
            Log.w(TAG, "launcher.home.go: " + e);
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.AlarmClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The files the host reads for the native launcher, in the home screen's own
 * folder of the user's credential-encrypted storage
 * (/data/data/app.iemu.idroid.launcher/files/launcher, which the host reads
 * through the instance's data folder): apps.json, the launcher activities
 * with what the App Library sorts them by (their package's manifest
 * category, version code and install time, what its activities handle, and
 * its use over the last two weeks); icons/<sha-256 of the component>.png,
 * each one's icon; layout.json, Home as the host last asked for it (pages of
 * apps, folders and widgets; in version 3 at cells of a grid, with the dock
 * and the Today page). The host never writes there while the guest runs.
 * Each file is written under a temporary name, synced and renamed, and every
 * name is lowercase ASCII, which darwinfs keeps as it is on any host volume.
 * Runs on one thread, after the user is unlocked.
 */
final class AppFiles {
    static final String APPS = "apps";
    static final String ICONS = "icons";
    static final String LAYOUT = "layout";

    private static final int VERSION = 1;
    private static final int ICON_PIXELS = 192;
    private static final int MAX_LABEL = 256;
    private static final int MAX_READ = 1 << 20;
    static final int MAX_LAYOUT = 256 * 1024;
    private static final int MAX_LAYOUT_ENTRIES = 4000;
    /** The newest layout.json the host writes; versions 1 and 2 are still taken. */
    private static final int LAYOUT_VERSION = 3;
    private static final int MAX_LAYOUT_NAME = 256;
    private static final int MAX_SPAN = 12;
    private static final int MAX_DOCK = 12;
    /** How far back an app's use counts, and how often it is read again at most. */
    private static final long USAGE_WINDOW_MS = 14L * 24 * 3600 * 1000;
    private static final long USAGE_REFRESH_MS = 10L * 60 * 1000;
    /** The largest whole number the host reads exactly (a JSON double's). */
    private static final long MAX_EXACT = (1L << 53) - 1;

    /** ApplicationInfo.CATEGORY_* by value, as apps.json names them. */
    private static final String[] CATEGORIES = {
        "game", "audio", "video", "image", "social", "news", "maps", "productivity", "accessibility",
    };

    private static final class App {
        final ComponentName component;
        final String label;
        final int user;
        final String category;
        final long version;
        final long installed;

        App(ComponentName component, String label, int user, String category, long version, long installed) {
            this.component = component;
            this.label = label;
            this.user = user;
            this.category = category;
            this.version = version;
            this.installed = installed;
        }
    }

    /** What an app's activities (or its media browser service) handle, a tag for each. */
    private static final class Probe {
        final String tag;
        final Intent intent;
        final boolean service;

        Probe(String tag, Intent intent, boolean service) {
            this.tag = tag;
            this.intent = intent;
            this.service = service;
        }
    }

    private static Probe main(String tag, String category) {
        return new Probe(tag, new Intent(Intent.ACTION_MAIN).addCategory(category), false);
    }

    private static Probe view(String tag, String uri, String type) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        if (type == null) {
            intent.setData(Uri.parse(uri));
        } else {
            intent.setDataAndType(Uri.parse(uri), type);
        }
        return new Probe(tag, intent, false);
    }

    private static Probe action(String tag, String action, String uri) {
        Intent intent = new Intent(action);
        if (uri != null) intent.setData(Uri.parse(uri));
        return new Probe(tag, intent, false);
    }

    private static final Probe[] PROBES = {
        main("browser", Intent.CATEGORY_APP_BROWSER),
        new Probe("browser", new Intent(Intent.ACTION_VIEW, Uri.parse("http:")).addCategory(Intent.CATEGORY_BROWSABLE),
                false),
        view("maps", "geo:0,0", null),
        main("maps", Intent.CATEGORY_APP_MAPS),
        main("music", Intent.CATEGORY_APP_MUSIC),
        view("music", "content://media/external/audio/media/1", "audio/*"),
        new Probe("music", new Intent("android.media.browse.MediaBrowserService"), true),
        view("video", "content://media/external/video/media/1", "video/*"),
        action("camera", MediaStore.ACTION_IMAGE_CAPTURE, null),
        action("camera", MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA, null),
        main("gallery", Intent.CATEGORY_APP_GALLERY),
        main("mail", Intent.CATEGORY_APP_EMAIL),
        action("mail", Intent.ACTION_SENDTO, "mailto:"),
        main("messaging", Intent.CATEGORY_APP_MESSAGING),
        action("messaging", Intent.ACTION_SENDTO, "smsto:"),
        action("phone", Intent.ACTION_DIAL, "tel:"),
        main("contacts", Intent.CATEGORY_APP_CONTACTS),
        main("calendar", Intent.CATEGORY_APP_CALENDAR),
        main("calculator", Intent.CATEGORY_APP_CALCULATOR),
        main("files", Intent.CATEGORY_APP_FILES),
        main("store", Intent.CATEGORY_APP_MARKET),
        main("weather", Intent.CATEGORY_APP_WEATHER),
        main("fitness", Intent.CATEGORY_APP_FITNESS),
        action("settings", Settings.ACTION_SETTINGS, null),
        view("documents", "content://media/external/file/1", "application/pdf"),
        action("alarm", AlarmClock.ACTION_SET_ALARM, null),
    };

    private final Context mContext;
    private final LauncherApps mLauncherApps;
    private File mFolder;
    private File mIcons;
    /** The tag of each icon on disk, by component (flattened). */
    private Map<String, String> mIconTags;
    private long mGeneration;
    /** The apps as last read, null until the first reload. */
    private List<App> mApps;
    private JSONObject mBadges = new JSONObject();
    /** The "apps" list apps.json holds. */
    private String mWrittenApps;
    /** The tags of what each package handles, as the last reload found them. */
    private Map<String, Set<String>> mHandles = new HashMap<>();
    /** Each package's last use and minutes in the foreground, as last read, and when. */
    private Map<String, long[]> mUsage = new HashMap<>();
    private long mUsageRead = -1;

    AppFiles(Context context) {
        mContext = context;
        mLauncherApps = context.getSystemService(LauncherApps.class);
    }

    long generation() {
        return mGeneration;
    }

    /**
     * Lists the launcher activities of every profile again and rewrites the
     * icons and the list that changed; the kinds of files rewritten.
     */
    Set<String> reload() {
        Set<String> changed = new LinkedHashSet<>();
        if (!open()) return changed;
        String fingerprint = Build.FINGERPRINT;
        List<App> apps = new ArrayList<>();
        Map<String, LauncherActivityInfo> stale = new HashMap<>();
        Map<String, String> tags = new HashMap<>();
        for (UserHandle user : mContext.getSystemService(UserManager.class).getUserProfiles()) {
            for (LauncherActivityInfo info : mLauncherApps.getActivityList(null, user)) {
                String component = info.getComponentName().flattenToString();
                if (!tags.containsKey(component)) {
                    // One icon file serves the component in every profile.
                    String tag = iconTag(fingerprint, info);
                    tags.put(component, tag);
                    if (!tag.equals(mIconTags.get(component)) || !icon(component).isFile()) stale.put(component, info);
                }
                ApplicationInfo application = info.getApplicationInfo();
                String category = application.category >= 0 && application.category < CATEGORIES.length
                        ? CATEGORIES[application.category] : null;
                apps.add(new App(info.getComponentName(), label(info), user.getIdentifier(), category,
                        Math.max(0, Math.min(application.longVersionCode, MAX_EXACT)),
                        Math.max(0, info.getFirstInstallTime())));
            }
        }
        Collator collator = Collator.getInstance();
        apps.sort((a, b) -> {
            int order = collator.compare(a.label, b.label);
            if (order == 0) order = a.component.compareTo(b.component);
            return order != 0 ? order : Integer.compare(a.user, b.user);
        });
        for (Map.Entry<String, LauncherActivityInfo> entry : stale.entrySet()) {
            if (writeIcon(entry.getKey(), entry.getValue())) {
                mIconTags.put(entry.getKey(), tags.get(entry.getKey()));
                changed.add(ICONS);
            } else {
                mIconTags.remove(entry.getKey());
            }
        }
        if (removeOtherIcons(tags.keySet())) changed.add(ICONS);
        mApps = apps;
        mHandles = handles();
        readUsage();
        if (writeApps()) {
            changed.add(APPS);
        } else if (!changed.isEmpty()) {
            // An icon drawn again under the tag it had.
            mGeneration = nextGeneration();
        }
        return changed;
    }

    /**
     * Home was resumed: the apps' use is read again when it was read more
     * than USAGE_REFRESH_MS ago, and apps.json is rewritten if it changed.
     */
    Set<String> refreshUsage() {
        if (mApps == null || !open()) return Collections.emptySet();
        if (mUsageRead >= 0 && SystemClock.elapsedRealtime() - mUsageRead < USAGE_REFRESH_MS) {
            return Collections.emptySet();
        }
        readUsage();
        return writeApps() ? Collections.singleton(APPS) : Collections.emptySet();
    }

    /**
     * Each package's last use (to the minute) and minutes in the foreground
     * over the last USAGE_WINDOW_MS, from UsageStatsManager, for this user;
     * none without PACKAGE_USAGE_STATS.
     */
    private void readUsage() {
        mUsageRead = SystemClock.elapsedRealtime();
        Map<String, long[]> usage = new HashMap<>();
        try {
            UsageStatsManager stats = mContext.getSystemService(UsageStatsManager.class);
            long now = System.currentTimeMillis();
            Map<String, UsageStats> all = stats == null ? null
                    : stats.queryAndAggregateUsageStats(now - USAGE_WINDOW_MS, now);
            if (all != null) {
                for (Map.Entry<String, UsageStats> entry : all.entrySet()) {
                    UsageStats used = entry.getValue();
                    long last = Math.max(0, used.getLastTimeUsed()) / 60000 * 60000;
                    long minutes = Math.max(0, used.getTotalTimeInForeground()) / 60000;
                    if (last > 0 || minutes > 0) usage.put(entry.getKey(), new long[] {last, minutes});
                }
            }
        } catch (RuntimeException e) {
            Log.w(NativeHome.TAG, "files: the apps' use: " + e);
        }
        mUsage = usage;
    }

    /** The tags of what each package's activities handle (PROBES), for this user's packages. */
    private Map<String, Set<String>> handles() {
        Map<String, Set<String>> handles = new HashMap<>();
        PackageManager packages = mContext.getPackageManager();
        for (Probe probe : PROBES) {
            try {
                List<ResolveInfo> found = probe.service
                        ? packages.queryIntentServices(probe.intent, PackageManager.MATCH_ALL)
                        : packages.queryIntentActivities(probe.intent, PackageManager.MATCH_ALL);
                for (ResolveInfo info : found) {
                    String name = info.activityInfo != null ? info.activityInfo.packageName
                            : info.serviceInfo != null ? info.serviceInfo.packageName : null;
                    if (name != null) handles.computeIfAbsent(name, key -> new TreeSet<>()).add(probe.tag);
                }
            } catch (RuntimeException e) {
                Log.w(NativeHome.TAG, "files: what handles " + probe.tag + ": " + e);
            }
        }
        return handles;
    }

    /** The notification badge counts changed ({"user": {"package": count}}): the apps that show them. */
    Set<String> badges(JSONObject counts) {
        mBadges = counts;
        if (mApps == null || !open() || !writeApps()) return Collections.emptySet();
        return Collections.singleton(APPS);
    }

    /**
     * The host's new Home (`launcher.layout`): written as it came, once it is
     * a layout of at most 256 KiB, of version 1 ("items" and "hidden" list
     * apps by component and user), 2 ("pages" of apps, folders and widgets,
     * see checkPages, and "hidden") or 3 (see checkLayout3). False when the
     * host's file is refused.
     */
    boolean writeLayout(byte[] body) {
        if (!open()) return false;
        try {
            if (body == null || body.length > MAX_LAYOUT) throw new JSONException("no layout, or a layout over 256 KiB");
            JSONObject layout = new JSONObject(new String(body, StandardCharsets.UTF_8));
            Object version = layout.opt("version");
            if (!(version instanceof Number)) throw new JSONException("layout version " + version);
            double number = ((Number) version).doubleValue();
            if (number == 1) {
                checkEntries(layout, "items");
            } else if (number == 2) {
                checkPages(layout);
            } else if (number == LAYOUT_VERSION) {
                checkLayout3(layout);
            } else {
                throw new JSONException("layout version " + version);
            }
            checkEntries(layout, "hidden");
            write(new File(mFolder, "layout.json"), layout.toString().getBytes(StandardCharsets.UTF_8));
            mGeneration = nextGeneration();
            return true;
        } catch (JSONException | IOException e) {
            Log.w(NativeHome.TAG, "launcher.layout refused: " + e);
            return false;
        }
    }

    private static void checkEntries(JSONObject layout, String name) throws JSONException {
        Object value = layout.opt(name);
        if (value == null) return;
        checkApps(value, name);
    }

    /** A list of at most MAX_LAYOUT_ENTRIES apps; how many. */
    private static int checkApps(Object value, String name) throws JSONException {
        if (!(value instanceof JSONArray) || ((JSONArray) value).length() > MAX_LAYOUT_ENTRIES) {
            throw new JSONException(name + " is not a list of at most " + MAX_LAYOUT_ENTRIES);
        }
        JSONArray entries = (JSONArray) value;
        for (int i = 0; i < entries.length(); i++) {
            Object entry = entries.get(i);
            if (!(entry instanceof JSONObject)) throw new JSONException(name + "[" + i + "] is not an object");
            checkApp((JSONObject) entry, "component", name + "[" + i + "]");
        }
        return entries.length();
    }

    /** An app, or a widget's provider: a component (under `key`) and a user. */
    private static void checkApp(JSONObject entry, String key, String name) throws JSONException {
        Object component = entry.opt(key);
        if (!(component instanceof String) || ComponentName.unflattenFromString((String) component) == null) {
            throw new JSONException(name + " names no component");
        }
        if (integer(entry.opt("user"), 0, Integer.MAX_VALUE) < 0) throw new JSONException(name + " names no user");
    }

    /** A whole number from `min` to `max`, or -1. */
    private static long integer(Object value, long min, long max) {
        if (!(value instanceof Number)) return -1;
        double number = ((Number) value).doubleValue();
        return number >= min && number <= max && number == Math.rint(number) ? (long) number : -1;
    }

    /**
     * A version 2 layout's "pages": a list of pages, each a list of items
     * (see checkItem). Home holds at most MAX_LAYOUT_ENTRIES items, a
     * folder's apps counted.
     */
    private static void checkPages(JSONObject layout) throws JSONException {
        Set<String> ids = new HashSet<>();
        int entries = 0;
        JSONArray pages = list(layout.opt("pages"), "pages");
        for (int p = 0; p < pages.length(); p++) {
            JSONArray items = list(pages.get(p), "pages[" + p + "]");
            for (int i = 0; i < items.length(); i++) {
                String name = "pages[" + p + "][" + i + "]";
                if (!(items.get(i) instanceof JSONObject)) throw new JSONException(name + " is not an object");
                entries += checkItem(items.getJSONObject(i), name, ids);
                if (entries > MAX_LAYOUT_ENTRIES) throw new JSONException("more than " + MAX_LAYOUT_ENTRIES + " entries");
            }
        }
    }

    /**
     * A version 3 layout: "grid", two whole numbers from 1 to 12 (columns and
     * rows); "pages" as in version 2, each item with "at", the column and row
     * of its top left cell, where it fits the grid with its "span" (a
     * widget's) and covers no cell another item of its page covers; "dock", at
     * most MAX_DOCK apps and folders; "today", widgets. Ids are used once in
     * all of them, and they hold at most MAX_LAYOUT_ENTRIES items together, a
     * folder's apps counted.
     */
    private static void checkLayout3(JSONObject layout) throws JSONException {
        Object size = layout.opt("grid");
        if (!(size instanceof JSONArray) || ((JSONArray) size).length() != 2) throw new JSONException("no grid");
        int columns = (int) integer(((JSONArray) size).get(0), 1, MAX_SPAN);
        int rows = (int) integer(((JSONArray) size).get(1), 1, MAX_SPAN);
        if (columns < 0 || rows < 0) throw new JSONException("grid out of 1 to " + MAX_SPAN);
        Set<String> ids = new HashSet<>();
        int entries = 0;
        JSONArray pages = list(layout.opt("pages"), "pages");
        for (int p = 0; p < pages.length(); p++) {
            JSONArray items = list(pages.get(p), "pages[" + p + "]");
            boolean[] taken = new boolean[columns * rows];
            for (int i = 0; i < items.length(); i++) {
                String name = "pages[" + p + "][" + i + "]";
                if (!(items.get(i) instanceof JSONObject)) throw new JSONException(name + " is not an object");
                JSONObject item = items.getJSONObject(i);
                entries += checkItem(item, name, ids);
                Object at = item.opt("at");
                if (!(at instanceof JSONArray) || ((JSONArray) at).length() != 2) throw new JSONException(name + " is at no cell");
                long column = integer(((JSONArray) at).get(0), 0, MAX_SPAN);
                long row = integer(((JSONArray) at).get(1), 0, MAX_SPAN);
                long across = 1;
                long down = 1;
                if ("widget".equals(item.opt("type"))) {
                    JSONArray span = item.getJSONArray("span");
                    across = integer(span.get(0), 1, MAX_SPAN);
                    down = integer(span.get(1), 1, MAX_SPAN);
                }
                if (column < 0 || row < 0 || column + across > columns || row + down > rows) {
                    throw new JSONException(name + " does not fit the grid");
                }
                for (long y = row; y < row + down; y++) {
                    for (long x = column; x < column + across; x++) {
                        int cell = (int) (y * columns + x);
                        if (taken[cell]) throw new JSONException(name + " covers another item");
                        taken[cell] = true;
                    }
                }
                if (entries > MAX_LAYOUT_ENTRIES) throw new JSONException("more than " + MAX_LAYOUT_ENTRIES + " entries");
            }
        }
        JSONArray dock = list(layout.opt("dock"), "dock");
        if (dock.length() > MAX_DOCK) throw new JSONException("a dock of more than " + MAX_DOCK);
        for (int i = 0; i < dock.length(); i++) {
            String name = "dock[" + i + "]";
            if (!(dock.get(i) instanceof JSONObject)) throw new JSONException(name + " is not an object");
            JSONObject item = dock.getJSONObject(i);
            if ("widget".equals(item.opt("type"))) throw new JSONException(name + " is a widget");
            entries += checkItem(item, name, ids);
        }
        JSONArray today = list(layout.opt("today"), "today");
        for (int i = 0; i < today.length(); i++) {
            String name = "today[" + i + "]";
            if (!(today.get(i) instanceof JSONObject)) throw new JSONException(name + " is not an object");
            JSONObject item = today.getJSONObject(i);
            if (!"widget".equals(item.opt("type"))) throw new JSONException(name + " is no widget");
            entries += checkItem(item, name, ids);
        }
        if (entries > MAX_LAYOUT_ENTRIES) throw new JSONException("more than " + MAX_LAYOUT_ENTRIES + " entries");
    }

    /** A list of at most MAX_LAYOUT_ENTRIES; an absent one is empty. */
    private static JSONArray list(Object value, String name) throws JSONException {
        if (value == null) return new JSONArray();
        if (!(value instanceof JSONArray) || ((JSONArray) value).length() > MAX_LAYOUT_ENTRIES) {
            throw new JSONException(name + " is not a list of at most " + MAX_LAYOUT_ENTRIES);
        }
        return (JSONArray) value;
    }

    /**
     * An item, whose "type" is "app" (a component and a user), "folder" (an
     * "id", a "name" of at most 256 UTF-16 units, its "apps") or "widget" (an
     * "id", a "kind" of 1 to 64 of a-z 0-9 . _ -, a "span" of two whole
     * numbers from 1 to 12, and for an Android widget a "provider" component
     * and its user). Ids are 1 to 64 of A-Z a-z 0-9 _ -, each used once. The
     * entries it counts: one, and a folder's apps.
     */
    private static int checkItem(JSONObject item, String name, Set<String> ids) throws JSONException {
        Object type = item.opt("type");
        if ("app".equals(type)) {
            checkApp(item, "component", name);
            return 1;
        } else if ("folder".equals(type)) {
            checkId(item, name, ids);
            Object folder = item.opt("name");
            if (folder != null && (!(folder instanceof String) || ((String) folder).length() > MAX_LAYOUT_NAME)) {
                throw new JSONException(name + " has no name of at most " + MAX_LAYOUT_NAME);
            }
            return 1 + checkApps(item.opt("apps"), name + ".apps");
        } else if ("widget".equals(type)) {
            checkId(item, name, ids);
            Object kind = item.opt("kind");
            if (!(kind instanceof String) || !((String) kind).matches("[a-z0-9._-]{1,64}")) {
                throw new JSONException(name + " has no kind");
            }
            Object span = item.opt("span");
            if (!(span instanceof JSONArray) || ((JSONArray) span).length() != 2
                    || integer(((JSONArray) span).get(0), 1, MAX_SPAN) < 0
                    || integer(((JSONArray) span).get(1), 1, MAX_SPAN) < 0) {
                throw new JSONException(name + " has no span");
            }
            if (item.has("provider")) checkApp(item, "provider", name);
            return 1;
        }
        throw new JSONException(name + " is of no type");
    }

    private static void checkId(JSONObject item, String name, Set<String> ids) throws JSONException {
        Object id = item.opt("id");
        if (!(id instanceof String) || !((String) id).matches("[A-Za-z0-9_-]{1,64}") || !ids.add((String) id)) {
            throw new JSONException(name + " has no id of its own");
        }
    }

    /** The folders, and what the last apps.json says, once the user's storage is there. */
    private boolean open() {
        if (mFolder != null) return true;
        Context storage = mContext.createCredentialProtectedStorageContext();
        File folder = new File(storage.getFilesDir(), "launcher");
        File icons = new File(folder, "icons");
        if (!icons.isDirectory() && !icons.mkdirs()) {
            Log.w(NativeHome.TAG, "files: cannot make " + icons);
            return false;
        }
        mFolder = folder;
        mIcons = icons;
        mIconTags = new HashMap<>();
        // The icons on disk keep their tags across boots: unchanged ones are not drawn again.
        File apps = new File(folder, "apps.json");
        try {
            if (apps.isFile() && apps.length() <= MAX_READ) {
                JSONObject file = new JSONObject(new String(Files.readAllBytes(apps.toPath()), StandardCharsets.UTF_8));
                mGeneration = file.optLong("generation", 0);
                JSONArray list = file.getJSONArray("apps");
                for (int i = 0; i < list.length(); i++) {
                    JSONObject app = list.getJSONObject(i);
                    String tag = app.optString("icon", "");
                    if (!tag.isEmpty()) mIconTags.put(app.getString("component"), tag);
                }
                mWrittenApps = list.toString();
            }
        } catch (IOException | JSONException e) {
            Log.w(NativeHome.TAG, "files: " + apps + " is unreadable, writing it again: " + e);
            mIconTags.clear();
            mWrittenApps = null;
        }
        return true;
    }

    /** Rewrites apps.json when its list changed. */
    private boolean writeApps() {
        JSONArray list = new JSONArray();
        try {
            for (App app : mApps) {
                JSONObject users = mBadges.optJSONObject(Integer.toString(app.user));
                int badge = users == null ? 0 : Math.max(0, users.optInt(app.component.getPackageName(), 0));
                String tag = mIconTags.get(app.component.flattenToString());
                JSONObject entry = new JSONObject().put("component", app.component.flattenToString())
                        .put("label", app.label).put("user", app.user).put("badge", badge)
                        .put("icon", tag == null ? "" : tag).put("version", app.version)
                        .put("installed", app.installed);
                if (app.category != null) entry.put("category", app.category);
                Set<String> handles = mHandles.get(app.component.getPackageName());
                if (handles != null && !handles.isEmpty()) entry.put("handles", new JSONArray(handles));
                long[] usage = app.user == android.os.Process.myUserHandle().getIdentifier() ? mUsage.get(app.component.getPackageName()) : null;
                if (usage != null) entry.put("used", usage[0]).put("usage", usage[1]);
                list.put(entry);
            }
            String text = list.toString();
            if (text.equals(mWrittenApps)) return false;
            long generation = nextGeneration();
            JSONObject file = new JSONObject().put("version", VERSION).put("generation", generation).put("apps", list);
            write(new File(mFolder, "apps.json"), file.toString().getBytes(StandardCharsets.UTF_8));
            mGeneration = generation;
            mWrittenApps = text;
            return true;
        } catch (JSONException | IOException e) {
            Log.w(NativeHome.TAG, "files: apps.json: " + e);
            return false;
        }
    }

    /** Later than every generation before it, across boots too: the time, or one more. */
    private long nextGeneration() {
        return Math.max(mGeneration + 1, System.currentTimeMillis());
    }

    private File icon(String component) {
        return new File(mIcons, hex(component) + ".png");
    }

    private boolean writeIcon(String component, LauncherActivityInfo info) {
        try {
            Drawable drawable = info.getIcon(DisplayMetrics.DENSITY_XXXHIGH);
            if (drawable == null) return false;
            Bitmap bitmap = Bitmap.createBitmap(ICON_PIXELS, ICON_PIXELS, Bitmap.Config.ARGB_8888);
            drawable.setBounds(0, 0, ICON_PIXELS, ICON_PIXELS);
            drawable.draw(new Canvas(bitmap));
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
            bitmap.recycle();
            write(icon(component), png.toByteArray());
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(NativeHome.TAG, "files: the icon of " + component + ": " + e);
            return false;
        }
    }

    /** Deletes the icons of components no longer listed, and files a write left behind. */
    private boolean removeOtherIcons(Set<String> components) {
        Set<String> names = new HashSet<>();
        for (String component : components) names.add(hex(component) + ".png");
        File[] files = mIcons.listFiles();
        boolean removed = false;
        for (File file : files == null ? new File[0] : files) {
            if (names.contains(file.getName())) continue;
            if (file.delete() && file.getName().endsWith(".png")) removed = true;
        }
        if (removed) mIconTags.keySet().retainAll(components);
        return removed;
    }

    /**
     * What the icon is drawn from: the image (whose update redraws every
     * icon), the application's files, which every update of it moves, and the
     * activity's icon resource.
     */
    private static String iconTag(String fingerprint, LauncherActivityInfo info) {
        String source = fingerprint + "\n" + info.getApplicationInfo().sourceDir + "\n"
                + info.getActivityInfo().getIconResource() + "\n" + ICON_PIXELS;
        return hex(source).substring(0, 16);
    }

    private static String label(LauncherActivityInfo info) {
        CharSequence label = info.getLabel();
        String text = label == null ? info.getComponentName().getPackageName() : label.toString();
        return text.length() > MAX_LABEL ? text.substring(0, MAX_LABEL) : text;
    }

    /** The lowercase hex SHA-256 of the text's UTF-8. */
    static String hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(File file, byte[] bytes) throws IOException {
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(bytes);
            // The host reads the folder: the bytes reach it before the name does.
            out.getFD().sync();
        }
        if (!temporary.renameTo(file)) {
            temporary.delete();
            throw new IOException("cannot rename " + temporary + " to " + file.getName());
        }
    }
}

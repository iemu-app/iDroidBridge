// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.UserHandle;
import android.os.UserManager;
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

/**
 * The files the host reads for the native launcher, in the home screen's own
 * folder of the user's credential-encrypted storage
 * (/data/data/app.iemu.idroid.launcher/files/launcher, which the host reads
 * through the instance's data folder): apps.json, the launcher activities;
 * icons/<sha-256 of the component>.png, each one's icon; layout.json, Home as
 * the host last asked for it (pages of apps, folders and widgets). The host never writes there while the guest
 * runs. Each file is written under a temporary name, synced and renamed, and
 * every name is lowercase ASCII, which darwinfs keeps as it is on any host
 * volume. Runs on one thread, after the user is unlocked.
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
    /** The newest layout.json the host writes; version 1 is still taken. */
    private static final int LAYOUT_VERSION = 2;
    private static final int MAX_LAYOUT_NAME = 256;
    private static final int MAX_SPAN = 12;

    private static final class App {
        final ComponentName component;
        final String label;
        final int user;

        App(ComponentName component, String label, int user) {
            this.component = component;
            this.label = label;
            this.user = user;
        }
    }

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
                apps.add(new App(info.getComponentName(), label(info), user.getIdentifier()));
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
        if (writeApps()) {
            changed.add(APPS);
        } else if (!changed.isEmpty()) {
            // An icon drawn again under the tag it had.
            mGeneration = nextGeneration();
        }
        return changed;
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
     * apps by component and user) or 2 ("pages" of apps, folders and widgets,
     * see checkPages, and "hidden"). False when the host's file is refused.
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
            } else if (number == LAYOUT_VERSION) {
                checkPages(layout);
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
     * A version 2 layout's "pages": a list of pages, each a list of items,
     * whose "type" is "app" (a component and a user), "folder" (an "id", a
     * "name" of at most 256 UTF-16 units, its "apps") or "widget" (an "id", a
     * "kind" of 1 to 64 of a-z 0-9 . _ -, a "span" of two whole numbers from 1
     * to 12, and for an Android widget a "provider" component and its user).
     * Ids are 1 to 64 of A-Z a-z 0-9 _ -, each used once; Home holds at most
     * MAX_LAYOUT_ENTRIES items, a folder's apps counted.
     */
    private static void checkPages(JSONObject layout) throws JSONException {
        Object value = layout.opt("pages");
        if (value == null) return;
        if (!(value instanceof JSONArray) || ((JSONArray) value).length() > MAX_LAYOUT_ENTRIES) {
            throw new JSONException("pages is not a list of at most " + MAX_LAYOUT_ENTRIES);
        }
        JSONArray pages = (JSONArray) value;
        Set<String> ids = new HashSet<>();
        int entries = 0;
        for (int p = 0; p < pages.length(); p++) {
            if (!(pages.get(p) instanceof JSONArray)) throw new JSONException("pages[" + p + "] is not a list");
            JSONArray items = pages.getJSONArray(p);
            for (int i = 0; i < items.length(); i++) {
                String name = "pages[" + p + "][" + i + "]";
                if (!(items.get(i) instanceof JSONObject)) throw new JSONException(name + " is not an object");
                JSONObject item = items.getJSONObject(i);
                Object type = item.opt("type");
                entries++;
                if ("app".equals(type)) {
                    checkApp(item, "component", name);
                } else if ("folder".equals(type)) {
                    checkId(item, name, ids);
                    Object folder = item.opt("name");
                    if (folder != null && (!(folder instanceof String) || ((String) folder).length() > MAX_LAYOUT_NAME)) {
                        throw new JSONException(name + " has no name of at most " + MAX_LAYOUT_NAME);
                    }
                    entries += checkApps(item.opt("apps"), name + ".apps");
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
                } else {
                    throw new JSONException(name + " is of no type");
                }
                if (entries > MAX_LAYOUT_ENTRIES) throw new JSONException("more than " + MAX_LAYOUT_ENTRIES + " entries");
            }
        }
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
                list.put(new JSONObject().put("component", app.component.flattenToString()).put("label", app.label)
                        .put("user", app.user).put("badge", badge).put("icon", tag == null ? "" : tag));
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

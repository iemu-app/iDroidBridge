// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What the person shares from another application on the device: the host's
 * share extension lists the activities here that take shared text and files,
 * with the types each takes (`share.targets`, sent again when applications
 * change), and a share
 * arrives as pieces (`share.data`) and then `share.receive`, which starts the
 * chosen activity, or Android's own choice, with the text and the files
 * (IncomingProvider).
 */
final class ShareReceiver {
    private static final int ICON_PIXELS = 96;
    private static final long KEEP_MS = 24 * 60 * 60_000L;
    private static final String[] PROBES = {"*/*", "text/plain", "image/jpeg", "image/png", "video/mp4",
            "audio/mpeg", "application/pdf", "application/octet-stream"};

    private final Context mContext;
    private final HostLink mLink;
    private boolean mWatching;

    ShareReceiver(Context context, HostLink link) {
        mContext = context;
        mLink = link;
    }

    static File root(Context context) {
        return new File(context.getCacheDir(), "incoming");
    }

    /** The host connected: it hears the targets now and whenever applications change. */
    synchronized void hostConnected() {
        if (!mWatching) {
            mWatching = true;
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addDataScheme("package");
            mContext.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    sendTargets();
                }
            }, filter, Context.RECEIVER_NOT_EXPORTED);
        }
        sendTargets();
    }

    private void sendTargets() {
        new Thread(() -> {
            PackageManager manager = mContext.getPackageManager();
            Map<String, ResolveInfo> found = new LinkedHashMap<>();
            // The types each activity's filters take, for one item and for
            // several, so that the host offers it only what it takes. Each
            // probe resolves to the filter that matches it, and "*/*" to one
            // of every activity's filters.
            Map<String, Set<String>> single = new HashMap<>();
            Map<String, Set<String>> multiple = new HashMap<>();
            for (String action : new String[] {Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE}) {
                Map<String, Set<String>> taken = Intent.ACTION_SEND.equals(action) ? single : multiple;
                for (String type : PROBES) {
                    Intent send = new Intent(action).setType(type);
                    for (ResolveInfo info : manager.queryIntentActivities(send,
                            PackageManager.MATCH_DEFAULT_ONLY | PackageManager.GET_RESOLVED_FILTER)) {
                        if (mContext.getPackageName().equals(info.activityInfo.packageName)) continue;
                        String component = new ComponentName(info.activityInfo.packageName, info.activityInfo.name)
                                .flattenToShortString();
                        found.putIfAbsent(component, info);
                        Set<String> types = taken.computeIfAbsent(component, key -> new TreeSet<>());
                        if (info.filter == null) continue;
                        for (int i = 0; i < info.filter.countDataTypes(); i++) {
                            String pattern = info.filter.getDataType(i);
                            // A filter keeps "image/*" as "image" and "*/*" as "*".
                            types.add(pattern.indexOf('/') < 0 ? pattern + "/*" : pattern);
                        }
                    }
                }
            }
            try {
                JSONArray targets = new JSONArray();
                ByteArrayOutputStream icons = new ByteArrayOutputStream();
                List<Map.Entry<String, ResolveInfo>> entries = new ArrayList<>(found.entrySet());
                entries.sort((a, b) -> a.getValue().loadLabel(manager).toString()
                        .compareToIgnoreCase(b.getValue().loadLabel(manager).toString()));
                for (Map.Entry<String, ResolveInfo> entry : entries) {
                    byte[] icon = png(entry.getValue().loadIcon(manager));
                    targets.put(new JSONObject().put("component", entry.getKey())
                            .put("label", entry.getValue().loadLabel(manager).toString()).put("icon", icon.length)
                            .put("types", new JSONArray(single.getOrDefault(entry.getKey(), Set.of())))
                            .put("multipleTypes", new JSONArray(multiple.getOrDefault(entry.getKey(), Set.of()))));
                    icons.write(icon);
                }
                mLink.send(Frame.header("share.targets").put("targets", targets), icons.toByteArray());
            } catch (JSONException | IOException e) {
                Log.w(HostLink.TAG, "share.targets: " + e);
            }
        }, "idroid-host-share-targets").start();
    }

    private static byte[] png(Drawable drawable) {
        Bitmap bitmap = Bitmap.createBitmap(ICON_PIXELS, ICON_PIXELS, Bitmap.Config.ARGB_8888);
        drawable.setBounds(0, 0, ICON_PIXELS, ICON_PIXELS);
        drawable.draw(new Canvas(bitmap));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        return out.toByteArray();
    }

    void data(Frame frame) {
        File part = new File(root(mContext), frame.header.optInt("id") + ".part");
        part.getParentFile().mkdirs();
        try (RandomAccessFile out = new RandomAccessFile(part, "rw")) {
            out.seek(frame.header.optLong("offset"));
            out.write(frame.body);
        } catch (IOException e) {
            Log.w(HostLink.TAG, "share.data: " + e);
        }
    }

    void receive(Frame frame) {
        File root = root(mContext);
        prune(root);
        int id = frame.header.optInt("id");
        File part = new File(root, id + ".part");
        File directory = new File(root, Integer.toString(id));
        directory.mkdirs();
        ArrayList<Uri> uris = new ArrayList<>();
        List<String> types = new ArrayList<>();
        JSONArray files = frame.header.optJSONArray("files");
        try (InputStream in = part.exists() ? new FileInputStream(part) : InputStream.nullInputStream()) {
            for (int i = 0; files != null && i < files.length(); i++) {
                JSONObject file = files.getJSONObject(i);
                String name = IncomingProvider.safeName(file.optString("name"));
                File target = new File(directory, name);
                copy(in, target, file.optLong("size"));
                uris.add(IncomingProvider.uri(id, name));
                types.add(file.optString("mime", "application/octet-stream"));
            }
        } catch (IOException | JSONException e) {
            Log.w(HostLink.TAG, "share.receive: " + e);
            return;
        } finally {
            part.delete();
        }
        Intent send = new Intent(uris.size() > 1 ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
        String text = frame.header.optString("text", null);
        if (text != null) send.putExtra(Intent.EXTRA_TEXT, text);
        String subject = frame.header.optString("subject", null);
        if (subject != null) send.putExtra(Intent.EXTRA_SUBJECT, subject);
        if (uris.isEmpty()) {
            send.setType("text/plain");
        } else {
            send.setType(commonType(types));
            if (uris.size() == 1) send.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            ClipData clip = ClipData.newRawUri(null, uris.get(0));
            for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
            send.setClipData(clip);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        String target = frame.header.optString("target", null);
        if (target != null) {
            ComponentName component = ComponentName.unflattenFromString(target);
            if (component != null) send.setComponent(component);
        }
        send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            mContext.startActivity(send);
        } catch (RuntimeException e) {
            Log.w(HostLink.TAG, "share.receive: " + e);
        }
    }

    private static void copy(InputStream in, File target, long size) throws IOException {
        byte[] buffer = new byte[1 << 16];
        try (OutputStream out = new FileOutputStream(target)) {
            for (long left = size; left > 0; ) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read <= 0) throw new IOException("the share ended early");
                out.write(buffer, 0, read);
                left -= read;
            }
        }
    }

    /** The type that covers every file: theirs when they agree, the family's, or any. */
    private static String commonType(List<String> types) {
        String first = types.get(0);
        if (types.stream().allMatch(first::equals)) return first;
        String family = first.substring(0, Math.max(0, first.indexOf('/')));
        return types.stream().allMatch(type -> type.startsWith(family + "/")) ? family + "/*" : "*/*";
    }

    /** Shares older than a day are gone: the application had its time to read them. */
    private static void prune(File root) {
        File[] entries = root.listFiles();
        if (entries == null) return;
        long now = System.currentTimeMillis();
        for (File entry : entries) {
            if (now - entry.lastModified() < KEEP_MS) continue;
            File[] children = entry.listFiles();
            if (children != null) for (File child : children) child.delete();
            entry.delete();
        }
    }
}

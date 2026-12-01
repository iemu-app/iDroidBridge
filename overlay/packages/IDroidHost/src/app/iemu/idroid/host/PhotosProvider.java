// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.CloudMediaProvider;
import android.provider.CloudMediaProviderContract;
import android.provider.CloudMediaProviderContract.MediaCollectionInfo;
import android.provider.CloudMediaProviderContract.MediaColumns;
import android.provider.DeviceConfig;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * The device's photo library as the cloud media provider of Android's photo
 * picker. Metadata and thumbnails come from the host as the picker syncs and
 * scrolls; a full file only when the person picks it, pulled from the host
 * in pieces into this application's cache.
 */
public final class PhotosProvider extends CloudMediaProvider {
    static final String AUTHORITY = "app.iemu.idroid.host.photos";
    private static final String UNAVAILABLE = "unavailable";
    private static final String NAMESPACE = "mediaprovider";
    private static final String ALLOWLIST = "allowed_cloud_providers";
    private static boolean sHoldingAllowlist;
    /** The host may first ask the person for access, so a reply can take a while. */
    private static final long TIMEOUT_MS = 120_000;
    private static final int PIECE = 1 << 20;
    private static final long CACHE_BYTES = 1L << 30;

    private static final String[] MEDIA_COLUMNS = {
        MediaColumns.ID, MediaColumns.DATE_TAKEN_MILLIS, MediaColumns.SYNC_GENERATION,
        MediaColumns.MIME_TYPE, MediaColumns.STANDARD_MIME_TYPE_EXTENSION, MediaColumns.SIZE_BYTES,
        MediaColumns.MEDIA_STORE_URI, MediaColumns.DURATION_MILLIS, MediaColumns.IS_FAVORITE,
        MediaColumns.WIDTH, MediaColumns.HEIGHT, MediaColumns.ORIENTATION,
    };

    @Override
    public boolean onCreate() {
        return true;
    }

    private HostLink link() {
        return HostLink.get(getContext());
    }

    /**
     * Others write the allowlist too: LineageOS's SimpleDeviceConfig puts
     * Google Photos there at every boot, at a moment of its own, and a device
     * configuration reset (RescueParty) restores a default. Once the host has
     * offered its library, any such write is answered with this provider.
     */
    private static synchronized void holdAllowlist(Context context) {
        if (sHoldingAllowlist) return;
        sHoldingAllowlist = true;
        DeviceConfig.addOnPropertiesChangedListener(NAMESPACE, context.getMainExecutor(), properties -> {
            if (properties.getKeyset().contains(ALLOWLIST)
                    && !context.getPackageName().equals(properties.getString(ALLOWLIST, ""))) {
                libraryChanged(context);
            }
        });
    }

    /**
     * Lets MediaProvider take this provider (its allowlist is device
     * configuration) and tells it the library may have changed. Allowing the
     * provider makes MediaProvider sync it, and a change event before that
     * finds no collection and fails, so the event goes only to a provider
     * already allowed. The allowlist is written as the default too, which a
     * reset of device configuration returns to.
     */
    static void libraryChanged(Context context) {
        holdAllowlist(context.getApplicationContext());
        new Thread(() -> {
            try {
                String allowed = DeviceConfig.getString(NAMESPACE, ALLOWLIST, "");
                if (!context.getPackageName().equals(allowed)) {
                    DeviceConfig.setProperty(NAMESPACE, ALLOWLIST, context.getPackageName(), true);
                    return;
                }
                Frame info = HostLink.get(context).request(Frame.header("photos.info"), null, TIMEOUT_MS);
                MediaStore.notifyCloudMediaChangedEvent(context.getContentResolver(), AUTHORITY,
                        collection(info.header.optString("collection", UNAVAILABLE)));
            } catch (IOException | RuntimeException e) {
                Log.w(HostLink.TAG, "photo library change: " + e);
            }
        }, "idroid-host-photos").start();
    }

    @Override
    public Bundle onGetMediaCollectionInfo(Bundle extras) {
        Bundle info = new Bundle();
        String collection = UNAVAILABLE;
        long generation = 0;
        try {
            Frame reply = link().request(Frame.header("photos.info"), null, TIMEOUT_MS);
            collection = collection(reply.header.getString("collection"));
            generation = reply.header.getLong("generation");
        } catch (IOException | JSONException e) {
            Log.w(HostLink.TAG, "photos.info: " + e);
        }
        info.putString(MediaCollectionInfo.MEDIA_COLLECTION_ID, collection);
        info.putLong(MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION, generation);
        info.putString(MediaCollectionInfo.ACCOUNT_NAME, getContext().getString(R.string.photos_account));
        return info;
    }

    @Override
    public Cursor onQueryMedia(Bundle extras) {
        MatrixCursor cursor = new MatrixCursor(MEDIA_COLUMNS);
        Bundle out = new Bundle();
        String collection = UNAVAILABLE;
        // Albums are the picker's own; this provider offers the library alone.
        if (!extras.containsKey(CloudMediaProviderContract.EXTRA_ALBUM_ID)) {
            try {
                JSONObject header = Frame.header("photos.media")
                        .put("since", extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0))
                        .put("size", extras.getInt(CloudMediaProviderContract.EXTRA_PAGE_SIZE, 1000));
                String page = extras.getString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN);
                if (page != null) header.put("page", page);
                Frame reply = link().request(header, null, TIMEOUT_MS);
                collection = collection(reply.header.getString("collection"));
                JSONArray items = reply.header.optJSONArray("items");
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    cursor.addRow(new Object[] {
                        mediaId(item.getString("id")), item.optLong("taken"), item.optLong("gen"),
                        item.optString("mime", "image/jpeg"),
                        MediaColumns.STANDARD_MIME_TYPE_EXTENSION_NONE, item.optLong("bytes", 0),
                        null, item.optLong("ms", 0), item.optBoolean("fav") ? 1 : 0,
                        item.optInt("w"), item.optInt("h"), 0,
                    });
                }
                String next = reply.header.optString("next", "");
                if (!next.isEmpty()) out.putString(CloudMediaProviderContract.EXTRA_PAGE_TOKEN, next);
                out.putStringArrayList(ContentResolver.EXTRA_HONORED_ARGS, new ArrayList<>(Arrays.asList(
                        CloudMediaProviderContract.EXTRA_SYNC_GENERATION,
                        CloudMediaProviderContract.EXTRA_PAGE_TOKEN,
                        CloudMediaProviderContract.EXTRA_PAGE_SIZE)));
            } catch (IOException | JSONException e) {
                Log.w(HostLink.TAG, "photos.media: " + e);
            }
        }
        out.putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collection);
        cursor.setExtras(out);
        return cursor;
    }

    @Override
    public Cursor onQueryDeletedMedia(Bundle extras) {
        MatrixCursor cursor = new MatrixCursor(new String[] {MediaColumns.ID});
        Bundle out = new Bundle();
        String collection = UNAVAILABLE;
        try {
            Frame reply = link().request(Frame.header("photos.deleted")
                    .put("since", extras.getLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, 0)),
                    null, TIMEOUT_MS);
            collection = collection(reply.header.getString("collection"));
            JSONArray ids = reply.header.optJSONArray("ids");
            for (int i = 0; ids != null && i < ids.length(); i++) cursor.addRow(new Object[] {mediaId(ids.getString(i))});
            out.putStringArrayList(ContentResolver.EXTRA_HONORED_ARGS, new ArrayList<>(Arrays.asList(
                    CloudMediaProviderContract.EXTRA_SYNC_GENERATION)));
        } catch (IOException | JSONException e) {
            Log.w(HostLink.TAG, "photos.deleted: " + e);
        }
        out.putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, collection);
        cursor.setExtras(out);
        return cursor;
    }

    @Override
    public AssetFileDescriptor onOpenPreview(String mediaId, Point size, Bundle extras,
            CancellationSignal signal) throws FileNotFoundException {
        boolean thumbnail = extras != null
                && extras.getBoolean(CloudMediaProviderContract.EXTRA_PREVIEW_THUMBNAIL, false);
        Frame reply;
        try {
            reply = link().request(Frame.header("photos.preview").put("id", hostId(mediaId))
                    .put("w", Math.max(1, size.x)).put("h", Math.max(1, size.y))
                    .put("thumb", thumbnail), null, TIMEOUT_MS);
        } catch (IOException | JSONException e) {
            throw new FileNotFoundException("preview of " + mediaId + ": " + e.getMessage());
        }
        if (reply.header.optBoolean("video")) {
            ParcelFileDescriptor media = onOpenMedia(mediaId, extras, signal);
            return new AssetFileDescriptor(media, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
        }
        return new AssetFileDescriptor(pipe(reply.body), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override
    public ParcelFileDescriptor onOpenMedia(String mediaId, Bundle extras, CancellationSignal signal)
            throws FileNotFoundException {
        File directory = new File(getContext().getCacheDir(), "photos");
        directory.mkdirs();
        File target = new File(directory, name(mediaId));
        if (!target.exists()) {
            prune(directory);
            File partial = new File(directory, target.getName() + ".part");
            int handle = 0;
            try {
                Frame opened = link().request(Frame.header("photos.open").put("id", hostId(mediaId)), null, TIMEOUT_MS);
                handle = opened.header.getInt("handle");
                long size = opened.header.getLong("size");
                try (OutputStream out = new FileOutputStream(partial)) {
                    for (long offset = 0; offset < size; ) {
                        if (signal != null) signal.throwIfCanceled();
                        int length = (int) Math.min(PIECE, size - offset);
                        Frame piece = link().request(Frame.header("photos.read").put("handle", handle)
                                .put("offset", offset).put("length", length), null, TIMEOUT_MS);
                        if (piece.body.length == 0) throw new IOException("short read at " + offset);
                        out.write(piece.body);
                        offset += piece.body.length;
                    }
                }
                if (!partial.renameTo(target)) throw new IOException("could not keep " + target);
            } catch (IOException | JSONException | RuntimeException e) {
                partial.delete();
                throw new FileNotFoundException("media " + mediaId + ": " + e.getMessage());
            } finally {
                if (handle != 0) {
                    try {
                        link().send(Frame.header("photos.close").put("handle", handle), null);
                    } catch (JSONException e) {
                        Log.w(HostLink.TAG, "photos.close: " + e);
                    }
                }
            }
        }
        return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** A read end of a pipe that delivers `bytes` and ends. */
    private static ParcelFileDescriptor pipe(byte[] bytes) throws FileNotFoundException {
        ParcelFileDescriptor[] pipe;
        try {
            pipe = ParcelFileDescriptor.createPipe();
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        ParcelFileDescriptor write = pipe[1];
        new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(write)) {
                out.write(bytes);
            } catch (IOException e) {
                Log.w(HostLink.TAG, "preview pipe: " + e);
            }
        }, "idroid-host-preview").start();
        return pipe[0];
    }

    /**
     * The media ID MediaProvider gets for a host's. MediaProvider puts it in
     * a path (the picker's synthetic files), and the host's IDs hold '/'
     * (PhotoKit's "UUID/L0/001"), so it is the host's in URL-safe Base64.
     */
    private static String mediaId(String hostId) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hostId.getBytes(StandardCharsets.UTF_8));
    }

    private static String hostId(String mediaId) throws FileNotFoundException {
        try {
            return new String(Base64.getUrlDecoder().decode(mediaId), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new FileNotFoundException("not a media ID of this provider: " + mediaId);
        }
    }

    /**
     * The collection ID MediaProvider gets for the host's. It names the media
     * ID scheme too, so a picker that synced IDs of another scheme starts over.
     */
    private static String collection(String hostCollection) {
        return UNAVAILABLE.equals(hostCollection) ? hostCollection : hostCollection + ":b64";
    }

    /** A cache file name for a media ID, which may hold any character. */
    private static String name(String mediaId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(mediaId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Keeps the cache of picked files under its size, oldest first. */
    private static void prune(File directory) {
        File[] files = directory.listFiles();
        if (files == null) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        long total = 0;
        for (File file : files) total += file.length();
        for (File file : files) {
            if (total <= CACHE_BYTES) break;
            total -= file.length();
            file.delete();
        }
    }
}

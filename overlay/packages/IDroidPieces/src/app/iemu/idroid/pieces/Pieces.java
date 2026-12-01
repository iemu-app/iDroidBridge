// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.pieces;

import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Carries a Bundle across binder transactions, which hold about 1 MiB, whatever
 * the size of its String and byte[] values. A value larger than a piece leaves
 * the Bundle, which names it in {@link #PIECES} as a key and a token, and
 * crosses in pieces of its own:
 *
 * <ul>
 *   <li>pushed ahead ({@link #split}) where the way is a synchronous call, and
 *       kept by the receiver until the Bundle arrives ({@link Store});</li>
 *   <li>pulled by the receiver ({@link Outbox}, {@link #fetch}) where the way is
 *       a oneway transaction, such as a Messenger: oneway transactions wait in
 *       the receiver's binder buffer, half of the 1 MiB, which pieces in flight
 *       would fill.</li>
 * </ul>
 *
 * A transaction that is too large fails without a word where ContentResolver.call
 * answers null for it.
 */
public final class Pieces {
    /** The values a Bundle's pieces carry, as a String array of key and token pairs. */
    public static final String PIECES = "#pieces";
    private static final String TOKEN = "token";
    private static final String TEXT = "text";
    private static final String BYTES = "bytes";
    private static final String NEXT = "next";
    /**
     * A piece's bytes: well below the transaction limit, so that pieces of
     * several applications at once fit the relay's buffer.
     */
    static final int PIECE_BYTES = 128 * 1024;
    /** A parcel holds a String as UTF-16. */
    static final int PIECE_CHARS = PIECE_BYTES / 2;

    /** Sends one piece; false when it did not go, which abandons the Bundle. */
    public interface Sender {
        boolean send(Bundle piece);
    }

    /** Asks the sender for the piece of `token` that starts at `offset`; null when it has none. */
    public interface Taker {
        Bundle take(String token, int offset);
    }

    private Pieces() {}

    private static boolean large(Object value) {
        return value instanceof String ? ((String) value).length() > PIECE_CHARS
                : value instanceof byte[] && ((byte[]) value).length > PIECE_BYTES;
    }

    /** Where the piece of `value` that starts at `start` ends. */
    private static int end(Object value, int start) {
        if (value instanceof byte[]) return Math.min(((byte[]) value).length, start + PIECE_BYTES);
        String text = (String) value;
        int end = Math.min(text.length(), start + PIECE_CHARS);
        // Each piece is a String of its own: a surrogate pair stays in one.
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return end;
    }

    /** The piece of `value` from `start` to `end`, under `token`. */
    private static Bundle piece(String token, Object value, int start, int end) {
        Bundle piece = new Bundle();
        piece.putString(TOKEN, token);
        if (value instanceof byte[]) {
            piece.putByteArray(BYTES, Arrays.copyOfRange((byte[]) value, start, end));
        } else {
            piece.putString(TEXT, ((String) value).substring(start, end));
        }
        return piece;
    }

    private static int length(Object value) {
        return value instanceof byte[] ? ((byte[]) value).length : ((String) value).length();
    }

    private static long bytes(Object value) {
        if (value instanceof StringBuilder) return 2L * ((StringBuilder) value).length();
        if (value instanceof ByteArrayOutputStream) return ((ByteArrayOutputStream) value).size();
        return value instanceof String ? 2L * ((String) value).length() : ((byte[]) value).length;
    }

    /**
     * Sends `extras`' large values ahead through `sender` and answers
     * `extras` itself without them; null when a piece did not go.
     */
    public static Bundle split(Bundle extras, Sender sender) {
        ArrayList<String> named = null;
        for (String key : new ArrayList<>(extras.keySet())) {
            Object value = extras.get(key);
            if (!large(value)) continue;
            String token = UUID.randomUUID().toString();
            for (int start = 0, length = length(value); start < length; ) {
                int end = end(value, start);
                if (!sender.send(piece(token, value, start, end))) return null;
                start = end;
            }
            extras.remove(key);
            if (named == null) named = new ArrayList<>();
            named.add(key);
            named.add(token);
        }
        if (named != null) extras.putStringArray(PIECES, named.toArray(new String[0]));
        return extras;
    }

    /**
     * Puts back into `extras` the values it names, taking their pieces
     * through `taker`; false when one could not be taken whole.
     */
    public static boolean fetch(Bundle extras, Taker taker) {
        String[] named = extras.getStringArray(PIECES);
        if (named == null) return true;
        extras.remove(PIECES);
        boolean whole = true;
        for (int i = 0; i + 1 < named.length; i += 2) {
            StringBuilder text = null;
            ByteArrayOutputStream bytes = null;
            for (int offset = 0; offset >= 0; ) {
                Bundle piece = taker.take(named[i + 1], offset);
                if (piece == null) break;
                String part = piece.getString(TEXT);
                byte[] data = piece.getByteArray(BYTES);
                if (part != null) {
                    if (text == null) text = new StringBuilder();
                    text.append(part);
                } else if (data != null) {
                    if (bytes == null) bytes = new ByteArrayOutputStream();
                    bytes.write(data, 0, data.length);
                }
                offset = piece.getInt(NEXT, -1);
                if (offset < 0) {
                    if (text != null) extras.putString(named[i], text.toString());
                    if (bytes != null) extras.putByteArray(named[i], bytes.toByteArray());
                }
            }
            if (!extras.containsKey(named[i])) whole = false;
        }
        return whole;
    }

    /** Values held until a bound of bytes, the oldest leaving first. */
    private static class Held {
        private final long mLimit;
        protected final LinkedHashMap<String, Object> mHeld = new LinkedHashMap<>();
        protected long mBytes;

        Held(long limit) {
            mLimit = limit;
        }

        /** Drops the oldest values beyond the bound: what a receiver that went away left. */
        protected void trim() {
            for (Iterator<Map.Entry<String, Object>> it = mHeld.entrySet().iterator();
                    mBytes > mLimit && it.hasNext(); ) {
                mBytes -= bytes(it.next().getValue());
                it.remove();
            }
        }
    }

    /** The pieces that have arrived ahead of their Bundle, by sender (`scope`) and token. */
    public static final class Store extends Held {
        public Store(long limit) {
            super(limit);
        }

        /** Keeps a piece from `scope`. */
        public synchronized void add(String scope, Bundle piece) {
            String key = scope + "/" + piece.getString(TOKEN);
            Object held = mHeld.get(key);
            String text = piece.getString(TEXT);
            byte[] data = piece.getByteArray(BYTES);
            if (text != null) {
                StringBuilder value = held instanceof StringBuilder ? (StringBuilder) held : new StringBuilder();
                value.append(text);
                mHeld.put(key, value);
                mBytes += 2L * text.length();
            } else if (data != null) {
                ByteArrayOutputStream value = held instanceof ByteArrayOutputStream
                        ? (ByteArrayOutputStream) held : new ByteArrayOutputStream();
                value.write(data, 0, data.length);
                mHeld.put(key, value);
                mBytes += data.length;
            }
            trim();
        }

        /** Puts back into `extras` the values its pieces carry; false when one is missing. */
        public synchronized boolean join(String scope, Bundle extras) {
            String[] named = extras.getStringArray(PIECES);
            if (named == null) return true;
            extras.remove(PIECES);
            boolean whole = true;
            for (int i = 0; i + 1 < named.length; i += 2) {
                Object held = mHeld.remove(scope + "/" + named[i + 1]);
                if (held == null) {
                    whole = false;
                    continue;
                }
                mBytes -= bytes(held);
                if (held instanceof StringBuilder) {
                    extras.putString(named[i], held.toString());
                } else {
                    extras.putByteArray(named[i], ((ByteArrayOutputStream) held).toByteArray());
                }
            }
            return whole;
        }
    }

    /** Large values kept for their receiver (`scope`) to take in pieces. */
    public static final class Outbox extends Held {
        public Outbox(long limit) {
            super(limit);
        }

        /** Moves `data`'s large values here for `scope` and names them in it; answers `data`. */
        public synchronized Bundle keep(String scope, Bundle data) {
            ArrayList<String> named = null;
            for (String key : new ArrayList<>(data.keySet())) {
                Object value = data.get(key);
                if (!large(value)) continue;
                String token = UUID.randomUUID().toString();
                mHeld.put(scope + "/" + token, value);
                mBytes += bytes(value);
                data.remove(key);
                if (named == null) named = new ArrayList<>();
                named.add(key);
                named.add(token);
            }
            if (named == null) return data;
            data.putStringArray(PIECES, named.toArray(new String[0]));
            trim();
            return data;
        }

        /** The piece of a value kept for `scope` from `offset`; the last one lets the value go. */
        public synchronized Bundle take(String scope, String token, int offset) {
            String key = scope + "/" + token;
            Object value = mHeld.get(key);
            if (value == null || offset < 0 || offset >= length(value)) return null;
            int end = end(value, offset);
            Bundle piece = piece(token, value, offset, end);
            if (end < length(value)) {
                piece.putInt(NEXT, end);
            } else {
                piece.putInt(NEXT, -1);
                mHeld.remove(key);
                mBytes -= bytes(value);
            }
            return piece;
        }
    }
}

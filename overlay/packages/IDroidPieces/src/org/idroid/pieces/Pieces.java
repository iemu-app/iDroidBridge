// SPDX-License-Identifier: Apache-2.0
package org.idroid.pieces;

import android.os.Bundle;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Carries a Bundle across a binder transaction, which holds about 1 MiB,
 * whatever the size of its String and byte[] values. A value larger than a
 * piece goes ahead in pieces, each a Bundle of its own sent the same way and
 * in order, and the Bundle that follows names it in {@link #PIECES}; the
 * receiver keeps the pieces ({@link Store#add}) and puts each value back
 * ({@link Store#join}). A transaction that is too large fails without a word
 * where ContentResolver.call answers null for it.
 */
public final class Pieces {
    /** The values a Bundle's pieces carry, as a String array of key and token pairs. */
    public static final String PIECES = "#pieces";
    private static final String TOKEN = "token";
    private static final String TEXT = "text";
    private static final String BYTES = "bytes";
    /** A piece's bytes: well below the transaction limit, with room for the rest of the parcel. */
    static final int PIECE_BYTES = 256 * 1024;
    /** A parcel holds a String as UTF-16. */
    static final int PIECE_CHARS = PIECE_BYTES / 2;

    /** Sends one piece; false when it did not go, which abandons the Bundle. */
    public interface Sender {
        boolean send(Bundle piece);
    }

    private Pieces() {}

    /**
     * Sends `extras`' large values ahead through `sender` and answers
     * `extras` itself without them; null when a piece did not go.
     */
    public static Bundle split(Bundle extras, Sender sender) {
        ArrayList<String> named = null;
        for (String key : new ArrayList<>(extras.keySet())) {
            Object value = extras.get(key);
            String token;
            if (value instanceof String && ((String) value).length() > PIECE_CHARS) {
                token = sendText((String) value, sender);
            } else if (value instanceof byte[] && ((byte[]) value).length > PIECE_BYTES) {
                token = sendBytes((byte[]) value, sender);
            } else {
                continue;
            }
            if (token == null) return null;
            extras.remove(key);
            if (named == null) named = new ArrayList<>();
            named.add(key);
            named.add(token);
        }
        if (named != null) extras.putStringArray(PIECES, named.toArray(new String[0]));
        return extras;
    }

    private static String sendText(String value, Sender sender) {
        String token = UUID.randomUUID().toString();
        for (int start = 0; start < value.length(); ) {
            int end = Math.min(value.length(), start + PIECE_CHARS);
            // Each piece is a String of its own: a surrogate pair stays in one.
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
            Bundle piece = new Bundle();
            piece.putString(TOKEN, token);
            piece.putString(TEXT, value.substring(start, end));
            if (!sender.send(piece)) return null;
            start = end;
        }
        return token;
    }

    private static String sendBytes(byte[] value, Sender sender) {
        String token = UUID.randomUUID().toString();
        for (int start = 0; start < value.length; start += PIECE_BYTES) {
            int end = Math.min(value.length, start + PIECE_BYTES);
            Bundle piece = new Bundle();
            piece.putString(TOKEN, token);
            piece.putByteArray(BYTES, Arrays.copyOfRange(value, start, end));
            if (!sender.send(piece)) return null;
        }
        return token;
    }

    /**
     * The pieces that have arrived, by sender (`scope`) and token. A sender
     * that goes away part way leaves its pieces behind; beyond `limit` bytes
     * the oldest go first.
     */
    public static final class Store {
        private final long mLimit;
        private final LinkedHashMap<String, Object> mHeld = new LinkedHashMap<>();
        private long mBytes;

        public Store(long limit) {
            mLimit = limit;
        }

        /** Keeps a piece from `scope`. */
        public synchronized void add(String scope, Bundle piece) {
            String key = scope + "/" + piece.getString(TOKEN);
            Object held = mHeld.get(key);
            String text = piece.getString(TEXT);
            byte[] bytes = piece.getByteArray(BYTES);
            if (text != null) {
                StringBuilder value = held instanceof StringBuilder ? (StringBuilder) held : new StringBuilder();
                value.append(text);
                mHeld.put(key, value);
                mBytes += 2L * text.length();
            } else if (bytes != null) {
                ByteArrayOutputStream value = held instanceof ByteArrayOutputStream
                        ? (ByteArrayOutputStream) held : new ByteArrayOutputStream();
                value.write(bytes, 0, bytes.length);
                mHeld.put(key, value);
                mBytes += bytes.length;
            }
            for (Iterator<Map.Entry<String, Object>> it = mHeld.entrySet().iterator();
                    mBytes > mLimit && it.hasNext(); ) {
                Map.Entry<String, Object> entry = it.next();
                mBytes -= size(entry.getValue());
                it.remove();
            }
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
                mBytes -= size(held);
                if (held instanceof StringBuilder) {
                    extras.putString(named[i], held.toString());
                } else {
                    extras.putByteArray(named[i], ((ByteArrayOutputStream) held).toByteArray());
                }
            }
            return whole;
        }

        private static long size(Object held) {
            return held instanceof StringBuilder
                    ? 2L * ((StringBuilder) held).length() : ((ByteArrayOutputStream) held).size();
        }
    }
}

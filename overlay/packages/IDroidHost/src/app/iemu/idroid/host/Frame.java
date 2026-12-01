// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.host;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * One message of the host services channel (protocol/host-services.md): a
 * little-endian header length and body length, the JSON header, the body.
 */
final class Frame {
    static final int MAX_HEADER = 64 * 1024;
    static final int MAX_BODY = 64 * 1024 * 1024;
    private static final byte[] EMPTY = new byte[0];

    final JSONObject header;
    final byte[] body;

    Frame(JSONObject header, byte[] body) {
        this.header = header;
        this.body = body == null ? EMPTY : body;
    }

    static JSONObject header(String type) {
        try {
            return new JSONObject().put("t", type);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    String type() {
        return header.optString("t", "");
    }

    static Frame read(DataInputStream in) throws IOException {
        int headerLength = Integer.reverseBytes(in.readInt());
        int bodyLength = Integer.reverseBytes(in.readInt());
        if (headerLength <= 0 || headerLength > MAX_HEADER
                || bodyLength < 0 || bodyLength > MAX_BODY) {
            throw new IOException("frame out of range: " + headerLength + "/" + bodyLength);
        }
        byte[] header = new byte[headerLength];
        in.readFully(header);
        byte[] body = bodyLength == 0 ? EMPTY : new byte[bodyLength];
        in.readFully(body);
        try {
            return new Frame(new JSONObject(new String(header, StandardCharsets.UTF_8)), body);
        } catch (JSONException e) {
            throw new IOException("header is not a JSON object", e);
        }
    }

    void write(OutputStream out) throws IOException {
        byte[] header = this.header.toString().getBytes(StandardCharsets.UTF_8);
        if (header.length > MAX_HEADER || body.length > MAX_BODY) {
            throw new IOException("frame too large");
        }
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(header.length).putInt(body.length).array());
        out.write(header);
        out.write(body);
        out.flush();
    }
}

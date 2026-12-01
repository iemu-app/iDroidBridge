// SPDX-License-Identifier: Apache-2.0
package app.iemu.idroid.webview;

import org.json.JSONArray;
import org.json.JSONObject;

/** How a page's values reach an application's Java method, and its result goes back, as Android's bridge does. */
final class Bridge {
    private Bridge() {}

    /** The Java values for a call's JSON arguments. */
    static Object[] arguments(Class<?>[] types, JSONArray values) {
        Object[] arguments = new Object[types.length];
        for (int i = 0; i < types.length; i++) arguments[i] = convert(types[i], values.opt(i));
        return arguments;
    }

    private static Object convert(Class<?> type, Object value) {
        boolean absent = value == null || value == JSONObject.NULL;
        Number number = value instanceof Number ? (Number) value : 0;
        if (type == String.class) {
            if (absent) return null;
            return value instanceof String || value instanceof Number || value instanceof Boolean
                    ? String.valueOf(value) : null;
        }
        if (type == int.class || type == Integer.class) return number.intValue();
        if (type == long.class || type == Long.class) return number.longValue();
        if (type == double.class || type == Double.class) return number.doubleValue();
        if (type == float.class || type == Float.class) return number.floatValue();
        if (type == short.class || type == Short.class) return number.shortValue();
        if (type == byte.class || type == Byte.class) return number.byteValue();
        if (type == char.class || type == Character.class) return (char) number.intValue();
        if (type == boolean.class || type == Boolean.class) return value instanceof Boolean && (Boolean) value;
        if (absent) return null;
        return type.isInstance(value) ? value : null;
    }

    /** A method's result as JSON: strings, numbers and booleans as themselves, anything else null. */
    static String json(Object value) {
        if (value instanceof String || value instanceof Character) return JSONObject.quote(String.valueOf(value));
        if (value instanceof Boolean) return value.toString();
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (Double.isNaN(number) || Double.isInfinite(number)) return "null";
            try {
                return JSONObject.numberToString((Number) value);
            } catch (org.json.JSONException e) {
                return "null";
            }
        }
        return "null";
    }
}

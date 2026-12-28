package com.fieldnote.app;

import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/** Reads project documents with bounded depth and token count. */
final class ProjectJson {
    // Compatibility ceilings for every project/index/journal document. The byte limit
    // alone cannot bound recursive depth or the overhead of many small JSON objects.
    // Count names, scalar values, and both container delimiters, including unknown fields.
    static final int MAX_DEPTH = 64;
    static final int MAX_TOKENS = 250_000;

    private ProjectJson() { }

    /** An unsupported document must not be replaced with an older revision. */
    static class UnsupportedDocumentException extends IOException {
        UnsupportedDocumentException(String message) { super(message); }
    }

    static final class LimitExceededException extends UnsupportedDocumentException {
        LimitExceededException(String message) { super(message); }
    }

    static byte[] encode(String text) throws UnsupportedDocumentException {
        checkSurrogates(text);
        return text.getBytes(StandardCharsets.UTF_8);
    }

    static JSONObject parseObject(byte[] bytes) throws IOException, JSONException {
        try {
            return readDocument(new InputStreamReader(new ByteArrayInputStream(bytes),
                    StandardCharsets.UTF_8.newDecoder()), true);
        } catch (CharacterCodingException malformed) {
            throw new UnsupportedDocumentException("The project contains invalid UTF-8 text. Its files were preserved.");
        }
    }

    private static void checkSurrogates(String text) throws UnsupportedDocumentException {
        for (int i = 0; i < text.length(); i++) {
            char unit = text.charAt(i);
            if (!Character.isSurrogate(unit)) continue;
            if (!Character.isHighSurrogate(unit) || ++i == text.length() || !Character.isLowSurrogate(text.charAt(i)))
                throw new UnsupportedDocumentException("The project contains an incomplete Unicode character. Check its text before saving.");
        }
    }

    static JSONObject parseObject(String text) throws IOException, JSONException {
        return readDocument(new StringReader(text), true);
    }

    static JSONObject copyObject(JSONObject source) throws JSONException, LimitExceededException {
        return (JSONObject) new Snapshot().copy(source, 0);
    }

    // A display summary can join several bounded capture journals. Its fields
    // (including metadata and markers) come from individually checked documents.
    static JSONObject copySummary(JSONObject source, String excluded) throws JSONException, LimitExceededException {
        JSONObject result = new JSONObject();
        Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!key.equals(excluded)) result.put(key, new Snapshot().copy(source.get(key), 0));
        }
        return result;
    }

    private static final class Snapshot {
        private int remaining = MAX_TOKENS;

        Object copy(Object value, int depth) throws JSONException, LimitExceededException {
            if (--remaining < 0) throw tokenLimit();
            if (value == null || value == JSONObject.NULL) return JSONObject.NULL;
            if (value instanceof String || value instanceof Boolean || value instanceof Integer
                    || value instanceof Long || value instanceof Double) return value;
            if (value instanceof JSONObject object) {
                if (depth >= MAX_DEPTH) throw depthLimit();
                remaining -= object.length() + 1;
                if (remaining < 0) throw tokenLimit();
                JSONObject result = new JSONObject();
                Iterator<String> keys = object.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    result.put(key, copy(object.get(key), depth + 1));
                }
                return result;
            }
            if (value instanceof JSONArray items) {
                if (depth >= MAX_DEPTH) throw depthLimit();
                if (--remaining < items.length()) throw tokenLimit();
                JSONArray result = new JSONArray();
                for (int i = 0; i < items.length(); i++) result.put(copy(items.opt(i), depth + 1));
                return result;
            }
            if (value instanceof Number number) return new JSONArray("[" + JSONObject.numberToString(number) + "]").get(0);
            return value.toString();
        }
    }

    private static LimitExceededException tokenLimit() {
        return new LimitExceededException("The project JSON exceeds the 250,000-token complexity limit.");
    }

    private static LimitExceededException depthLimit() {
        return new LimitExceededException("The project JSON exceeds the 64-level nesting limit.");
    }

    static void validateStructure(String text) throws IOException {
        try { readDocument(new StringReader(text), false); }
        catch (JSONException invalid) { throw new IOException("The project JSON contains an invalid value.", invalid); }
    }

    private static JSONObject readDocument(Reader source, boolean build) throws IOException, JSONException {
        try (JsonReader reader = new JsonReader(source)) {
            reader.setLenient(false);
            if (reader.peek() != JsonToken.BEGIN_OBJECT) throw new IOException("A project JSON document must be an object.");
            Object[] parents = build ? new Object[MAX_DEPTH] : null;
            JSONObject root = null;
            String key = null;
            int depth = 0;
            int tokens = 0;
            while (true) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Project JSON reading was paused.");
                JsonToken token = reader.peek();
                if (token == JsonToken.END_DOCUMENT) break;
                if (++tokens > MAX_TOKENS) throw tokenLimit();
                boolean container = token == JsonToken.BEGIN_OBJECT || token == JsonToken.BEGIN_ARRAY;
                if (container && depth == MAX_DEPTH) throw depthLimit();
                Object value;
                switch (token) {
                    case BEGIN_OBJECT:
                        reader.beginObject();
                        value = build ? new JSONObject() : null;
                        break;
                    case BEGIN_ARRAY:
                        reader.beginArray();
                        value = build ? new JSONArray() : null;
                        break;
                    case END_OBJECT:
                        reader.endObject();
                        depth--;
                        continue;
                    case END_ARRAY:
                        reader.endArray();
                        depth--;
                        continue;
                    case NAME:
                        key = reader.nextName();
                        checkSurrogates(key);
                        continue;
                    case STRING:
                        String text = reader.nextString();
                        checkSurrogates(text);
                        value = text;
                        break;
                    case NUMBER:
                        String literal = reader.nextString();
                        value = build ? number(literal) : null;
                        break;
                    case BOOLEAN:
                        value = reader.nextBoolean();
                        break;
                    case NULL:
                        reader.nextNull();
                        value = JSONObject.NULL;
                        break;
                    default:
                        throw new IOException("The project JSON contains an unexpected token.");
                }
                if (build) {
                    if (depth == 0) {
                        if (root != null || !(value instanceof JSONObject object)) throw new IOException("Expected one project JSON object.");
                        root = object;
                    } else if (parents[depth - 1] instanceof JSONArray array) array.put(value);
                    else ((JSONObject) parents[depth - 1]).put(key, value);
                    if (container) parents[depth] = value;
                }
                if (container) depth++;
            }
            if (depth != 0) throw new IOException("The project JSON contains an unfinished object or array.");
            return root;
        } catch (IllegalStateException | NumberFormatException invalid) {
            throw new IOException("The project JSON contains invalid syntax.", invalid);
        }
    }

    private static Number number(String literal) {
        if (literal.indexOf('.') < 0 && literal.indexOf('e') < 0 && literal.indexOf('E') < 0) {
            try {
                long value = Long.parseLong(literal);
                if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) return (int) value;
                return value;
            } catch (NumberFormatException overflow) {
                // Android's JSONTokener represents integers outside the long range as doubles.
            }
        }
        return Double.valueOf(literal);
    }
}

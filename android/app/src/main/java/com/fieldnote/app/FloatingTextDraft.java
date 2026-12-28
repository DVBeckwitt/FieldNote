package com.fieldnote.app;

import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.UUID;

/** Revision-scoped draft storage shared by successive floating editor instances. */
final class FloatingTextDraft {
    private static final String KEY = "floating_text_draft";
    private final SharedPreferences preferences;
    private String cachedRevision;
    private String cachedProject;

    FloatingTextDraft(SharedPreferences preferences) { this.preferences = preferences; }

    Editor edit(Uri project, String projectId, String entry) {
        return new Editor(project, projectId, entry);
    }

    final class Editor {
        private final Uri project;
        private final String projectId, entry;
        private StringBuilder document;
        private String revision;
        private int length = -1, closingQuote;

        private Editor(Uri project, String projectId, String entry) {
            this.project = project;
            this.projectId = projectId;
            this.entry = entry;
        }

        String changed(CharSequence text, int start) throws JSONException {
            requireMainThread();
            boolean append = start > 0 && start == length && start <= text.length();
            length = -1;
            JSONObject fields = new JSONObject().put("project", project.toString()).put("entry", entry)
                    .put("revision", UUID.randomUUID().toString());
            if (projectId == null) fields.put("newCopy", true);
            else fields.put("projectId", projectId);
            String metadata = fields.toString();
            if (append) {
                // TextWatcher guarantees the prefix before start is unchanged. Join inside the JSON quotes.
                String tail = JSONObject.quote(TextUtils.substring(text, start, text.length()));
                document.setLength(closingQuote);
                document.append(tail.substring(1));
            } else {
                String quoted = JSONObject.quote(text.toString());
                document = new StringBuilder(quoted.length() + metadata.length() + "{\"text\":".length());
                document.append("{\"text\":").append(quoted);
            }
            closingQuote = document.length() - 1;
            String next = document.append(',').append(metadata.substring(1)).toString();
            store(project, next);
            length = text.length();
            revision = next;
            return next;
        }

        void discard() {
            FloatingTextDraft.this.discard(project, revision);
            length = -1;
            document = null;
            revision = null;
        }
    }

    private void store(Uri project, String revision) {
        String key = keyFor(project);
        preferences.edit().putString(key, revision).apply();
        cachedRevision = revision;
        cachedProject = project.toString();
    }

    String read(Uri project) {
        requireMainThread();
        return preferences.getString(keyFor(project), null);
    }

    private String keyFor(Uri project) {
        String owner = project.toString();
        String scoped = KEY + ":" + owner;
        int index = 0;
        while (preferences.contains(scoped)) {
            if (belongsTo(scoped, owner)) return scoped;
            scoped = KEY + ":" + (++index) + ":" + owner;
        }
        return !preferences.contains(KEY) || belongsTo(KEY, owner) ? KEY : scoped;
    }

    private boolean belongsTo(String key, String owner) {
        String current;
        try { current = preferences.getString(key, null); }
        catch (ClassCastException wrongType) { return false; }
        if (current == null) return false;
        if (!current.equals(cachedRevision)) {
            try {
                JSONObject draft = new JSONObject(current);
                if (!(draft.opt("project") instanceof String) || !(draft.opt("text") instanceof String)
                        || !(draft.opt("entry") instanceof String) || draft.getString("entry").isEmpty()) return false;
                cachedProject = draft.getString("project");
                cachedRevision = current;
            } catch (JSONException malformed) { return false; }
        }
        return owner.equals(cachedProject);
    }

    /** An older save/cancel cannot erase text restored or edited by a newer editor. */
    void discard(Uri project, String expectedRevision) {
        requireMainThread();
        if (expectedRevision == null) return;
        String key = keyFor(project);
        if (!expectedRevision.equals(preferences.getString(key, null))) return;
        preferences.edit().remove(key).apply();
        cachedRevision = null;
        cachedProject = null;
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Floating text drafts belong to the main thread.");
    }
}

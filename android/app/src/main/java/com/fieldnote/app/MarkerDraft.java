package com.fieldnote.app;

import android.net.Uri;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

final class MarkerDraft {
    ProjectStore.MarkerTarget target;
    final String id;
    final boolean adding;
    String label;
    int selectionStart = -1, selectionEnd = -1;
    boolean submitting, deleting;
    private volatile boolean addConfirmed;

    MarkerDraft(Uri project, String projectId, String entryId, JSONObject clip, JSONObject existing, long position) {
        adding = existing == null;
        id = adding ? UUID.randomUUID().toString() : existing.optString("id");
        target = new ProjectStore.MarkerTarget(project, projectId, entryId, clip.optString("id"),
                clip.optString("sha256", null), position,
                adding ? Instant.now().toString() : existing.optString("createdAt"),
                adding ? null : existing.optString("label"), null);
        label = adding ? "" : existing.optString("label");
    }

    MarkerDraft(Bundle state) {
        target = new ProjectStore.MarkerTarget(Uri.parse(state.getString("project")), state.getString("projectId"),
                state.getString("entry"), state.getString("media"), state.getString("sha256"),
                state.getLong("offset"), state.getString("createdAt"),
                state.getString("originalLabel"), state.getString("submittedLabel"));
        id = state.getString("marker");
        adding = state.getBoolean("adding");
        label = state.getString("label", "");
        selectionStart = state.getInt("start", -1);
        selectionEnd = state.getInt("end", -1);
        addConfirmed = state.getBoolean("confirmed");
        submitting = state.getBoolean("submitting");
        deleting = state.getBoolean("deleting");
    }

    Bundle save() {
        Bundle state = new Bundle();
        state.putString("project", target.project().toString());
        state.putString("projectId", target.projectId());
        state.putString("entry", target.entryId());
        state.putString("media", target.mediaId());
        state.putString("sha256", target.sha256());
        state.putString("marker", id);
        state.putString("originalLabel", target.originalLabel());
        state.putString("submittedLabel", target.submittedLabel());
        state.putBoolean("adding", adding);
        state.putLong("offset", target.offsetMs());
        state.putString("createdAt", target.createdAt());
        state.putString("label", label);
        state.putInt("start", selectionStart);
        state.putInt("end", selectionEnd);
        state.putBoolean("confirmed", addConfirmed);
        state.putBoolean("submitting", submitting);
        state.putBoolean("deleting", deleting);
        return state;
    }

    JSONObject originalAudio(Uri project, JSONObject index, JSONObject entry) {
        if (!target.project().equals(project) || index == null || target.projectId() == null
                || !target.projectId().equals(index.optString("id")) || entry == null
                || !target.entryId().equals(entry.optString("id"))) return null;
        JSONArray clips = entry.optJSONArray("media");
        for (int i = 0; clips != null && i < clips.length(); i++) {
            JSONObject clip = clips.optJSONObject(i);
            if (clip != null && target.mediaId().equals(clip.optString("id")) && "audio".equals(clip.optString("kind"))
                    && target.sha256() != null && target.sha256().equalsIgnoreCase(clip.optString("sha256"))) return clip;
        }
        return null;
    }

    boolean submissionApplied(JSONObject audio) {
        if (!submitting) return false;
        JSONArray markers = audio.optJSONArray("markers");
        for (int i = 0; markers != null && i < markers.length(); i++) {
            JSONObject marker = markers.optJSONObject(i);
            if (marker != null && id.equals(marker.optString("id")))
                return !deleting && target.matchesOrigin(marker)
                        && EntryAnnotations.trimWhitespace(label).equals(marker.optString("label"));
        }
        return deleting;
    }

    ProjectStore.MarkerTarget beginSubmission(String value, boolean remove) {
        submitting = true;
        deleting = remove;
        ProjectStore.MarkerTarget before = target;
        if (!remove) target = target.submitting(value);
        return before;
    }

    JSONObject write(ProjectStore store, ProjectStore.MarkerTarget before, String value, boolean remove) throws IOException {
        if (remove) {
            store.deleteAudioMarker(before, id);
            return null;
        }
        if (adding && !addConfirmed) {
            JSONObject added = store.saveNewMarkerDraft(before, id, value);
            addConfirmed = true;
            return added;
        }
        return store.updateAudioMarker(before, id, value);
    }
}

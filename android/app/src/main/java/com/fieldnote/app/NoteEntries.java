package com.fieldnote.app;

import android.icu.text.BreakIterator;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Entry snapshots and display values, independent of the current project and UI filters. */
final class NoteEntries {
    private static final Pattern WORD_BREAK = Pattern.compile("\\s+");
    private static final String[] NO_WORDS = new String[0];
    private static final String LINE_BREAKS = "\n\r\u000B\f\u0085\u2028\u2029";
    private static final int AUTOMATIC_TITLE_LIMIT = 120;
    private static final int TWO_LINE_PREVIEW_LIMIT = 512;

    private NoteEntries() {}

    /**
     * The caller selects eligible pending entries; null excludes them (for example, in Files).
     * Unchanged committed entries retain their references. Merged and pending entries are copied
     * so adding unpublished media never changes the saved index or staging snapshot.
     */
    static List<JSONObject> snapshot(JSONObject project, JSONArray pendingEntries, boolean newestFirst) {
        JSONArray array = project == null ? null : project.optJSONArray("entries");
        int count = array == null ? 0 : array.length();
        ArrayList<JSONObject> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            JSONObject saved = array.optJSONObject(i);
            if (saved != null) result.add(saved);
        }
        if (pendingEntries != null && pendingEntries.length() > 0) mergePending(result, pendingEntries);
        // Reverse the stable ascending sort to preserve the existing newest-first equal-time order.
        if (result.size() > 1) {
            // Parse each capture timestamp once, rather than during every comparison.
            Map<JSONObject, Long> captureTimes = new IdentityHashMap<>(result.size());
            for (JSONObject entry : result) captureTimes.put(entry, entryTime(entry));
            result.sort(Comparator.comparingLong(captureTimes::get));
        }
        if (newestFirst) {
            java.util.Collections.reverse(result);
        }
        return result;
    }

    private static void mergePending(List<JSONObject> result, JSONArray pendingEntries) {
        Map<String, List<JSONObject>> groups = new LinkedHashMap<>();
        for (int i = 0; i < pendingEntries.length(); i++) {
            JSONObject entry = pendingEntries.optJSONObject(i);
            if (entry != null) groups.computeIfAbsent(entry.optString("id"), id -> new ArrayList<>(1)).add(entry);
        }
        for (int i = 0; i < result.size() && !groups.isEmpty(); i++) {
            JSONObject saved = result.get(i);
            List<JSONObject> group = groups.remove(saved.optString("id"));
            if (group != null) result.set(i, displayEntry(saved, group));
        }
        for (List<JSONObject> group : groups.values()) {
            JSONObject pending = displayEntry(null, group);
            if (pending != null) result.add(pending);
        }
    }

    private static JSONObject displayEntry(JSONObject saved, List<JSONObject> group) {
        try {
            JSONObject entry = saved == null ? ProjectJson.copySummary(group.get(0), "media") : ProjectJson.copyObject(saved);
            JSONArray media = entry.optJSONArray("media");
            if (media == null) {
                media = new JSONArray();
                entry.put("media", media);
            }
            HashSet<String> ids = new HashSet<>();
            for (int i = 0; i < media.length(); i++) {
                JSONObject item = media.optJSONObject(i);
                if (item != null) ids.add(item.optString("id"));
            }
            for (JSONObject pending : group) {
                JSONArray incoming = pending.optJSONArray("media");
                if (incoming == null) continue;
                for (int i = 0; i < incoming.length(); i++) {
                    JSONObject item = incoming.optJSONObject(i);
                    if (item != null && ids.add(item.optString("id"))) {
                        media.put(ProjectJson.copySummary(item, null));
                        entry.put("_pending", true);
                    }
                }
            }
            return entry;
        } catch (JSONException | ProjectJson.LimitExceededException invalid) {
            android.util.Log.w("Fieldnote", "A pending note could not be displayed. Its capture files were retained.");
            return saved;
        }
    }

    static long entryTime(JSONObject entry) {
        long earliest = parseTime(entry.optString("createdAt"));
        JSONArray media = entry.optJSONArray("media");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                JSONObject item = media.optJSONObject(i);
                if (item != null) {
                    earliest = Math.min(earliest, parseTime(item.optString("startedAt")));
                }
            }
        }
        return earliest;
    }

    static String tagText(JSONObject entry) {
        JSONArray tags = entry.optJSONArray("tags");
        ArrayList<String> values = new ArrayList<>();
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) {
                values.add("#" + tags.optString(i));
            }
        }
        return String.join("  ", values);
    }

    static int markerCount(JSONObject entry) {
        int count = 0;
        JSONArray media = entry.optJSONArray("media");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                JSONObject clip = media.optJSONObject(i);
                if (clip == null || !"audio".equals(clip.optString("kind"))) {
                    continue;
                }
                JSONArray markers = clip.optJSONArray("markers");
                if (markers != null) {
                    count += markers.length();
                }
            }
        }
        return count;
    }

    static boolean matchesNote(JSONObject entry, String searchQuery, String selectedTag, boolean markersOnly) {
        return matchesNote(entry, searchWords(searchQuery), selectedTag, markersOnly, null);
    }

    static String[] searchWords(String searchQuery) {
        String query = searchQuery.trim();
        if (query.isEmpty()) return NO_WORDS;
        String[] words = WORD_BREAK.split(query.toLowerCase(Locale.ROOT));
        return words.length < 2 ? words : new LinkedHashSet<>(Arrays.asList(words)).toArray(NO_WORDS);
    }

    static final class Filter {
        private final String[] words;
        private final String tag;
        private final boolean markersOnly;
        private final boolean newestFirst;

        Filter(String query, String tag, boolean markersOnly, boolean newestFirst) {
            this.words = searchWords(query);
            this.tag = tag;
            this.markersOnly = markersOnly;
            this.newestFirst = newestFirst;
        }

        boolean searchesText() { return words.length > 0; }

        boolean active() { return searchesText() || !tag.isEmpty() || markersOnly; }

        boolean narrows(Filter earlier) {
            if (earlier == null || newestFirst != earlier.newestFirst || !tag.equals(earlier.tag)
                    || markersOnly != earlier.markersOnly || words.length < earlier.words.length) return false;
            for (int i = 0; i < earlier.words.length; i++) {
                if (!words[i].startsWith(earlier.words[i])) return false;
            }
            return true;
        }

        List<JSONObject> apply(List<JSONObject> candidates, boolean alreadySorted, SearchText cache) {
            List<JSONObject> matches = new ArrayList<>(candidates);
            if (active()) matches.removeIf(entry -> !matchesNote(entry, words, tag, markersOnly, cache));
            if (!alreadySorted && !newestFirst) java.util.Collections.reverse(matches);
            return matches;
        }
    }

    static final class SearchText {
        private final Map<String, Match> fields = new IdentityHashMap<>();
        private volatile long remainingBytes;

        SearchText() {
            this(Runtime.getRuntime().maxMemory() / 16);
        }

        SearchText(long maximumBytes) {
            remainingBytes = maximumBytes;
        }

        private static final class Match {
            final String text;
            volatile String lowercase;
            String source;
            String word = "";
            int offset;

            Match(String text) { this.text = text; }
        }

        void prepare(List<JSONObject> notes) {
            for (JSONObject entry : notes) {
                if (Thread.currentThread().isInterrupted()) return;
                prepare(entry.optString("text"));
                JSONArray media = entry.optJSONArray("media");
                if (media == null) continue;
                for (int i = 0; i < media.length(); i++) {
                    if (Thread.currentThread().isInterrupted()) return;
                    JSONObject clip = media.optJSONObject(i);
                    if (clip == null || !"audio".equals(clip.optString("kind"))) continue;
                    prepare(completedTranscript(clip));
                }
            }
        }

        private void prepare(String value) {
            if (value.length() > TWO_LINE_PREVIEW_LIMIT && (long) value.length() * Character.BYTES <= remainingBytes)
                lowercase(field(value));
        }

        private synchronized Match field(String text) {
            return fields.computeIfAbsent(text, Match::new);
        }

        private String lowercase(Match match) {
            if (match.lowercase != null) return match.lowercase;
            String lower = match.text.toLowerCase(Locale.ROOT);
            synchronized (this) {
                if (match.lowercase != null) return match.lowercase;
                long size = lower == match.text ? 0 : (long) lower.length() * Character.BYTES;
                // Oversized fields still share one conversion across this query's terms.
                if (size > remainingBytes) fields.remove(match.text);
                else remainingBytes -= size;
                match.lowercase = lower;
            }
            return lower;
        }

        private static int find(String source, String word, int from) {
            if (word.length() == 1) return source.indexOf(word.charAt(0), from);
            return source.indexOf(word, from);
        }

        private boolean contains(Match previous, String word) {
            int from = word.startsWith(previous.word) ? previous.offset : 0;
            if (from < 0) return false;
            String ready = previous.lowercase;
            String source = ready == null ? previous.text : ready;
            int found = find(source, word, source == previous.source ? from : 0);
            if (found < 0 && ready == null) {
                // An earlier mixed-case hit may precede the first exact match.
                source = lowercase(previous);
                if (source != previous.text) found = find(source, word, 0);
            }
            previous.source = source;
            previous.word = word;
            previous.offset = found;
            return found >= 0;
        }
    }

    static boolean matchesNote(JSONObject entry, String[] words, String selectedTag, boolean markersOnly, SearchText cache) {
        if (markersOnly && markerCount(entry) == 0) {
            return false;
        }
        JSONArray tags = entry.optJSONArray("tags");
        if (!selectedTag.isEmpty() && !hasTag(tags, selectedTag)) return false;
        if (words.length == 0) {
            return true;
        }
        StringBuilder haystack = new StringBuilder(entryLabel(entry));
        if (tags != null) {
            for (int i = 0; i < tags.length(); i++) haystack.append(" #").append(tags.optString(i));
        }
        List<String> transcripts = null;
        JSONArray media = entry.optJSONArray("media");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                JSONObject clip = media.optJSONObject(i);
                if (clip == null || !"audio".equals(clip.optString("kind"))) {
                    continue;
                }
                String transcript = completedTranscript(clip);
                if (!transcript.isEmpty()) {
                    if (transcripts == null) transcripts = new ArrayList<>();
                    transcripts.add(transcript);
                }
                JSONArray markers = clip.optJSONArray("markers");
                if (markers != null) {
                    for (int m = 0; m < markers.length(); m++) {
                        JSONObject marker = markers.optJSONObject(m);
                        if (marker != null) {
                            haystack.append(' ').append(marker.optString("label"));
                        }
                    }
                }
            }
        }
        String searchable = haystack.toString().toLowerCase(Locale.ROOT);
        String body = entry.optString("text");
        SearchText.Match bodyMatch = null;
        String[] missing = null;
        int remaining = 0;
        for (String word : words) {
            if (searchable.contains(word)) continue;
            if (!body.isEmpty()) {
                if (cache == null) cache = new SearchText(0);
                if (bodyMatch == null) bodyMatch = cache.field(body);
                if (cache.contains(bodyMatch, word)) continue;
            }
            if (transcripts == null) return false;
            if (missing == null) missing = new String[words.length];
            missing[remaining++] = word;
        }
        if (remaining == 0) return true;
        if (cache == null) cache = new SearchText(0);
        for (String transcript : transcripts) {
            SearchText.Match field = cache.field(transcript);
            int unmatched = 0;
            for (int i = 0; i < remaining; i++) {
                if (!cache.contains(field, missing[i])) missing[unmatched++] = missing[i];
            }
            if (unmatched == 0) return true;
            remaining = unmatched;
        }
        return false;
    }

    private static String completedTranscript(JSONObject clip) {
        JSONObject transcript = clip.optJSONObject("transcript");
        return transcript != null && "complete".equals(transcript.optString("status")) ? transcript.optString("text") : "";
    }

    private static boolean hasTag(JSONArray tags, String selectedTag) {
        if (tags == null) return false;
        for (int i = 0; i < tags.length(); i++) {
            if (selectedTag.equalsIgnoreCase(tags.optString(i))) return true;
        }
        return false;
    }

    static String preview(JSONObject entry) {
        return excerpt(entry.optString("text"), TWO_LINE_PREVIEW_LIMIT, false);
    }

    private static String excerpt(String text, int limit, boolean firstLine) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) <= ' ') start++;
        while (end > start && text.charAt(end - 1) <= ' ') end--;
        int cut = Math.min(end, start + limit);
        if (firstLine) {
            for (int i = start; i <= cut && i < end; i++) {
                if (LINE_BREAKS.indexOf(text.charAt(i)) >= 0) return text.substring(start, i);
            }
        }
        if (cut == end) return text.substring(start, end);
        if (text.charAt(cut - 1) >= 128 || text.charAt(cut) >= 128 || text.charAt(cut) == '\n') {
            BreakIterator characters = BreakIterator.getCharacterInstance(Locale.ROOT);
            characters.setText(text.substring(start, Math.min(end, cut + Character.charCount(Character.MAX_CODE_POINT))));
            if (!characters.isBoundary(cut - start)) cut = start + characters.preceding(cut - start);
        }
        return text.substring(start, cut) + "…";
    }

    static String entryLabel(JSONObject entry) {
        String title = entry.optString("title").trim();
        if (!title.isEmpty()) {
            return title;
        }
        String note = excerpt(entry.optString("text"), AUTOMATIC_TITLE_LIMIT, true);
        if (!note.isEmpty()) return note;
        int audio = 0, photos = 0, video = 0;
        long duration = 0;
        JSONArray media = entry.optJSONArray("media");
        if (media != null) {
            for (int i = 0; i < media.length(); i++) {
                JSONObject item = media.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                switch (item.optString("kind")) {
                    case "audio":
                        audio++;
                        duration += item.optLong("durationMs");
                        break;
                    case "photo":
                        photos++;
                        break;
                    case "video":
                        video++;
                        break;
                    default:
                        break;
                }
            }
        }
        ArrayList<String> parts = new ArrayList<>();
        if (audio > 0) {
            parts.add("Audio " + duration(duration));
        }
        if (photos > 0) {
            parts.add(photos == 1 ? "Photo" : photos + " photos");
        }
        if (video > 0) {
            parts.add(video == 1 ? "Video" : video + " videos");
        }
        return parts.isEmpty() ? "Note" : String.join(" + ", parts);
    }

    static String duration(long milliseconds) {
        long seconds = Math.max(0, milliseconds / 1000);
        return seconds >= 3600
                ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60)
                : String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static long parseTime(String value) {
        try {
            return ProjectTime.parse(value).toEpochMilli();
        } catch (Exception ignored) {
            return 0;
        }
    }
}

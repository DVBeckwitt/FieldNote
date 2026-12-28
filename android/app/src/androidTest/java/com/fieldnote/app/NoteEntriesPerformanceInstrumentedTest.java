package com.fieldnote.app;

import static org.junit.Assert.*;

import android.os.Bundle;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Fixed synthetic notebook workload; optional timings are evidence, never a flaky speed gate. */
@RunWith(AndroidJUnit4.class)
public final class NoteEntriesPerformanceInstrumentedTest {
    private static final long BASE_TIME = Instant.parse("2026-11-05T10:00:00Z").toEpochMilli();
    private static volatile int resultSink;

    @Test public void multiWordTranscriptSearchWorksWithNoSpaceForAnotherCachedField() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        String[] words = new String[benchmark ? 64 : 12];
        StringBuilder transcript = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            words[i] = "station-" + i + ".";
            transcript.append("STATION-").append(i).append(". ");
        }
        while (transcript.length() < (benchmark ? 100_000 : 4_000)) transcript.append("RIVER DEPTH OBSERVATION. ");
        JSONObject audio = new JSONObject().put("kind", "audio").put("transcript",
                new JSONObject().put("status", "complete").put("text", transcript.toString()));
        JSONObject entry = new JSONObject().put("title", "Log").put("media", new JSONArray().put(audio));
        NoteEntries.SearchText cache = new NoteEntries.SearchText(0);
        cache.prepare(Collections.singletonList(entry));
        assertTrue(NoteEntries.matchesNote(entry, words, "", false, cache));
        if (benchmark) {
            Bundle result = new Bundle();
            result.putString("uncachedSearchNs", measure(() -> {
                assertTrue(NoteEntries.matchesNote(entry, words, "", false, cache));
                return words.length;
            }).toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
        }
        words[words.length - 1] = "unavailable";
        assertFalse(NoteEntries.matchesNote(entry, words, "", false, cache));
    }

    @Test public void largeNotebookKeepsOrderReferencesAndSearchResults() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        for (int count : new int[]{100, 1000}) {
            JSONObject project = fixture(count);
            String before = project.toString();
            List<JSONObject> ascending = NoteEntries.snapshot(project, null, false);
            List<JSONObject> descending = NoteEntries.snapshot(project, null, true);
            assertEquals(count, ascending.size());
            for (int i = 0; i < count; i++) {
                assertEquals("entry-" + i, ascending.get(i).getString("id"));
                assertSame("Sorting retains the exact original entry objects", ascending.get(i), descending.get(count - 1 - i));
                JSONObject entry = ascending.get(i);
                assertTrue(NoteEntries.matchesNote(entry, " \t\r\n", "", false));
                assertEquals(i % 7 == 0, NoteEntries.matchesNote(entry, "needle", "", false));
                assertEquals(i % 2 == 0, NoteEntries.matchesNote(entry, "", "LAB", false));
                assertEquals(i % 3 == 0, NoteEntries.matchesNote(entry, "", "", true));
                assertEquals(i % 6 == 0, NoteEntries.matchesNote(entry, " \t", "lab", true));
                assertEquals(i % 3 == 0, NoteEntries.matchesNote(entry, "calibration", "", false));
                assertFalse(NoteEntries.matchesNote(entry, "not-present", "", false));
            }
            assertEquals(before, project.toString());
            if (benchmark) {
                JSONObject timings = new JSONObject().put("entries", count).put("warmups", 2).put("samples", 7)
                        .put("snapshotNs", measure(() -> checksum(NoteEntries.snapshot(project, null, true))))
                        .put("emptyFilterNs", measure(() -> filterCount(ascending, "")))
                        .put("textFilterNs", measure(() -> filterCount(ascending, "needle")));
                Bundle report = new Bundle();
                report.putString("fieldnoteBenchmark", timings.toString());
                InstrumentationRegistry.getInstrumentation().sendStatus(0, report);
            }
        }
    }

    @Test public void projectTimesMatchPlatformParsingAndRejection() {
        Random random = new Random(31747);
        for (int i = 0; i < 2500; i++) {
            long seconds = random.nextLong() % 60_000_000_000L;
            Instant expected = Instant.ofEpochSecond(seconds, (i % 2 == 0 ? 0 : random.nextInt(1000)) * 1_000_000L);
            String stamp = expected.toString();
            assertEquals(stamp, expected, ProjectTime.parse(stamp));
        }
        for (String stamp : new String[]{
                "0000-01-01T00:00:00Z", "9999-12-31T23:59:59.999Z", "1900-02-29T23:59:59Z",
                "2000-02-29T00:00:00.001Z", "1969-12-31T23:59:59.999Z", "2000-02-28T24:00:00Z",
                "2016-12-31T23:59:60Z", "2023-04-31T13:01:02Z", "2023-11-07T12:61:30.123Z",
                "2020-05-25T10:12:34.000Z", "2020-05-25T10:12:34.123456789Z",
                "2007-12-03T10:15:30+01:00", "2007-12-03t10:15:30z", "2024-04-05T10:15:30.01Z",
                "+10000-01-01T00:00:00Z", "-0001-01-01T00:00:00Z", "", "not-a-time"}) {
            assertPlatformTime(stamp);
        }
        for (String base : new String[]{"2024-02-29T23:45:56Z", "2024-02-29T23:45:56.007Z"}) {
            for (int i = 0; i < base.length(); i++) {
                for (char c : "019X +:.,٢".toCharArray())
                    assertPlatformTime(base.substring(0, i) + c + base.substring(i + 1));
            }
        }
    }

    private static void assertPlatformTime(String stamp) {
        Instant expected;
        try { expected = Instant.parse(stamp); }
        catch (java.time.DateTimeException invalid) {
            assertThrows(stamp, java.time.DateTimeException.class, () -> ProjectTime.parse(stamp));
            return;
        }
        assertEquals(stamp, expected, ProjectTime.parse(stamp));
    }

    @Test public void queuedCapturesReuseTextButKeepEveryMutableFieldIndependent() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        int count = benchmark ? 1000 : 20;
        JSONObject project = fixture(count);
        JSONArray entries = project.getJSONArray("entries");
        JSONObject source = entries.getJSONObject(count - 1);
        StringBuilder text = new StringBuilder();
        while (text.length() < (benchmark ? 100_000 : 2048)) text.append("Δ station / \"sample\" 🏔\n");
        String body = text.substring(0, text.lastIndexOf("\n"));
        source.put("text", body);
        JSONArray nested = new JSONArray().put(new JSONObject().put("notes", body))
                .put(JSONObject.NULL).put(new JSONArray().put(true).put(7.25));
        source.put("futureDetails", nested);
        JSONArray staged = new JSONArray();
        for (int i = 0; i < (benchmark ? 128 : 6); i++) {
            JSONObject original = entries.getJSONObject(count - 1 - i);
            if (i > 0 && i < 32) original.put("text", body.substring(0, body.indexOf("\n", body.length() / 4)));
            JSONObject incoming = new JSONObject().put("id", "queued-" + i).put("kind", "audio")
                    .put("startedAt", original.getString("createdAt"))
                    .put("markers", new JSONArray().put(new JSONObject().put("label", "Depth " + i)));
            staged.put(new JSONObject().put("id", original.getString("id")).put("media", new JSONArray().put(incoming)));
        }
        JSONArray single = new JSONArray().put(staged.getJSONObject(0));
        if (benchmark) {
            Bundle times = new Bundle();
            times.putString("savedOnlyNs", measure(() -> checksum(NoteEntries.snapshot(project, null, true))).toString());
            times.putString("oneQueuedNs", measure(() -> checksum(NoteEntries.snapshot(project, single, true))).toString());
            times.putString("manyQueuedNs", measure(() -> checksum(NoteEntries.snapshot(project, staged, true))).toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, times);
        }
        List<JSONObject> shown = NoteEntries.snapshot(project, staged, true);
        assertEquals(count, shown.size());
        int merged = 0;
        JSONObject target = null;
        for (JSONObject row : shown) {
            if (row.optBoolean("_pending")) merged++;
            if (row.getString("id").equals(source.getString("id"))) target = row;
        }
        assertEquals(staged.length(), merged);
        assertNotNull(target);
        JSONArray media = target.getJSONArray("media");
        assertEquals(source.getJSONArray("media").length() + 1, media.length());
        JSONObject queued = media.getJSONObject(media.length() - 1);
        assertEquals("queued-0", queued.getString("id"));
        queued.getJSONArray("markers").getJSONObject(0).put("label", "changed");
        assertEquals("Depth 0", staged.getJSONObject(0).getJSONArray("media").getJSONObject(0)
                .getJSONArray("markers").getJSONObject(0).getString("label"));
        JSONArray details = target.getJSONArray("futureDetails");
        assertTrue(details.isNull(1));
        assertEquals(7.25, details.getJSONArray(2).getDouble(1), 0);
        details.getJSONObject(0).put("notes", "changed");
        details.getJSONArray(2).put(false);
        assertEquals(body, nested.getJSONObject(0).getString("notes"));
        assertEquals(2, nested.getJSONArray(2).length());
        assertTrue("A capture should not allocate another long immutable string", body == target.getString("text"));
    }

    @Test public void equalCaptureTimesKeepStableOrderInBothDirections() throws Exception {
        String time = Instant.ofEpochMilli(BASE_TIME).toString();
        JSONObject first = new JSONObject().put("id", "first").put("createdAt", time);
        JSONObject second = new JSONObject().put("id", "second").put("createdAt", time);
        JSONObject project = new JSONObject().put("entries", new JSONArray().put(first).put(second).put(first));
        assertEquals(Arrays.asList(first, second, first), NoteEntries.snapshot(project, null, false));
        assertEquals(Arrays.asList(first, second, first), NoteEntries.snapshot(project, null, true));
        project.getJSONArray("entries").put(new JSONObject().put("id", "third").put("createdAt", time));
        assertEquals("third", NoteEntries.snapshot(project, null, true).get(0).getString("id"));
        assertSame(second, NoteEntries.snapshot(project, null, false).get(1));
    }

    private static JSONObject fixture(int count) throws Exception {
        ArrayList<JSONObject> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            long firstCapture = BASE_TIME + i * 1000L;
            JSONArray media = new JSONArray();
            for (int m = 0; m <= i % 3; m++) {
                JSONObject original = new JSONObject().put("id", "original-" + i + "-" + m)
                        .put("kind", m == 0 ? "audio" : m == 1 ? "photo" : "video")
                        .put("startedAt", Instant.ofEpochMilli(firstCapture + m * 300L).toString())
                        .put("durationMs", m == 0 ? 5000L : 0L);
                if (m == 0 && i % 3 == 0)
                    original.put("markers", new JSONArray().put(new JSONObject().put("label", "Calibration start")));
                media.put(original);
            }
            entries.add(new JSONObject().put("id", "entry-" + i)
                    .put("createdAt", Instant.ofEpochMilli(firstCapture + 2000L).toString())
                    .put("title", "Trial " + i).put("text", "Apparatus observation: temperature stable. "
                            + "The original files and their timestamps remain separate. " + (i % 7 == 0 ? "Needle alignment." : "Position checked."))
                    .put("tags", new JSONArray().put(i % 2 == 0 ? "lab" : "field").put("trial"))
                    .put("media", media));
        }
        Collections.shuffle(entries, new Random(23061));
        JSONArray values = new JSONArray();
        for (JSONObject entry : entries) values.put(entry);
        return new JSONObject().put("entries", values);
    }

    private static int filterCount(List<JSONObject> entries, String query) {
        int matches = 0;
        for (JSONObject entry : entries) if (NoteEntries.matchesNote(entry, query, "", false)) matches++;
        return matches;
    }

    private static int checksum(List<JSONObject> entries) {
        int value = 1;
        for (JSONObject entry : entries) value = 31 * value + entry.optString("id").hashCode();
        return value;
    }

    private static JSONArray measure(Work work) {
        for (int i = 0; i < 2; i++) resultSink = work.run();
        JSONArray samples = new JSONArray();
        for (int i = 0; i < 7; i++) {
            long started = SystemClock.elapsedRealtimeNanos();
            resultSink = work.run();
            samples.put(SystemClock.elapsedRealtimeNanos() - started);
        }
        return samples;
    }

    private interface Work { int run(); }
}

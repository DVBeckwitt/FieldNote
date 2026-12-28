package com.fieldnote.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.UUID;

import static org.junit.Assert.*;

/** Draft completion races across overlay hosts; no project files or capture hardware are used. */
@RunWith(AndroidJUnit4.class)
public final class FloatingTextDraftInstrumentedTest {
    private static final String DRAFT_KEY = "floating_text_draft";
    private static final Uri PROJECT = Uri.parse("content://com.fieldnote.app.test/document/draft-project.zip");
    private final String fixtureName = "floating-draft-test-" + UUID.randomUUID();
    private SharedPreferences preferences;

    @Before public void createIsolatedPreferences() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        preferences = context.getSharedPreferences(fixtureName, Context.MODE_PRIVATE);
        assertTrue(preferences.edit().clear().commit());
    }

    @After public void clearIsolatedPreferences() {
        if (preferences != null) {
            assertTrue(preferences.edit().clear().commit());
            assertTrue(InstrumentationRegistry.getInstrumentation().getTargetContext().deleteSharedPreferences(fixtureName));
        }
    }

    @Test public void oldSubmissionCompletionCannotDiscardReopenedEditedDraft() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft oldHost = new FloatingTextDraft(preferences);
            String submitted = write(oldHost, "same-entry", "Submitted text");

            FloatingTextDraft reopenedHost = new FloatingTextDraft(preferences);
            assertEquals(submitted, reopenedHost.read(PROJECT));
            String newerRevision = write(reopenedHost, "same-entry", "Edited after reopening");

            oldHost.discard(PROJECT, submitted);

            assertEquals("An older save must leave the newer draft intact", newerRevision, reopenedHost.read(PROJECT));
            assertEquals("Edited after reopening", textOf(reopenedHost.read(PROJECT)));
        });
    }

    @Test public void reopeningSameTextStillProtectsDraftFromEarlierSubmission() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft oldHost = new FloatingTextDraft(preferences);
            String submitted = write(oldHost, "same-entry", "Unchanged restored text");

            FloatingTextDraft reopenedHost = new FloatingTextDraft(preferences);
            String reopenedRevision = write(reopenedHost, "same-entry", "Unchanged restored text");
            assertNotEquals("Reopening establishes a new draft revision even when its text is identical",
                    submitted, reopenedRevision);

            oldHost.discard(PROJECT, submitted);

            assertEquals(reopenedRevision, reopenedHost.read(PROJECT));
            assertEquals("Unchanged restored text", textOf(reopenedHost.read(PROJECT)));
        });
    }

    @Test public void matchingSubmissionCompletionDiscardsItsDraft() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft host = new FloatingTextDraft(preferences);
            String submitted = write(host, "saved-entry", "Saved text");
            assertTrue(preferences.contains(DRAFT_KEY));

            host.discard(PROJECT, submitted);

            assertFalse("The completed current revision no longer needs recovery", preferences.contains(DRAFT_KEY));
            assertNull(host.read(PROJECT));
            assertNull(new FloatingTextDraft(preferences).read(PROJECT));
        });
    }

    @Test public void aDamagedProjectSlotDoesNotReplaceAnotherDraftOrBlockFutureRecovery() throws Exception {
        String scoped = DRAFT_KEY + ":" + PROJECT;
        String damaged = new JSONObject().put("project", PROJECT.toString()).put("entry", "older")
                .put("text", false).toString();
        assertTrue(preferences.edit().putString(DRAFT_KEY, "unreadable").putString(scoped, damaged).commit());
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft host = new FloatingTextDraft(preferences);
            String saved = write(host, "newer", "A new observation");
            FloatingTextDraft reopened = new FloatingTextDraft(preferences);
            assertEquals(saved, reopened.read(PROJECT));
            reopened.discard(PROJECT, saved);
            assertNull(host.read(PROJECT));
        });
        assertEquals("unreadable", preferences.getString(DRAFT_KEY, null));
        assertEquals(damaged, preferences.getString(scoped, null));
        assertEquals(2, preferences.getAll().size());
    }

    @Test public void typedDraftRoundTripsThroughTheFullNoteLimit() {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        for (int size : new int[] {256, 8_192, 100_000}) {
            String pattern = "Readings at 3 °C\n\"West\" \\ path / β\t🧪\n";
            StringBuilder text = new StringBuilder(size);
            while (text.length() + pattern.length() < size - 9) text.append(pattern);
            while (text.length() < size - 9) text.append('x');
            JSONArray timings = new JSONArray();
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                FloatingTextDraft editor = new FloatingTextDraft(preferences);
                FloatingTextDraft.Editor input = editor.edit(PROJECT, "draft-project", "typed");
                String previous = change(input, text.toString(), 0);
                for (int i = 0; i < 9; i++) {
                    String value = text.append(i).toString();
                    long start = SystemClock.elapsedRealtimeNanos();
                    String revision = change(input, value, value.length() - 1);
                    long elapsed = SystemClock.elapsedRealtimeNanos() - start;
                    if (i >= 2) timings.put(elapsed);
                    editor.discard(PROJECT, previous);
                    assertEquals(revision, editor.read(PROJECT));
                    previous = revision;
                }
                assertEquals(size, text.length());
                String restored = new FloatingTextDraft(preferences).read(PROJECT);
                assertEquals(text.toString(), textOf(restored));
                editor.discard(PROJECT, restored);
                assertNull(editor.read(PROJECT));
            });
            if (benchmark) {
                Bundle result = new Bundle();
                result.putString("draft" + size + "Ns", timings.toString());
                InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
            }
        }
    }

    @Test public void editedJsonRemainsReadableAcrossQuotesNewlinesAndReplacements() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft host = new FloatingTextDraft(preferences);
            FloatingTextDraft.Editor editor = host.edit(PROJECT, null, "recovered \"entry\"");
            String value = "";
            String previous = null;
            for (String suffix : new String[]{"\n", "/\\", "\"},\"entry\":\"not a field", "🧪", "\u0000", "\t", "β"}) {
                int start = value.length();
                value += suffix;
                String revision = change(editor, value, start);
                assertNotEquals(previous, revision);
                assertEquals(value, textOf(host.read(PROJECT)));
                try {
                    JSONObject parsed = new JSONObject(revision);
                    assertTrue(parsed.getBoolean("newCopy"));
                    assertFalse(parsed.has("projectId"));
                    assertEquals("recovered \"entry\"", parsed.getString("entry"));
                    assertEquals(PROJECT.toString(), parsed.getString("project"));
                } catch (JSONException error) { throw new AssertionError(error); }
                previous = revision;
            }
            assertEquals("Changed", textOf(change(editor, "Changed", 0)));
            assertEquals("Change", textOf(change(editor, "Change", 6)));
            assertEquals("Charge", textOf(change(editor, "Charge", 3)));
            assertEquals("Charge!", textOf(change(editor, "Charge!", 6)));
            editor.discard();
            assertNull(host.read(PROJECT));
        });
    }

    @Test public void completingOneProjectCannotDiscardAnotherEvenWhenEntryIdsMatch() {
        Uri second = Uri.withAppendedPath(PROJECT, "other");
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            FloatingTextDraft first = new FloatingTextDraft(preferences);
            FloatingTextDraft next = new FloatingTextDraft(preferences);
            String submitted = write(first, "same-entry", "From A");
            try {
                FloatingTextDraft.Editor other = next.edit(second, "second", "same-entry");
                String secondRevision = other.changed("From B", 0);
                assertEquals(submitted, next.read(PROJECT));
                first.discard(PROJECT, submitted);
                assertNull(first.read(PROJECT));
                assertEquals(secondRevision, new FloatingTextDraft(preferences).read(second));
                String newest = other.changed("Updated B", 0);
                first.discard(second, secondRevision);
                assertEquals(newest, first.read(second));
                next.discard(second, newest);
                assertNull(first.read(second));
            } catch (JSONException failure) { throw new AssertionError(failure); }
        });
    }

    private static String write(FloatingTextDraft drafts, String entry, String text) {
        return change(drafts.edit(PROJECT, "draft-project", entry), text, 0);
    }

    private static String change(FloatingTextDraft.Editor editor, String text, int start) {
        try { return editor.changed(text, start); }
        catch (JSONException error) { throw new AssertionError("Could not prepare draft", error); }
    }

    private static String textOf(String serialized) {
        try { return new JSONObject(serialized).getString("text"); }
        catch (JSONException error) { throw new AssertionError("Draft must retain readable text", error); }
    }
}

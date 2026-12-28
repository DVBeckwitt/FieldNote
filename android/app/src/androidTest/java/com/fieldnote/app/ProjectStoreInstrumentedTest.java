package com.fieldnote.app;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Storage-contract tests use byte fixtures, not claims of encoded camera/audio validation. */
@RunWith(AndroidJUnit4.class)
public final class ProjectStoreInstrumentedTest {
    private Context context;
    private ProjectStore store;
    private File fixtureRoot;
    private Uri fixtureTree;
    private SharedPreferences bookmarks;
    private Map<String, ?> previousBookmarks;
    private final List<File> pendingFiles = new ArrayList<>();
    private final List<Uri> ownedArchives = new ArrayList<>();

    @Before public void setUp() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        store = new ProjectStore(context);
        bookmarks = context.getSharedPreferences("fieldnote-folders", Context.MODE_PRIVATE);
        previousBookmarks = bookmarks.getAll();
        TestDocumentsProvider.clearFailures();
        String name = "instrumentation-" + UUID.randomUUID();
        File base = TestDocumentsProvider.rootDirectory(context);
        assertTrue(base.isDirectory() || base.mkdirs());
        fixtureRoot = new File(base, name);
        assertTrue(fixtureRoot.mkdir());
        fixtureTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "root:" + name);
    }

    @After public void tearDown() throws Exception {
        TestDocumentsProvider.clearFailures();
        if (bookmarks != null) {
            SharedPreferences.Editor editor = bookmarks.edit().clear();
            for (Map.Entry<String, ?> entry : previousBookmarks.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof String) editor.putString(entry.getKey(), (String) value);
                else if (value instanceof Boolean) editor.putBoolean(entry.getKey(), (Boolean) value);
                else if (value instanceof Long) editor.putLong(entry.getKey(), (Long) value);
                else if (value instanceof Integer) editor.putInt(entry.getKey(), (Integer) value);
                else if (value instanceof Float) editor.putFloat(entry.getKey(), (Float) value);
            }
            assertTrue(editor.commit());
        }
        for (File file : pendingFiles) {
            deleteOwnPending(file);
            deleteOwnPending(new File(file.getPath() + ".json"));
            deleteOwnPending(new File(file.getPath() + ".json.bak"));
            deleteOwnPending(new File(file.getPath() + ".json.new"));
        }
        for (Uri archive : ownedArchives) deleteOwnPublication(archive);
        if (fixtureRoot != null) deleteFixtureTree(fixtureRoot);
    }

    @Test public void creatingAnotherProjectAtAMovedFinishedPathStartsItOpen() throws Exception {
        Uri first = store.createWorkingProject(fixtureTree, "Field season");
        String priorId = store.knownProjectId(first);
        byte[] firstPhoto = encodedPhoto(0xff985611);
        long at = System.currentTimeMillis();
        JSONObject original = saveFixture(first, "original", "photo", firstPhoto, at, at);
        assertEquals(first, store.finishWorkingProject(first));
        File former = new File(fixtureRoot, "Field season");
        File moved = new File(fixtureRoot, "Last season");
        Files.move(former.toPath(), moved.toPath());
        byte[] lastIndex = readFile(new File(moved, "index.json"));
        Uri second = store.createWorkingProject(fixtureTree, "Field season");
        assertEquals(first, second);
        assertNotEquals(priorId, store.knownProjectId(second));
        assertEquals(second, store.currentProject());
        assertEquals(0, store.readProject(second).getJSONArray("entries").length());
        byte[] secondPhoto = encodedPhoto(0xff132487);
        JSONObject current = saveFixture(second, "current", "photo", secondPhoto, at + 1, at + 1);
        assertArrayEquals(secondPhoto, bytes(store.mediaUri(second, current.getString("path"))));
        assertEquals(second, store.finishWorkingProject(second));
        assertNull(store.currentProject());
        assertArrayEquals(lastIndex, readFile(new File(moved, "index.json")));
        assertArrayEquals(firstPhoto, readFile(new File(moved, original.getString("path"))));
    }

    @Test public void finishKeepsTheSameFolderAndCanBeReopenedForEdits() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri working = store.createWorkingProject(fixtureTree, "Working round trip");
        assertEquals(working, store.currentProject());
        assertFalse(store.isArchive(working));
        assertWorkingFolderHasIndexAndMedia(working);
        assertEquals(0, exportedZipCount());

        long capturedAt = Instant.parse("2026-11-09T18:00:00Z").toEpochMilli();
        String entryId = UUID.randomUUID().toString();
        byte[] firstPhoto = encodedPhoto(0xff253d66);
        JSONObject original = saveFixture(working, entryId, "photo", firstPhoto, capturedAt, capturedAt);
        store.updateEntry(working, entryId, "Original note", "Before finishing");
        String originalPath = original.getString("path");
        assertArrayEquals(firstPhoto, bytes(store.mediaUri(working, originalPath)));
        assertEquals(0, exportedZipCount());

        Uri finished = store.finishWorkingProject(working);
        assertEquals(working, finished);
        assertFalse(store.isArchive(finished));
        assertTrue(store.isWorkingProject(working));
        assertTrue(store.projects().contains(working));
        assertNull(store.currentProject());
        assertNull(store.lastCreatedProject());
        assertEquals(finished, store.finishWorkingProject(working));
        assertEquals(0, exportedZipCount());
        assertArrayEquals(firstPhoto, bytes(store.mediaUri(finished, originalPath)));
        JSONObject exported = entryById(store.readProject(finished), entryId);
        assertEquals("Before finishing", exported.getString("text"));
        assertEquals(sha256(firstPhoto), exported.getJSONArray("media").getJSONObject(0).getString("sha256"));
        assertThrows(IOException.class, () -> store.updateEntry(finished, entryId, "Closed", "Open it before editing"));

        store.setCurrentProject(finished);
        assertEquals(finished, store.currentProject());
        assertWorkingFolderHasIndexAndMedia(finished);
        store.updateEntry(finished, entryId, "Edited note", "After reopening");
        byte[] secondPhoto = encodedPhoto(0xff305e48);
        JSONObject additional = saveFixture(finished, entryId, "photo", secondPhoto, capturedAt + 4_000L,
                capturedAt + 4_000L);

        assertEquals(finished, store.finishWorkingProject(finished));
        assertNull(store.currentProject());
        assertEquals(0, exportedZipCount());
        JSONObject edited = entryById(store.readProject(finished), entryId);
        assertEquals("After reopening", edited.getString("text"));
        assertEquals(2, edited.getJSONArray("media").length());
        assertEquals(original.getString("startedAt"), edited.getJSONArray("media").getJSONObject(0)
                .getString("startedAt"));
        assertArrayEquals(firstPhoto, bytes(store.mediaUri(finished, originalPath)));
        assertArrayEquals(secondPhoto, bytes(store.mediaUri(finished, additional.getString("path"))));
    }

    @Test public void captureRetryPublishesTheCommittedIndexAfterItsFirstReadFailed() throws Exception {
        verifyCommittedRetry(true);
    }

    @Test public void editRetryPublishesTheCommittedIndexAfterItsFirstReadFailed() throws Exception {
        verifyCommittedRetry(false);
    }

    private void verifyCommittedRetry(boolean capture) throws Exception {
        ProjectStore queue = isolatedQueue();
        Uri project = queue.createWorkingProject(fixtureTree, "Committed retry");
        Uri pending = DocumentsContract.buildDocumentUriUsingTree(project,
                DocumentsContract.getDocumentId(project) + "/index.pending.json");
        AtomicInteger reads = TestDocumentsProvider.monitorReads(pending, 1);
        byte[] photo = encodedPhoto(0xff253d66);
        if (capture) {
            File file = queue.newPendingFile("photo");
            writeFile(file, photo);
            long at = System.currentTimeMillis();
            assertThrows(IOException.class, () -> queue.saveCapture(project, "observation", "photo", file,
                    at, at, fixtureMetadata(), "complete"));
            assertArrayEquals(photo, readFile(file));
        } else {
            assertThrows(IOException.class, () -> queue.saveText(project, "observation", "A retained edit", fixtureMetadata()));
        }
        assertEquals(1, reads.get());
        assertEquals(1, queue.pendingCount());
        assertEquals(0, queue.readCachedProject(project).getJSONArray("entries").length());
        long generation = ProjectStore.publicationGeneration();
        assertEquals(1, queue.retryPending());
        assertEquals(0, queue.pendingCount());
        JSONObject cached = queue.readCachedProject(project);
        assertEquals("The retried entry is immediately available offline", 1, cached.getJSONArray("entries").length());
        assertTrue("The open notebook must learn about this publication", ProjectStore.publicationGeneration() > generation);
        assertEquals(cached.toString(), queue.readProject(project).toString());
        JSONObject saved = entryById(cached, "observation");
        if (capture) {
            assertEquals(1, saved.getJSONArray("media").length());
            String path = saved.getJSONArray("media").getJSONObject(0).getString("path");
            assertArrayEquals(photo, bytes(queue.mediaUri(project, path)));
        } else assertEquals("A retained edit", saved.getString("text"));
        assertEquals(0, queue.retryPending());
    }

    private AudioTranscriptionJob.Request queuedTranscript() throws Exception {
        File[] requests = new File(fixtureRoot, "pending-transcripts").listFiles(file -> file.getName().endsWith(".json"));
        assertNotNull(requests);
        assertEquals(1, requests.length);
        var read = AudioTranscriptionJob.class.getDeclaredMethod("read", File.class);
        read.setAccessible(true);
        return (AudioTranscriptionJob.Request) read.invoke(null, requests[0]);
    }

    @Test public void slowTranscriptionInputDoesNotBlockNoteEditsOrAttachToChangedAudio() throws Exception {
        ProjectStore queue = isolatedQueue();
        Uri project = queue.createWorkingProject(fixtureTree, "Slow audio");
        File original = queue.newPendingFile("audio");
        byte[] samples = new byte[]{1, 2, 3, 4};
        writeFile(original, samples);
        long now = System.currentTimeMillis();
        JSONObject audio = queue.saveCapture(project, "entry", "audio", original, now, now + 1000, fixtureMetadata(), "complete");
        AudioTranscriptionJob.Request request = queuedTranscript();
        Uri source = queue.mediaUri(project, audio.getString("path"));
        File output = new File(fixtureRoot, "input.m4a");
        CountDownLatch reading = new CountDownLatch(1), resume = new CountDownLatch(1);
        TestDocumentsProvider.monitorReads(source, 0, () -> {
            reading.countDown();
            try { assertTrue(resume.await(20, TimeUnit.SECONDS)); }
            catch (InterruptedException stopped) { throw new AssertionError(stopped); }
        });
        var workers = Executors.newFixedThreadPool(2);
        try {
            var copy = workers.submit(() -> queue.copyTranscriptInput(request, output));
            assertTrue("Transcription should open the original", reading.await(10, TimeUnit.SECONDS));
            var edit = workers.submit(() -> queue.updateEntry(project, "entry", "Revised during audio read", null));
            edit.get(5, TimeUnit.SECONDS);
            assertFalse(copy.isDone());
            resume.countDown();
            assertTrue(copy.get(10, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
            workers.shutdown();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertArrayEquals(samples, readFile(output));
        assertEquals("Revised during audio read", entryById(queue.readProject(project), "entry").getString("title"));
        File media = new File(new File(fixtureRoot, "Slow audio"), audio.getString("path"));
        assertArrayEquals(samples, readFile(media));
        writeFile(media, new byte[]{4, 3, 2, 1});
        assertThrows(IOException.class, () -> queue.copyTranscriptInput(request, output));
        assertEquals("pending", firstTranscript(queue.readProject(project)).getString("status"));
    }

    @Test public void aCompletedTranscriptionRetryRefreshesTheOfflineCopyOnlyForTheSameOriginal() throws Exception {
        ProjectStore queue = isolatedQueue();
        Uri project = queue.createWorkingProject(fixtureTree, "Transcript retry");
        File original = queue.newPendingFile("audio");
        writeFile(original, new byte[]{1, 2, 3});
        long at = System.currentTimeMillis();
        queue.saveCapture(project, "entry", "audio", original, at, at + 1000, fixtureMetadata(), "complete");
        AudioTranscriptionJob.Request request = queuedTranscript();
        File mirror = new File(fixtureRoot, "Transcript retry/index.pending.json");
        assertInsideFixture(mirror);
        byte[] pending = readFile(mirror);
        assertArrayEquals(pending, readFile(new File(fixtureRoot, "Transcript retry/index.json")));
        assertTrue(mirror.delete());
        Uri next = DocumentsContract.buildDocumentUriUsingTree(project, DocumentsContract.getDocumentId(project) + "/index.pending.json");
        TestDocumentsProvider.monitorReads(next, 1);
        JSONObject result = new JSONObject().put("status", "complete").put("text", "A verified result");
        assertThrows(IOException.class, () -> queue.saveTranscript(request, result));
        byte[] committed = readFile(mirror);
        assertEquals("pending", firstTranscript(queue.readCachedProject(project)).getString("status"));
        queue.saveTranscript(request, new JSONObject().put("status", "failed"));
        assertArrayEquals(committed, readFile(mirror));
        assertEquals("A verified result", firstTranscript(queue.readCachedProject(project)).getString("text"));

        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File cache = new File(fixtureRoot, "project-index/" + key + ".json");
        writeFile(cache, pending);
        File unused = new File(fixtureRoot, "input.m4a");
        assertFalse(queue.copyTranscriptInput(request, unused));
        assertFalse(unused.exists());
        assertEquals("A verified result", firstTranscript(queue.readCachedProject(project)).getString("text"));
        JSONObject changed = new JSONObject(new String(committed, StandardCharsets.UTF_8));
        entryById(changed, "entry").getJSONArray("media").getJSONObject(0).put("sha256", sha256(new byte[]{4, 5, 6}));
        writeFile(mirror, changed.toString().getBytes(StandardCharsets.UTF_8));
        queue.saveTranscript(request, result);
        assertFalse(queue.copyTranscriptInput(request, unused));
        assertArrayEquals(committed, readFile(cache));
    }

    private JSONObject firstTranscript(JSONObject index) throws Exception {
        return entryById(index, "entry").getJSONArray("media").getJSONObject(0).getJSONObject("transcript");
    }

    @Test public void indexedRetryKeepsLocalOriginalUntilTheFolderBytesMatch() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Pending retry");
        String entryId = UUID.randomUUID().toString();
        byte[] photo = encodedPhoto(0xff253d66);
        long at = System.currentTimeMillis();
        JSONObject media = saveFixture(working, entryId, "photo", photo, at, at);
        File pending = pendingFiles.get(0);
        File external = new File(new File(fixtureRoot, "Pending retry"), media.getString("path"));
        Files.copy(external.toPath(), pending.toPath());
        byte[] changed = photo.clone();
        changed[changed.length / 2] ^= 1;
        writeFile(external, changed);
        assertThrows(IOException.class, () -> store.saveCapture(working, entryId, "photo", pending,
                at, at, fixtureMetadata(), "complete"));
        assertArrayEquals(photo, readFile(pending));
        assertArrayEquals(changed, readFile(external));
        assertTrue(new File(pending.getPath() + ".json").isFile());
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(photo, readFile(pending));
        writeFile(external, photo);
        assertEquals(1, store.retryPending());
        assertFalse(pending.exists());
        assertArrayEquals(photo, readFile(external));
        assertEquals(1, entryById(store.readProject(working), entryId).getJSONArray("media").length());
    }

    @Test public void indexedRetryRestoresAMissingOriginalWithoutDuplicatingTheEntry() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Restore original");
        String entryId = UUID.randomUUID().toString();
        byte[] photo = encodedPhoto(0xff253d66);
        long at = System.currentTimeMillis();
        JSONObject media = saveFixture(working, entryId, "photo", photo, at, at);
        File pending = pendingFiles.get(0);
        File external = new File(new File(fixtureRoot, "Restore original"), media.getString("path"));
        String before = store.readProject(working).toString();
        assertInsideFixture(external);
        Files.move(external.toPath(), pending.toPath());
        File sibling = new File(external.getPath() + ".pending");
        byte[] unrelated = new byte[]{3, 1, 4};
        writeFile(sibling, unrelated);
        store.saveCapture(working, entryId, "photo", pending, at, at, fixtureMetadata(), "complete");
        assertArrayEquals(photo, readFile(external));
        assertArrayEquals(unrelated, readFile(sibling));
        assertFalse(pending.exists());
        assertEquals(before, store.readProject(working).toString());
    }

    @Test public void rejectedCaptureIndexDoesNotLeaveUnindexedMediaInTheFolder() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Index preflight");
        File directory = new File(fixtureRoot, "Index preflight");
        File index = new File(directory, "index.json");
        byte[] before = readFile(index);
        byte[] photo = encodedPhoto(0xff674382);
        File original = fixtureFile("photo", photo);
        JSONObject metadata = new JSONObject();
        JSONObject nested = metadata;
        for (int i = 0; i < ProjectJson.MAX_DEPTH - 4; i++) {
            JSONObject child = new JSONObject();
            nested.put("child", child);
            nested = child;
        }
        long at = System.currentTimeMillis();
        assertThrows(ProjectJson.LimitExceededException.class, () -> store.saveCapture(project, "photo", "photo",
                original, at, at, metadata, "complete"));
        assertArrayEquals(before, readFile(index));
        assertArrayEquals(photo, readFile(original));
        assertTrue(new File(original.getPath() + ".json").isFile());
        assertEquals(0, new File(directory, "media").list().length);
    }

    @Test public void failedMediaRenamesDoNotAccumulateCopiesOrDeleteUnrelatedFiles() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Media retry");
        File media = new File(fixtureRoot, "Media retry/media");
        File unrelated = new File(media, "unrelated.pending");
        byte[] keep = {4, 5, 6};
        writeFile(unrelated, keep);
        byte[] photo = encodedPhoto(0xff812341);
        File original = fixtureFile("photo", photo);
        long at = System.currentTimeMillis();
        for (int attempt = 0; attempt < 2; attempt++) {
            TestDocumentsProvider.beforeNextMediaRename(() -> { throw new IllegalStateException("Rename unavailable"); });
            assertThrows(IOException.class, () -> store.saveCapture(project, "retry", "photo", original,
                    at, at, fixtureMetadata(), "complete"));
            assertArrayEquals(photo, readFile(original));
            assertArrayEquals(keep, readFile(unrelated));
        }
        assertArrayEquals(new String[]{unrelated.getName()}, media.list());
        assertEquals(1, store.retryPending());
        assertEquals(2, media.list().length);
        assertArrayEquals(keep, readFile(unrelated));
    }

    @Test public void renameRetriesReuseOnlyTheVerifiedCopyWhenCleanupIsDenied() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Retained copy");
        File media = new File(fixtureRoot, "Retained copy/media");
        byte[] photo = encodedPhoto(0xff215241);
        File original = fixtureFile("photo", photo);
        long at = System.currentTimeMillis();
        TestDocumentsProvider.refuseMediaCleanup();
        Runnable denied = () -> { throw new IllegalStateException("Rename unavailable"); };
        TestDocumentsProvider.beforeNextMediaRename(denied);
        assertThrows(IOException.class, () -> store.saveCapture(project, "retry", "photo", original,
                at, at, fixtureMetadata(), "complete"));
        assertEquals(1, media.list().length);
        File staged = media.listFiles()[0];
        assertTrue(staged.getName().endsWith(".pending"));
        assertArrayEquals(photo, readFile(staged));
        TestDocumentsProvider.beforeNextMediaRename(denied);
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(new File[]{staged}, media.listFiles());
        byte[] different = encodedPhoto(0xff447766);
        writeFile(staged, different);
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(different, readFile(staged));
        assertArrayEquals(photo, readFile(original));
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        writeFile(staged, photo);
        assertEquals(1, store.retryPending());
        assertFalse(staged.exists());
        assertEquals(1, media.list().length);
        assertArrayEquals(photo, readFile(media.listFiles()[0]));
        assertFalse(original.exists());
    }

    @Test public void aRetainedCopyCannotBeRenamedOnceAnotherEntryReferencesIt() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Claimed copy");
        byte[] photo = encodedPhoto(0xff215241);
        long at = System.currentTimeMillis();
        saveFixture(project, "first", "photo", photo, at, at);
        File original = fixtureFile("photo", photo);
        TestDocumentsProvider.refuseMediaCleanup();
        TestDocumentsProvider.beforeNextMediaRename(() -> { throw new IllegalStateException("Rename unavailable"); });
        assertThrows(IOException.class, () -> store.saveCapture(project, "second", "photo", original,
                at, at, fixtureMetadata(), "complete"));
        File media = new File(fixtureRoot, "Claimed copy/media");
        File[] staged = media.listFiles(file -> file.getName().endsWith(".pending"));
        assertEquals(1, staged.length);
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var before = files.readCopy(project);
        JSONObject index = ProjectJson.copyObject(before.index);
        entryById(index, "first").getJSONArray("media").getJSONObject(0)
                .put("path", "media/" + staged[0].getName()).put("filename", staged[0].getName());
        index.put("revision", index.getLong("revision") + 1);
        files.writeIndex(project, before, files.prepare(index));
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(photo, readFile(staged[0]));
        assertArrayEquals(photo, readFile(original));
        assertEquals(index.toString(), store.readProject(project).toString());
    }

    private JSONObject populatedIndex(ProjectStore local, Uri project, int count) throws Exception {
        JSONObject index = local.readProject(project);
        for (int i = 0; i < count; i++) {
            StringBuilder text = new StringBuilder();
            for (int j = 0; j < 320; j++)
                text.append("Plot ").append(i).append(" / ").append(j).append("  ΔT = ").append(i * j % 37)
                        .append(" °C. Bank profile collected 🧪. Compare with the next transect.\n");
            String time = Instant.ofEpochSecond(1_700_000_000L + i).toString();
            index.getJSONArray("entries").put(new JSONObject().put("createdAt", time).put("id", "log-" + i)
                    .put("text", text.toString()).put("textCreatedAt", time).put("textUpdatedAt", time)
                    .put("textMetadata", new JSONObject()).put("media", new JSONArray()));
        }
        index.put("revision", 1);
        return index;
    }

    @Test public void anExternalEditDuringPhotoPublicationCannotBeOverwrittenByRetry() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Concurrent photo");
        File current = new File(fixtureRoot, "Concurrent photo/index.json");
        File pending = new File(fixtureRoot, "Concurrent photo/index.pending.json");
        byte[] original = readFile(current);
        byte[] external = local.readProject(project).put("name", "Renamed during save")
                .toString().getBytes(StandardCharsets.UTF_8);
        File capture = local.newPendingFile("photo");
        byte[] photo = encodedPhoto(0xff369823);
        writeFile(capture, photo);
        long at = System.currentTimeMillis();
        var worker = Executors.newSingleThreadExecutor();
        try (var saving = TestDocumentsProvider.blockNextWorkingIndexWrite(project)) {
            var result = worker.submit(() -> {
                try {
                    local.saveCapture(project, "note", "photo", capture, at, at, fixtureMetadata(), "complete");
                    return true;
                } catch (IOException retained) {
                    return false;
                }
            });
            assertTrue(saving.awaitBlocked(10, TimeUnit.SECONDS));
            writeFile(current, external);
            saving.release();
            assertFalse(result.get(10, TimeUnit.SECONDS));
        } finally {
            worker.shutdownNow();
        }
        ProjectStore reopened = isolatedQueue();
        assertThrows(IOException.class, reopened::retryPending);
        assertThrows(IOException.class, () -> reopened.finishWorkingProject(project));
        assertArrayEquals(photo, readFile(capture));
        assertArrayEquals(external, readFile(current));
        assertEquals(1, reopened.pendingCount());
        writeFile(current, original);
        assertEquals(1, reopened.retryPending());
        assertEquals(0, reopened.pendingCount());
        reopened.finishWorkingProject(project);
        assertArrayEquals(readFile(current), readFile(pending));
        JSONArray files = entryById(reopened.readProject(project), "note").getJSONArray("media");
        assertEquals(1, files.length());
        assertArrayEquals(photo, bytes(reopened.mediaUri(project, files.getJSONObject(0).getString("path"))));
        assertFalse(capture.exists());
    }

    @Test public void anUnconfirmedWriteStaysProtectedAcrossAMissingProviderListing() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Missing listing");
        File current = new File(fixtureRoot, "Missing listing/index.json");
        File pending = new File(fixtureRoot, "Missing listing/index.pending.json");
        byte[] original = readFile(current);
        byte[] external = local.readProject(project).put("name", "Other title")
                .toString().getBytes(StandardCharsets.UTF_8);
        Uri second = DocumentsContract.buildDocumentUriUsingTree(project,
                DocumentsContract.getDocumentId(project) + "/index.pending.json");
        TestDocumentsProvider.monitorReads(second, 1);
        assertThrows(IOException.class, () -> local.saveText(project, "note", "Local", fixtureMetadata()));
        TestDocumentsProvider.clearFailures();
        File moved = new File(fixtureRoot, "temporarily unavailable");
        Files.move(pending.toPath(), moved.toPath());
        assertEquals(0, local.readProject(project).getLong("revision"));
        writeFile(current, external);
        Files.move(moved.toPath(), pending.toPath());
        ProjectStore reopened = isolatedQueue();
        assertThrows(IOException.class, reopened::retryPending);
        assertThrows(IOException.class, () -> reopened.finishWorkingProject(project));
        assertArrayEquals(external, readFile(current));
        assertEquals(1, reopened.pendingCount());
        writeFile(current, original);
        assertEquals(1, reopened.retryPending());
        assertEquals("Local", entryById(reopened.readProject(project), "note").getString("text"));
    }

    @Test public void previousVersionEditCannotSilentlyReplaceADivergentCanonicalCopy() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Older journal");
        File current = new File(fixtureRoot, "Older journal/index.json");
        File pending = new File(fixtureRoot, "Older journal/index.pending.json");
        byte[] compact = readFile(current);
        JSONObject index = local.readProject(project);
        byte[] original = index.toString(2).getBytes(StandardCharsets.UTF_8);
        byte[] external = new JSONObject(index.toString()).put("name", "External title")
                .toString().getBytes(StandardCharsets.UTF_8);
        byte[] edited = index.put("name", "Local title").put("revision", 1)
                .toString().getBytes(StandardCharsets.UTF_8);
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File folder = new File(fixtureRoot, "working-project-edits/" + key);
        assertTrue(folder.mkdirs());
        writeFile(new File(folder, "next.json"), edited);
        writeFile(new File(folder, "edit.json"), new JSONObject().put("projectUri", project.toString())
                .put("previousSha256", sha256(compact)).put("nextSha256", sha256(edited))
                .toString().getBytes(StandardCharsets.UTF_8));
        writeFile(current, external);
        writeFile(pending, edited);
        assertThrows(IOException.class, local::retryPending);
        assertThrows(IOException.class, () -> local.finishWorkingProject(project));
        assertArrayEquals(external, readFile(current));
        assertArrayEquals(edited, readFile(pending));
        assertEquals(1, local.pendingCount());
        writeFile(current, original);
        assertEquals(1, local.retryPending());
        local.finishWorkingProject(project);
        assertArrayEquals(edited, readFile(current));
        assertEquals(0, local.pendingCount());
    }

    @Test public void aPendingWriteCutInsideNewTextCanRetryOnlyFromTheVerifiedLocalEdit() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Cut pending file");
        File current = new File(fixtureRoot, "Cut pending file/index.json");
        File pending = new File(fixtureRoot, "Cut pending file/index.pending.json");
        byte[] original = readFile(current);
        TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(project);
        assertThrows(IOException.class, () -> local.saveText(project, "note", "New 🧪 result", fixtureMetadata()));
        TestDocumentsProvider.clearFailures();
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File staged = new File(fixtureRoot, "working-project-edits/" + key + "/next.json");
        byte[] intended = readFile(staged);
        String text = new String(intended, StandardCharsets.UTF_8);
        int offset = text.substring(0, text.indexOf("🧪")).getBytes(StandardCharsets.UTF_8).length;
        byte[] partial = Arrays.copyOf(intended, offset + 2);
        byte[] external = partial.clone();
        external[offset - 2] = 'X';
        writeFile(pending, external);
        assertThrows(IOException.class, local::retryPending);
        assertArrayEquals(external, readFile(pending));
        assertArrayEquals(original, readFile(current));
        assertArrayEquals(intended, readFile(staged));
        writeFile(pending, partial);
        assertEquals(1, local.retryPending());
        assertArrayEquals(intended, readFile(current));
        assertArrayEquals(intended, readFile(pending));
        assertEquals(0, local.pendingCount());
    }

    @Test public void aCopyEndingPartwayThroughACharacterCanBeRecoveredOnlyFromItsExactPrefix() throws Exception {
        ProjectStore local = isolatedQueue();
        for (String damaged : new String[]{"index.json", "index.pending.json"}) {
            String name = "Partial " + damaged;
            Uri project = local.createWorkingProject(fixtureTree, name);
            local.saveText(project, "note", "Field 🧪 reading", fixtureMetadata());
            File current = new File(fixtureRoot, name + "/index.json");
            File pending = new File(fixtureRoot, name + "/index.pending.json");
            File cut = new File(fixtureRoot, name + "/" + damaged);
            byte[] complete = readFile(current);
            String text = new String(complete, StandardCharsets.UTF_8);
            int offset = text.substring(0, text.indexOf("🧪")).getBytes(StandardCharsets.UTF_8).length;
            for (int extra = 1; extra < 4; extra++) {
                byte[] partial = Arrays.copyOf(complete, offset + extra);
                writeFile(cut, partial);
                assertEquals("Field 🧪 reading", entryById(local.readProject(project), "note").getString("text"));
                assertArrayEquals(partial, readFile(cut));
                byte[] different = partial.clone();
                different[offset - 2] = 'X';
                writeFile(cut, different);
                assertThrows(IOException.class, () -> local.readProject(project));
                assertThrows(IOException.class, () -> local.finishWorkingProject(project));
                assertArrayEquals(different, readFile(cut));
                writeFile(cut, partial);
            }
            if (cut.equals(pending)) local.updateEntry(project, "note", null, "Updated 🧪 reading");
            local.finishWorkingProject(project);
            assertArrayEquals(readFile(current), readFile(pending));
            if (cut.equals(current)) assertArrayEquals(complete, readFile(current));
        }
    }

    @Test public void cancellingAPhotoWriteCannotDisableConflictProtection() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Cancelled photo");
        File current = new File(fixtureRoot, "Cancelled photo/index.json");
        byte[] original = readFile(current);
        byte[] external = local.readProject(project).put("name", "External title")
                .toString().getBytes(StandardCharsets.UTF_8);
        File capture = local.newPendingFile("photo");
        byte[] photo = encodedPhoto(0xff254967);
        writeFile(capture, photo);
        long at = System.currentTimeMillis();
        Uri pending = DocumentsContract.buildDocumentUriUsingTree(project,
                DocumentsContract.getDocumentId(project) + "/index.pending.json");
        Thread saving = Thread.currentThread();
        TestDocumentsProvider.monitorReads(pending, 0, () -> {
            try { Files.write(current.toPath(), external); }
            catch (IOException failure) { throw new AssertionError(failure); }
            saving.interrupt();
        });
        boolean interrupted;
        try {
            assertThrows(IOException.class, () -> local.saveCapture(project, "note", "photo", capture,
                    at, at, fixtureMetadata(), "complete"));
        } finally {
            interrupted = Thread.interrupted();
            TestDocumentsProvider.clearFailures();
        }
        assertTrue("The publisher must retain its interrupt status", interrupted);
        ProjectStore reopened = isolatedQueue();
        assertThrows(IOException.class, reopened::retryPending);
        assertThrows(IOException.class, () -> reopened.finishWorkingProject(project));
        assertArrayEquals(external, readFile(current));
        assertArrayEquals(photo, readFile(capture));
        writeFile(current, original);
        assertEquals(1, reopened.retryPending());
        reopened.finishWorkingProject(project);
        assertEquals(1, entryById(reopened.readProject(project), "note").getJSONArray("media").length());
        assertFalse(capture.exists());
    }

    @Test public void anEditAfterAFailedMirrorSurvivesReadsAndFinish() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Mirror conflict");
        File current = new File(fixtureRoot, "Mirror conflict/index.json");
        File pending = new File(fixtureRoot, "Mirror conflict/index.pending.json");
        byte[] original = readFile(current);
        byte[] external = local.readProject(project).put("name", "Renamed later")
                .toString().getBytes(StandardCharsets.UTF_8);
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        local.saveText(project, "note", "Keep this", fixtureMetadata());
        byte[] saved = readFile(pending);
        assertArrayEquals(original, readFile(current));
        assertEquals("Keep this", entryById(local.readProject(project), "note").getString("text"));
        writeFile(current, external);
        ProjectStore reopened = isolatedQueue();
        assertThrows(IOException.class, () -> reopened.finishWorkingProject(project));
        assertThrows(IOException.class, () -> reopened.updateEntry(project, "note", null, "Later"));
        assertArrayEquals(external, readFile(current));
        assertArrayEquals(saved, readFile(pending));
        writeFile(current, original);
        reopened.finishWorkingProject(project);
        assertArrayEquals(saved, readFile(current));
    }

    @Test public void finishCannotAcceptAnOlderFileWhileAnAcknowledgedSaveIsUnavailable() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Missing latest");
        File current = new File(fixtureRoot, "Missing latest/index.json");
        File pending = new File(fixtureRoot, "Missing latest/index.pending.json");
        byte[] original = readFile(current);
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        local.saveText(project, "note", "Acknowledged", fixtureMetadata());
        byte[] latest = readFile(pending);
        assertArrayEquals(original, readFile(current));
        File moved = new File(fixtureRoot, "provider temporarily offline");
        Files.move(pending.toPath(), moved.toPath());
        ProjectStore reopened = isolatedQueue();
        assertThrows(IOException.class, () -> reopened.finishWorkingProject(project));
        assertThrows(IOException.class, () -> reopened.saveText(project, "other", "Other", fixtureMetadata()));
        assertArrayEquals(original, readFile(current));
        assertFalse(pending.exists());
        assertArrayEquals(latest, readFile(moved));
        Files.move(moved.toPath(), pending.toPath());
        reopened.finishWorkingProject(project);
        assertArrayEquals(latest, readFile(current));
        assertEquals("Acknowledged", entryById(reopened.readProject(project), "note").getString("text"));
    }

    @Test public void finishReleasesTheMirrorCheckOnlyAfterRestoringTheLatestCopy() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Later revision");
        File current = new File(fixtureRoot, "Later revision/index.json");
        File pending = new File(fixtureRoot, "Later revision/index.pending.json");
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        local.saveText(project, "note", "Saved", fixtureMetadata());
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        assertThrows(IOException.class, () -> local.finishWorkingProject(project));
        byte[] saved = readFile(pending);
        local.finishWorkingProject(project);
        assertArrayEquals(saved, readFile(current));
        JSONObject newer = new JSONObject(new String(saved, StandardCharsets.UTF_8));
        byte[] updated = newer.put("name", "A subsequent edit").put("revision", newer.getLong("revision") + 1)
                .toString().getBytes(StandardCharsets.UTF_8);
        writeFile(current, updated);
        assertEquals("A subsequent edit", isolatedQueue().readProject(project).getString("name"));
        assertArrayEquals(updated, readFile(current));
        assertArrayEquals(saved, readFile(pending));
    }

    @Test public void aPartialTranscriptWriteCanBeIdentifiedAndRetried() throws Exception {
        recoverPartialPublication(true, 0);
    }

    @Test public void aPartialPhotoWriteCanBeIdentifiedAndRetried() throws Exception {
        recoverPartialPublication(false, 0);
    }

    @Test public void aFailedFirstReadAfterAPartialCaptureWriteStillAllowsRecovery() throws Exception {
        recoverPartialPublication(false, 1);
    }

    private void recoverPartialPublication(boolean transcript, int failedReads) throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Partial media");
        File current = new File(fixtureRoot, "Partial media/index.json");
        File pending = new File(fixtureRoot, "Partial media/index.pending.json");
        long at = System.currentTimeMillis();
        File input = local.newPendingFile(transcript ? "audio" : "photo");
        byte[] media = transcript ? new byte[]{1, 2, 3} : encodedPhoto(0xff369823);
        writeFile(input, media);
        if (transcript) {
            local.saveCapture(project, "entry", "audio", input, at, at + 1000, fixtureMetadata(), "complete");
            assertInsideFixture(pending);
            assertTrue(pending.delete());
        }
        byte[] original = readFile(current);
        Uri second = DocumentsContract.buildDocumentUriUsingTree(project,
                DocumentsContract.getDocumentId(project) + "/index.pending.json");
        TestDocumentsProvider.monitorReads(second, failedReads, () -> {
            try {
                byte[] written = Files.readAllBytes(pending.toPath());
                String text = new String(written, StandardCharsets.UTF_8);
                int position = text.substring(0, text.indexOf("🧪")).getBytes(StandardCharsets.UTF_8).length;
                Files.write(pending.toPath(), Arrays.copyOf(written, position + 2));
            } catch (IOException failure) { throw new AssertionError(failure); }
        });
        JSONObject result = new JSONObject().put("status", "complete").put("text", "New 🧪 result");
        if (transcript) assertThrows(IOException.class, () -> local.saveTranscript(queuedTranscript(), result));
        else assertThrows(IOException.class, () -> local.saveCapture(project, "entry", "photo", input, at, at,
                fixtureMetadata().put("caption", "New 🧪 result"), "complete"));
        TestDocumentsProvider.clearFailures();
        byte[] prefix = readFile(pending);
        assertArrayEquals(original, readFile(current));
        ProjectStore reopened = isolatedQueue();
        assertEquals(transcript ? 1 : 0, reopened.readProject(project).getLong("revision"));
        byte[] external = prefix.clone();
        external[external.length - 4] = 'X';
        writeFile(pending, external);
        assertThrows(IOException.class, () -> reopened.readProject(project));
        assertArrayEquals(external, readFile(pending));
        writeFile(pending, prefix);
        if (transcript) reopened.saveTranscript(queuedTranscript(), result);
        else assertEquals(1, reopened.retryPending());
        assertArrayEquals(readFile(pending), readFile(current));
        JSONObject saved = reopened.readProject(project);
        if (transcript) assertEquals(result.toString(), firstTranscript(saved).toString());
        JSONArray files = entryById(saved, "entry").getJSONArray("media");
        assertEquals(1, files.length());
        assertArrayEquals(media, bytes(reopened.mediaUri(project, files.getJSONObject(0).getString("path"))));
    }

    @Test public void aFailedMainIndexWriteCanStillBeRepairedFromTheVerifiedSecondCopy() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Delayed mirror");
        File current = new File(fixtureRoot, "Delayed mirror/index.json");
        File pending = new File(fixtureRoot, "Delayed mirror/index.pending.json");
        byte[] original = readFile(current);
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        local.saveText(project, "note", "First reading", fixtureMetadata());
        assertArrayEquals(original, readFile(current));
        byte[] firstSave = readFile(pending);
        assertEquals("First reading", entryById(local.readProject(project), "note").getString("text"));
        TestDocumentsProvider.failNextCanonicalIndexWrite();
        assertThrows(IOException.class, () -> local.updateEntry(project, "note", null, "Second reading"));
        assertArrayEquals(original, readFile(current));
        assertArrayEquals(firstSave, readFile(pending));
        assertEquals(1, local.pendingCount());
        assertEquals(1, local.retryPending());
        assertArrayEquals(readFile(pending), readFile(current));
        assertEquals(2, local.readProject(project).getLong("revision"));
        assertEquals("Second reading", entryById(local.readProject(project), "note").getString("text"));
        assertEquals(0, local.pendingCount());
    }

    @Test public void anExternalEditDuringThePendingWriteSurvivesRetryAndFinish() throws Exception {
        ProjectStore local = isolatedQueue();
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int advance : new int[]{2, 1, 0}) {
                String name = "Live conflict " + advance;
                Uri project = local.createWorkingProject(fixtureTree, name);
                local.saveText(project, "note", "First reading", fixtureMetadata());
                File current = new File(fixtureRoot, name + "/index.json");
                File pending = new File(fixtureRoot, name + "/index.pending.json");
                byte[] original = readFile(current);
                JSONObject index = local.readProject(project);
                index.put("revision", index.getLong("revision") + advance);
                entryById(index, "note").put("text", "External change");
                byte[] external = index.toString().getBytes(StandardCharsets.UTF_8);
                try (var saving = TestDocumentsProvider.blockNextWorkingIndexWrite(project)) {
                    var result = worker.submit(() -> {
                        try {
                            local.updateEntry(project, "note", null, "Local change");
                            return true;
                        } catch (IOException retained) {
                            return false;
                        }
                    });
                    assertTrue(saving.awaitBlocked(10, TimeUnit.SECONDS));
                    writeFile(current, external);
                    saving.release();
                    boolean saved = result.get(10, TimeUnit.SECONDS);
                    assertArrayEquals("The external edit must survive publication", external, readFile(current));
                    assertFalse(saved);
                }
                assertEquals(1, local.pendingCount());
                assertThrows(IOException.class, local::retryPending);
                assertThrows(IOException.class, () -> local.finishWorkingProject(project));
                assertArrayEquals(external, readFile(current));
                assertEquals(1, local.pendingCount());
                writeFile(current, original);
                assertEquals(1, local.retryPending());
                local.finishWorkingProject(project);
                assertArrayEquals(readFile(current), readFile(pending));
                assertEquals("Local change", entryById(local.readProject(project), "note").getString("text"));
                assertEquals(0, local.pendingCount());
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @Test public void isolatedSurrogatesCannotCollapseDifferentIdsOnSave() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Unicode IDs");
        File current = new File(fixtureRoot, "Unicode IDs/index.json");
        File pending = new File(fixtureRoot, "Unicode IDs/index.pending.json");
        JSONObject source = populatedIndex(local, project, 2);
        byte[] original = source.toString().replace("log-0", "id\\ud800")
                .replace("log-1", "id\\ud801").getBytes(StandardCharsets.UTF_8);
        writeFile(current, original);
        assertThrows(IOException.class, () -> local.saveText(project, "new", "New entry", fixtureMetadata()));
        assertArrayEquals(original, readFile(current));
        assertFalse(pending.exists());
        assertEquals(0, local.pendingCount());

        writeFile(current, source.toString().getBytes(StandardCharsets.UTF_8));
        for (String invalid : new String[]{"\ud800", "\udc00", "\ud800x", "x\udc00"}) {
            assertThrows(IOException.class, () -> local.updateEntry(project, "log-0", null, invalid));
        }
        assertFalse(pending.exists());
        assertEquals(0, local.pendingCount());
        String valid = "🧪 \ufffd \\ud800 🏞️";
        local.updateEntry(project, "log-0", null, valid);
        assertArrayEquals(readFile(current), readFile(pending));
        assertEquals(valid, entryById(local.readProject(project), "log-0").getString("text"));
    }

    @Test public void malformedUtf8CannotReplaceAnExternalEditInEitherIndex() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "UTF8");
        local.saveText(project, "note", "First reading", fixtureMetadata());
        File current = new File(fixtureRoot, "UTF8/index.json");
        File pending = new File(fixtureRoot, "UTF8/index.pending.json");
        byte[] original = readFile(current);
        JSONObject source = local.readProject(project);
        source.put("revision", source.getLong("revision") + 1).put("name", "External edit");
        String text = source.toString();
        byte[] external = text.getBytes(StandardCharsets.UTF_8);
        external[text.substring(0, text.indexOf("External edit")).getBytes(StandardCharsets.UTF_8).length] = (byte) 0xff;
        for (File changed : new File[]{current, pending}) {
            writeFile(changed, external);
            assertThrows(IOException.class, () -> local.updateEntry(project, "note", null, "Second reading"));
            assertArrayEquals(external, readFile(changed));
            assertArrayEquals(original, readFile(changed.equals(current) ? pending : current));
            assertEquals(0, local.pendingCount());
            writeFile(changed, original);
        }
    }

    @Test public void retainedEditWithNegativeZeroUsesTheBytesSavedBeforeInterruption() throws Exception {
        ProjectStore local = isolatedQueue();
        for (boolean committed : new boolean[]{false, true}) {
            String name = "Number retry " + committed;
            Uri project = local.createWorkingProject(fixtureTree, name);
            File current = new File(fixtureRoot, name + "/index.json");
            File pending = new File(fixtureRoot, name + "/index.pending.json");
            String text = local.readProject(project).put("other", "originalNumber").toString();
            writeFile(current, text.replace("\"originalNumber\"", "-0.0").getBytes(StandardCharsets.UTF_8));
            if (committed) {
                Uri second = DocumentsContract.buildDocumentUriUsingTree(project,
                        DocumentsContract.getDocumentId(project) + "/index.pending.json");
                TestDocumentsProvider.monitorReads(second, 1);
            } else TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(project);
            assertThrows(IOException.class, () -> local.saveText(project, "note", "Keep this", fixtureMetadata()));
            TestDocumentsProvider.clearFailures();
            String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
            File staged = new File(fixtureRoot, "working-project-edits/" + key + "/next.json");
            byte[] intended = readFile(staged);
            assertEquals(1, local.pendingCount());
            assertEquals(1, local.retryPending());
            assertEquals(0, local.retryPending());
            assertFalse(staged.exists());
            assertArrayEquals(intended, readFile(pending));
            assertEquals(1, local.readProject(project).getLong("revision"));
            assertEquals(0, local.readProject(project).getDouble("other"), 0);
            assertEquals("Keep this", entryById(local.readProject(project), "note").getString("text"));
            local.finishWorkingProject(project);
            assertArrayEquals(intended, readFile(current));
        }
    }

    @Test public void externalChangesWhileCheckingThePendingCopyLeaveTheEditRecoverable() throws Exception {
        ProjectStore local = isolatedQueue();
        for (String changed : new String[]{"index.json", "index.pending.json"}) {
            String name = "Edit check " + changed;
            Uri project = local.createWorkingProject(fixtureTree, name);
            local.saveText(project, "observation", "First reading", fixtureMetadata());
            File folder = new File(fixtureRoot, name);
            File current = new File(folder, "index.json"), pending = new File(folder, "index.pending.json");
            File altered = new File(folder, changed);
            byte[] original = readFile(current);
            byte[] external = local.readProject(project).put("name", "External measurement")
                    .toString().getBytes(StandardCharsets.UTF_8);
            Uri second = DocumentsContract.buildDocumentUriUsingTree(project,
                    DocumentsContract.getDocumentId(project) + "/index.pending.json");
            TestDocumentsProvider.monitorReads(second, 0, () -> TestDocumentsProvider.monitorReads(second, 0, () -> {
                try { Files.write(altered.toPath(), external); }
                catch (IOException failure) { throw new AssertionError(failure); }
            }));
            assertThrows(IOException.class, () -> local.updateEntry(project, "observation", null, "Second reading"));
            TestDocumentsProvider.clearFailures();
            assertArrayEquals(external, readFile(altered));
            assertArrayEquals(original, readFile(altered.equals(current) ? pending : current));
            assertEquals(1, local.pendingCount());
            writeFile(altered, original);
            assertEquals(1, local.retryPending());
            assertEquals("Second reading", entryById(local.readProject(project), "observation").getString("text"));
            assertArrayEquals(readFile(current), readFile(pending));
            assertEquals(0, local.retryPending());
        }
    }

    @Test public void aChangedLocalEditCannotBeRetriedOrDiscarded() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Local edit check");
        local.saveText(project, "observation", "First reading", fixtureMetadata());
        File current = new File(fixtureRoot, "Local edit check/index.json");
        byte[] initial = readFile(current);
        TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(project);
        assertThrows(IOException.class, () -> local.updateEntry(project, "observation", null, "Second reading"));
        TestDocumentsProvider.clearFailures();
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File staged = new File(fixtureRoot, "working-project-edits/" + key + "/next.json");
        byte[] intended = readFile(staged);
        byte[] altered = new JSONObject(new String(intended, StandardCharsets.UTF_8)).put("name", "Altered edit")
                .toString().getBytes(StandardCharsets.UTF_8);
        writeFile(staged, altered);
        assertThrows(IOException.class, local::retryPending);
        assertArrayEquals(initial, readFile(current));
        assertArrayEquals(altered, readFile(staged));
        assertEquals(1, local.pendingCount());
        writeFile(staged, intended);
        assertEquals(1, local.retryPending());
        assertArrayEquals(intended, readFile(current));
        assertFalse(staged.exists());
        assertEquals(0, local.pendingCount());
    }

    @Test public void aRetainedSaveDetectsExternalChangesThatRoundToTheSameNumber() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Precise external edit");
        File current = new File(fixtureRoot, "Precise external edit/index.json");
        JSONObject book = local.readProject(project).put("reading", 1);
        byte[] original = book.toString(2).getBytes(StandardCharsets.UTF_8);
        writeFile(current, original);
        TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(project);
        assertThrows(IOException.class, () -> local.saveText(project, "note", "Retained", fixtureMetadata()));
        TestDocumentsProvider.clearFailures();
        String updated = book.put("reading", "precision").toString(2).replace("\"precision\"", "1.00000000000000001");
        byte[] external = updated.getBytes(StandardCharsets.UTF_8);
        assertEquals("The platform rounds both numbers to the same value",
                new JSONObject(new String(original, StandardCharsets.UTF_8)).toString(), new JSONObject(updated).toString());
        writeFile(current, external);
        assertThrows(IOException.class, local::retryPending);
        assertArrayEquals(external, readFile(current));
        assertEquals(1, local.pendingCount());
        writeFile(current, original);
        assertEquals(1, local.retryPending());
        assertEquals("Retained", entryById(local.readProject(project), "note").getString("text"));
        assertEquals(0, local.pendingCount());
    }

    @Test public void aTranscriptRechecksTheFolderBeforePublishing() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Transcript conflict");
        File input = local.newPendingFile("audio");
        writeFile(input, new byte[]{1, 2, 3});
        long at = System.currentTimeMillis();
        local.saveCapture(project, "entry", "audio", input, at, at + 1000, fixtureMetadata(), "complete");
        var request = queuedTranscript();
        File current = new File(fixtureRoot, "Transcript conflict/index.json");
        File pending = new File(fixtureRoot, "Transcript conflict/index.pending.json");
        byte[] original = readFile(current);
        JSONObject index = local.readProject(project);
        entryById(index, "entry").put("title", "Written elsewhere");
        byte[] external = index.put("revision", index.getLong("revision") + 1).toString().getBytes(StandardCharsets.UTF_8);
        Uri second = DocumentsContract.buildDocumentUriUsingTree(project,
                DocumentsContract.getDocumentId(project) + "/index.pending.json");
        TestDocumentsProvider.monitorReads(second, 0, () -> {
            try { Files.write(current.toPath(), external); }
            catch (IOException failure) { throw new AssertionError(failure); }
        });
        JSONObject result = new JSONObject().put("status", "complete").put("text", "A verified result");
        assertThrows(IOException.class, () -> local.saveTranscript(request, result));
        assertArrayEquals(external, readFile(current));
        assertArrayEquals(original, readFile(pending));
        local.saveTranscript(request, result);
        assertArrayEquals(readFile(current), readFile(pending));
        JSONObject saved = local.readProject(project);
        assertEquals(3, saved.getLong("revision"));
        assertEquals("Written elsewhere", entryById(saved, "entry").getString("title"));
        assertEquals(result.toString(), firstTranscript(saved).toString());
    }

    @Test public void savingPhotosAndTranscriptsPreservesTheRestOfALargeProject() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Mixed saves");
        File folder = new File(fixtureRoot, "Mixed saves");
        File current = new File(folder, "index.json"), pending = new File(folder, "index.pending.json");
        int count = benchmark ? 160 : 3;
        JSONObject book = populatedIndex(local, project, count);
        String untouched = entryById(book, "log-1").toString();
        writeFile(current, book.toString().getBytes(StandardCharsets.UTF_8));
        File audio = local.newPendingFile("audio");
        byte[] samples = new byte[]{9, 4, 2, 1};
        writeFile(audio, samples);
        long at = System.currentTimeMillis();
        JSONObject source = local.saveCapture(project, "entry", "audio", audio, at, at + 1000, fixtureMetadata(), "complete");
        var request = queuedTranscript();
        byte[] initial = readFile(current);
        byte[] photo = encodedPhoto(0xff254967);
        JSONArray captureTime = new JSONArray(), transcriptTime = new JSONArray();
        JSONArray captureBytes = new JSONArray(), transcriptBytes = new JSONArray();
        for (int i = benchmark ? -1 : 0; i < (benchmark ? 3 : 1); i++) {
            writeFile(current, initial);
            writeFile(pending, initial);
            File input = local.newPendingFile("photo");
            writeFile(input, photo);
            JSONObject metadata = fixtureMetadata();
            JSONObject result = new JSONObject().put("status", "complete").put("text", "Transcribed reading " + i);
            long before = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            long start = SystemClock.elapsedRealtimeNanos();
            JSONObject saved = local.saveCapture(project, "log-0", "photo", input, at, at, metadata, "complete");
            long captured = SystemClock.elapsedRealtimeNanos();
            long afterCapture = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            long transcribing = SystemClock.elapsedRealtimeNanos();
            local.saveTranscript(request, result);
            long finished = SystemClock.elapsedRealtimeNanos();
            long afterTranscript = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            if (i >= 0) {
                captureTime.put(captured - start);
                captureBytes.put(afterCapture - before);
                transcriptTime.put(finished - transcribing);
                transcriptBytes.put(afterTranscript - afterCapture);
            }
            assertFalse(input.exists());
            assertArrayEquals(readFile(current), readFile(pending));
            JSONObject latest = local.readCachedProject(project);
            assertEquals(4, latest.getLong("revision"));
            assertEquals(result.toString(), firstTranscript(latest).toString());
            assertEquals(untouched, entryById(latest, "log-1").toString());
            assertEquals(count + 1, latest.getJSONArray("entries").length());
            JSONArray added = entryById(latest, "log-0").getJSONArray("media");
            assertEquals(1, added.length());
            assertEquals(saved.getString("id"), added.getJSONObject(0).getString("id"));
            assertArrayEquals(photo, readFile(new File(folder, saved.getString("path"))));
            assertArrayEquals(samples, readFile(new File(folder, source.getString("path"))));
            assertEquals(0, local.pendingCount());
        }
        if (benchmark) {
            Bundle report = new Bundle();
            report.putString("captureNs", captureTime.toString());
            report.putString("captureAllocatedBytes", captureBytes.toString());
            report.putString("transcriptNs", transcriptTime.toString());
            report.putString("transcriptAllocatedBytes", transcriptBytes.toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, report);
        }
    }

    @Test public void largeNoteEditsPreserveBothIndexesAndTheOfflineCopy() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Edit copies");
        int count = benchmark ? 160 : 3;
        JSONObject index = populatedIndex(local, project, count);
        File folder = new File(fixtureRoot, "Edit copies");
        File current = new File(folder, "index.json"), pending = new File(folder, "index.pending.json");
        byte[] initial = index.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(current, initial);
        writeFile(pending, initial);
        String edited = index.getJSONArray("entries").getJSONObject(0).getString("text") + "End of log";
        String last = index.getJSONArray("entries").getJSONObject(count - 1).toString();
        JSONArray times = new JSONArray(), allocated = new JSONArray();
        int edits = benchmark ? 4 : 2;
        for (int i = 0; i < edits; i++) {
            String body = edited + " " + i;
            long before = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            long start = SystemClock.elapsedRealtimeNanos();
            JSONObject updated = local.updateEntry(project, "log-0", "Measured " + i, body);
            long elapsed = SystemClock.elapsedRealtimeNanos() - start;
            long after = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            if (i > 0) {
                times.put(elapsed);
                allocated.put(after - before);
            }
            assertEquals(body, updated.getString("text"));
            updated.getJSONObject("textMetadata").put("changed", i);
        }
        if (benchmark) {
            Bundle result = new Bundle();
            result.putString("editBytesBenchmark", String.valueOf(initial.length));
            result.putString("saveNoteNs", times.toString());
            result.putString("saveAllocatedBytes", allocated.toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
        }
        assertArrayEquals(readFile(current), readFile(pending));
        JSONObject saved = local.readProject(project);
        assertEquals(1 + edits, saved.getLong("revision"));
        assertEquals(last, saved.getJSONArray("entries").getJSONObject(count - 1).toString());
        JSONObject first = entryById(saved, "log-0");
        assertEquals(edited + " " + (edits - 1), first.getString("text"));
        assertFalse(first.getJSONObject("textMetadata").has("changed"));
        assertEquals(saved.toString(), local.readCachedProject(project).toString());
        assertEquals(0, local.pendingCount());
        assertEquals(0, local.retryPending());
    }

    @Test public void verifiedReadsReuseCompactCachesAndRepairDamagedOrLegacyCopies() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Large cache");
        int count = benchmark ? 160 : 3;
        JSONObject index = populatedIndex(local, project, count);
        File working = new File(fixtureRoot, "Large cache/index.json");
        byte[] original = index.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(working, original);
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File cache = new File(fixtureRoot, "project-index/" + key + ".json");
        writeFile(cache, original);
        assertEquals(count, local.readCachedProject(project).getJSONArray("entries").length());
        long start = System.nanoTime();
        assertEquals(count, local.readProject(project).getJSONArray("entries").length());
        long first = System.nanoTime() - start;
        assertTrue(cache.setLastModified(1_600_000_000_000L));
        long stamp = cache.lastModified();
        JSONArray reads = new JSONArray(), cached = new JSONArray();
        JSONArray readBytes = new JSONArray(), cachedBytes = new JSONArray();
        for (int i = benchmark ? -2 : 0; i < (benchmark ? 7 : 1); i++) {
            long before = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            start = System.nanoTime();
            JSONObject fresh = local.readProject(project);
            long elapsed = System.nanoTime() - start;
            long afterRead = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            assertEquals(count, fresh.getJSONArray("entries").length());
            start = System.nanoTime();
            JSONObject snapshot = local.readCachedProject(project);
            long fromCache = System.nanoTime() - start;
            long afterCache = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
            assertEquals(count, snapshot.getJSONArray("entries").length());
            if (i >= 0) {
                reads.put(elapsed);
                cached.put(fromCache);
                readBytes.put(afterRead - before);
                cachedBytes.put(afterCache - afterRead);
            }
        }
        if (benchmark) {
            Bundle result = new Bundle();
            result.putString("cacheBenchmark", original.length + " -> " + cache.length());
            result.putString("firstReadNs", "[" + first + "]");
            result.putString("verifiedReadNs", reads.toString());
            result.putString("cachedReadNs", cached.toString());
            result.putString("verifiedReadAllocatedBytes", readBytes.toString());
            result.putString("cachedReadAllocatedBytes", cachedBytes.toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
        }
        assertEquals("An unchanged read should not rewrite the cache", stamp, cache.lastModified());
        assertTrue("Compress repetitive notebook data", cache.length() < original.length / 2);
        byte[] damaged = readFile(cache);
        damaged[damaged.length - 1] ^= 1;
        writeFile(cache, damaged);
        assertNull(local.readCachedProject(project));
        local.readProject(project);
        assertEquals(index.toString(), local.readCachedProject(project).toString());
        assertArrayEquals(original, readFile(working));
    }

    @Test public void fragmentedDocumentsOfDifferentLengthsKeepEveryByteAtBlockBoundaries() throws Exception {
        int block = 16 * 1024;
        byte[] all = new byte[block * 4 + 1];
        for (int i = 0; i < all.length; i++) all[i] = (byte) (i * 3 + 9);
        int[] sizes = {0, 1, block - 1, block, block + 1, 2 * block - 1, 2 * block, 3 * block + 7, all.length};
        for (int size : sizes) {
            byte[] source = Arrays.copyOf(all, size);
            assertArrayEquals(source, ProjectStore.readBytes(smallReads(source)));
            for (int other : sizes) {
                byte[] reference = Arrays.copyOf(all, other);
                byte[] read = ProjectStore.readBytes(smallReads(source), reference);
                assertArrayEquals(source, read);
                assertEquals(size == other, ProjectStore.matchesBytes(smallReads(source), reference));
                if (size == other) assertSame(reference, read);
                assertArrayEquals(Arrays.copyOf(all, other), reference);
            }
        }
        InputStream stalled = new ByteArrayInputStream(all) {
            @Override public int read(byte[] dest, int start, int length) {
                return pos >= block ? 0 : super.read(dest, start, length);
            }
        };
        assertThrows(IOException.class, () -> ProjectStore.readBytes(stalled));
    }

    @Test public void smallProviderReadsReuseTheSameIndexAndDetectLateDifferences() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        byte[] index = new byte[(benchmark ? 4 * 1024 * 1024 : 32 * 1024) + 17];
        for (int i = 0; i < index.length; i++) index[i] = (byte) i;
        byte[] source = index.clone();
        JSONArray timings = new JSONArray();
        for (int i = benchmark ? -2 : 0; i < (benchmark ? 7 : 1); i++) {
            InputStream input = smallReads(source);
            long start = System.nanoTime();
            byte[] result = ProjectStore.readBytes(input, index);
            long elapsed = System.nanoTime() - start;
            assertSame(index, result);
            if (i >= 0) timings.put(elapsed);
        }
        if (benchmark) {
            Bundle result = new Bundle();
            result.putString("fragmentedIndexNs", timings.toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
        }
        source[source.length - 1] ^= 1;
        assertFalse(ProjectStore.matchesBytes(smallReads(source), index));
        assertArrayEquals(source, ProjectStore.readBytes(smallReads(source), index));
    }

    private static InputStream smallReads(byte[] bytes) {
        return new ByteArrayInputStream(bytes) {
            @Override public int read(byte[] target, int offset, int length) {
                return super.read(target, offset, Math.min(length, 257));
            }
        };
    }

    @Test public void comparingIndexCopiesReusesOnlyIdenticalBytesAndRetainsEveryDifference() throws Exception {
        byte[] original = new byte[50_007];
        for (int i = 0; i < original.length; i++) original[i] = (byte) (i * 7);
        assertSame(original, ProjectStore.readBytes(new ByteArrayInputStream(original), original));
        assertTrue(ProjectStore.matchesBytes(new ByteArrayInputStream(original), original));
        InputStream partial = new ByteArrayInputStream(original) {
            @Override public int read(byte[] bytes, int offset, int length) {
                Arrays.fill(bytes, offset, offset + length, (byte) 0x7f);
                return super.read(bytes, offset, Math.min(length, 257));
            }
        };
        assertTrue("Only the bytes returned by the stream participate in the comparison",
                ProjectStore.matchesBytes(partial, original));
        for (int length : new int[]{0, 13, 16_384, original.length - 1, original.length + 1, original.length * 2}) {
            byte[] different = Arrays.copyOf(original, length);
            assertFalse(ProjectStore.matchesBytes(new ByteArrayInputStream(different), original));
            assertArrayEquals(different, ProjectStore.readBytes(new ByteArrayInputStream(different), original));
        }
        for (int position : new int[]{0, 1024, 16_383, 16_384, 34_579, original.length - 1}) {
            byte[] different = original.clone();
            different[position] ^= 1;
            assertFalse(ProjectStore.matchesBytes(new ByteArrayInputStream(different), original));
            InputStream shortReads = new ByteArrayInputStream(different) {
                @Override public int read(byte[] bytes, int offset, int length) {
                    return super.read(bytes, offset, Math.min(length, 301 + available() % 500));
                }
            };
            assertArrayEquals(different, ProjectStore.readBytes(shortReads, original));
        }
        InputStream interrupted = new java.io.FilterInputStream(new ByteArrayInputStream(original)) {
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                if (available() < original.length) throw new IOException("Provider failed halfway");
                return super.read(bytes, offset, length);
            }
        };
        assertThrows(IOException.class, () -> ProjectStore.readBytes(interrupted, original));
    }

    @Test public void aLateDifferenceAtTheIndexLimitPreservesBothCopiesAndRejectsAnExtraByte() throws Exception {
        int limit = 32 * 1024 * 1024;
        int changedAt = limit - 1024 * 1024;
        byte[] original = new byte[limit];
        original[0] = 5;
        original[limit - 1] = 6;
        InputStream changed = new ByteArrayInputStream(original) {
            @Override public int read(byte[] bytes, int offset, int length) {
                int start = pos;
                int count = super.read(bytes, offset, length);
                if (start <= changedAt && changedAt < start + count) bytes[offset + changedAt - start] = 9;
                return count;
            }
        };
        byte[] second = ProjectStore.readBytes(changed, original);
        assertEquals(0, original[changedAt]);
        assertEquals(limit, second.length);
        assertEquals(5, second[0]);
        assertEquals(9, second[changedAt]);
        assertEquals(6, second[limit - 1]);
        InputStream larger = new java.io.SequenceInputStream(new ByteArrayInputStream(original),
                new ByteArrayInputStream(new byte[]{1}));
        assertThrows(IOException.class, () -> ProjectStore.readBytes(larger, original));
    }

    @Test public void aFailedCacheWriteCannotResurrectRowsAfterRestoringAnOlderNotebook() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Restore cache");
        JSONObject earlier = local.readProject(project);
        byte[] restored = earlier.toString().getBytes(StandardCharsets.UTF_8);
        local.saveText(project, "note", "A removed note", fixtureMetadata());
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File cached = new File(fixtureRoot, "project-index/" + key + ".json");
        assertEquals(1, local.readCachedProject(project).getJSONArray("entries").length());
        writeFile(new File(fixtureRoot, "Restore cache/index.json"), restored);
        writeFile(new File(fixtureRoot, "Restore cache/index.pending.json"), restored);
        try {
            assertTrue(cached.setWritable(false));
            assertTrue(cached.getParentFile().setWritable(false));
            assertEquals(earlier.toString(), local.readProject(project).toString());
            assertNull("An older verified file must take priority over a stale cache",
                    local.readCachedUpdate(project, earlier.getString("id"), earlier.getLong("revision")));
            assertNull(local.readCachedProject(project));
        } finally {
            assertTrue(cached.getParentFile().setWritable(true));
            if (cached.exists()) assertTrue(cached.setWritable(true));
        }
        assertEquals(earlier.toString(), local.readProject(project).toString());
        assertEquals(earlier.toString(), local.readCachedProject(project).toString());
    }

    @Test public void aVerifiedViewStillChecksTheSecondCopyAndKeepsEditorsIndependent() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Read both");
        local.saveText(project, "old", "Observation", fixtureMetadata());
        ProjectStore.VerifiedView first = local.refreshWorkingView(project, null);
        assertSame(first, local.refreshWorkingView(project, first));
        JSONObject edit = local.readProject(project);
        assertNotSame(first.index, edit);
        edit.put("name", "Revised name");
        File mirror = new File(fixtureRoot, "Read both/index.pending.json");
        byte[] conflict = edit.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(mirror, conflict);
        assertThrows(IOException.class, () -> local.refreshWorkingView(project, first));
        assertArrayEquals(conflict, readFile(mirror));
        edit.put("revision", edit.getLong("revision") + 1);
        writeFile(mirror, edit.toString().getBytes(StandardCharsets.UTF_8));
        ProjectStore.VerifiedView latest = local.refreshWorkingView(project, first);
        assertEquals("Revised name", latest.index.getString("name"));
        assertEquals("Read both", first.index.getString("name"));
        assertSame(latest, local.refreshWorkingView(project, latest));
    }

    @Test public void cachedProjectMustMatchTheVerifiedNotebookAndRecoverFromFreshBytes() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Verified cache");
        JSONObject index = local.readProject(project);
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File cached = new File(fixtureRoot, "project-index/" + key + ".json");
        assertTrue(cached.isFile());
        JSONObject other = new JSONObject(index.toString()).put("id", UUID.randomUUID().toString());
        writeFile(cached, other.toString().getBytes(StandardCharsets.UTF_8));
        assertNull(local.readCachedProject(project));
        index.put("name", "Field notes Δθ").put("revision", 1);
        byte[] pretty = index.toString(2).getBytes(StandardCharsets.UTF_8);
        writeFile(new File(fixtureRoot, "Verified cache/index.json"), pretty);
        assertEquals(index.toString(), local.readProject(project).toString());
        assertEquals(index.toString(), local.readCachedProject(project).toString());
        String id = index.getString("id");
        assertNull(local.readCachedUpdate(project, id, 1));
        assertNull(local.readCachedUpdate(project, id, 2));
        assertNull(local.readCachedUpdate(project, other.getString("id"), 0));
        assertEquals(index.toString(), local.readCachedUpdate(project, id, 0).toString());
        local.saveText(project, "note", "Reading Δθ", fixtureMetadata());
        assertEquals(2, local.readCachedUpdate(project, id, 1).getLong("revision"));
        assertNull(local.readCachedUpdate(project, id, 2));
        JSONObject updated = local.readCachedProject(project);
        assertEquals(2, updated.getLong("revision"));
        assertEquals("Reading Δθ", entryById(updated, "note").getString("text"));
        assertEquals(local.readProject(project).toString(), updated.toString());
    }

    @Test public void rejectedEditKeepsTheLastOpenedNotebookAvailableOffline() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Last opened");
        local.saveText(project, "entry", "Keep this note", fixtureMetadata());
        JSONObject opened = local.readProject(project);
        assertEquals("Last opened", local.projectListName(project));
        String originalId = opened.getString("id");
        JSONObject replacement = new JSONObject(opened.toString()).put("id", UUID.randomUUID().toString())
                .put("name", "Other notebook").put("entries", new JSONArray()).put("revision", opened.getLong("revision") + 1);
        File index = new File(fixtureRoot, "Last opened/index.json");
        writeFile(index, replacement.toString().getBytes(StandardCharsets.UTF_8));
        writeFile(new File(index.getParentFile(), "index.pending.json"), replacement.toString().getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> local.editEntry(project, "entry", null, "An edit", fixtureMetadata(),
                null, true, originalId));
        assertEquals(originalId, local.knownProjectId(project));
        JSONObject cached = local.readCachedProject(project);
        assertNotNull("Rejecting another project must not evict the opened notebook", cached);
        assertEquals(opened.toString(), cached.toString());
        assertEquals("Last opened", local.projectListName(project));
        assertEquals(replacement.toString(), local.readProject(project).toString());
        assertEquals(replacement.toString(), local.readCachedProject(project).toString());
        assertEquals("Other notebook", local.projectListName(project));
    }

    @Test public void preparedCopiesIsolateContainersAndKeepWireLimitsWithoutReplacingLongText() throws Exception {
        ProjectStore local = isolatedQueue();
        Uri project = local.createWorkingProject(fixtureTree, "Prepared copy");
        WorkingProjectFiles files = new WorkingProjectFiles(local);
        JSONObject source = populatedIndex(local, project, 2);
        String body = entryById(source, "log-0").getString("text");
        StringBuilder mutable = new StringBuilder("field equipment");
        JSONObject extra = new JSONObject().put("caption", mutable)
                .put("values", new JSONArray().put(JSONObject.NULL).put(57).put(0.75).put(true));
        source.put("futureField", extra);
        String encoded = source.toString();
        WorkingProjectFiles.IndexCopy prepared = files.prepare(source);
        mutable.append(" changed");
        extra.getJSONArray("values").put("changed");
        source.getJSONArray("entries").getJSONObject(0).put("text", "changed");
        assertEquals(encoded, new String(prepared.bytes, StandardCharsets.UTF_8));
        assertEquals(encoded, prepared.index.toString());
        assertEquals("field equipment", prepared.index.getJSONObject("futureField").getString("caption"));
        assertTrue("Immutable body can stay shared with the frozen snapshot",
                body == entryById(prepared.index, "log-0").getString("text"));

        JSONObject nested = source;
        for (int level = 1; level < ProjectJson.MAX_DEPTH; level++) {
            JSONObject next = new JSONObject();
            nested.put("child", next);
            nested = next;
        }
        files.prepare(source);
        nested.put("another", new JSONObject());
        assertThrows(ProjectJson.LimitExceededException.class, () -> files.prepare(source));
        source.remove("child");
        JSONArray many = new JSONArray();
        for (int i = 0; i < ProjectJson.MAX_TOKENS; i++) many.put(0);
        source.put("many", many);
        assertThrows(ProjectJson.LimitExceededException.class, () -> files.prepare(source));
    }

    @Test public void preparedIndexIdentityCannotBeChangedAfterEncoding() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Prepared identity");
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var base = files.readCopy(project);
        JSONObject index = ProjectJson.copyObject(base.index);
        String before = index.toString();
        String id = index.getString("id");
        index.put("revision", index.getLong("revision") + 1).put("id", UUID.randomUUID().toString());
        WorkingProjectFiles.IndexCopy prepared = files.prepare(index);
        index.put("id", id);
        assertThrows(IOException.class, () -> files.writeIndex(project, base, prepared));
        assertEquals(before, store.readProject(project).toString());
    }

    @Test public void externalEditAtTheSameRevisionDuringMediaCopyIsPreserved() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Concurrent edit");
        File index = new File(fixtureRoot, "Concurrent edit/index.json");
        byte[] external = store.readProject(project).put("name", "Edit during media copy")
                .toString().getBytes(StandardCharsets.UTF_8);
        TestDocumentsProvider.beforeNextMediaRename(() -> {
            try { Files.write(index.toPath(), external); }
            catch (IOException failure) { throw new AssertionError(failure); }
        });
        byte[] photo = encodedPhoto(0xff812341);
        File original = fixtureFile("photo", photo);
        long at = System.currentTimeMillis();
        assertThrows(IOException.class, () -> store.saveCapture(project, "photo", "photo", original,
                at, at, fixtureMetadata(), "complete"));
        assertArrayEquals(external, readFile(index));
        assertArrayEquals(photo, readFile(original));
        assertEquals(1, store.retryPending());
        assertEquals("Edit during media copy", store.projectListName(project));
        JSONObject saved = store.readProject(project);
        assertEquals("Edit during media copy", saved.getString("name"));
        assertEquals(1, saved.getJSONArray("entries").length());
    }

    @Test public void indexedRetryKeepsThePrivateCopyIfItsEntryDisappearsDuringRepair() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Changing index");
        JSONObject removed = store.readProject(project);
        byte[] photo = encodedPhoto(0xff253d66);
        long at = System.currentTimeMillis();
        JSONObject media = saveFixture(project, "observation", "photo", photo, at, at);
        File pending = pendingFiles.get(0);
        File folder = new File(fixtureRoot, "Changing index");
        File external = new File(folder, media.getString("path"));
        assertInsideFixture(external);
        Files.move(external.toPath(), pending.toPath());
        removed.put("revision", store.readProject(project).getLong("revision") + 1);
        byte[] changed = removed.toString().getBytes(StandardCharsets.UTF_8);
        TestDocumentsProvider.beforeNextMediaRename(() -> {
            try {
                Files.write(new File(folder, "index.json").toPath(), changed);
                Files.write(new File(folder, "index.pending.json").toPath(), changed);
            } catch (IOException failure) { throw new AssertionError(failure); }
        });
        assertThrows(IOException.class, () -> store.saveCapture(project, "observation", "photo",
                pending, at, at, fixtureMetadata(), "complete"));
        assertArrayEquals(photo, readFile(pending));
        assertTrue(new File(pending.getPath() + ".json").isFile());
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        assertEquals(1, store.retryPending());
        assertArrayEquals(photo, readFile(external));
        assertEquals(1, store.readProject(project).getJSONArray("entries").length());
    }

    @Test public void indexedRetryRejectsTheSameMediaIdUnderAnotherEntry() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Moved original");
        String entryId = UUID.randomUUID().toString();
        byte[] photo = encodedPhoto(0xff253d66);
        long at = System.currentTimeMillis();
        JSONObject media = saveFixture(working, entryId, "photo", photo, at, at);
        File pending = pendingFiles.get(0);
        File external = new File(new File(fixtureRoot, "Moved original"), media.getString("path"));
        Files.copy(external.toPath(), pending.toPath());
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var previous = files.readCopy(working);
        JSONObject moved = ProjectJson.copyObject(previous.index);
        entryById(moved, entryId).put("id", "different-entry");
        moved.put("revision", moved.getLong("revision") + 1);
        files.writeIndex(working, previous, files.prepare(moved));
        assertThrows(IOException.class, () -> store.saveCapture(working, entryId, "photo", pending,
                at, at, fixtureMetadata(), "complete"));
        assertArrayEquals(photo, readFile(pending));
        assertArrayEquals(photo, readFile(external));
        assertEquals(moved.toString(), store.readProject(working).toString());
    }

    @Test public void folderMirrorsRecoverNewerRevisionsAndRejectConflictingCopies() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Mirrors");
        File directory = new File(fixtureRoot, "Mirrors");
        File canonical = new File(directory, "index.json");
        File pending = new File(directory, "index.pending.json");
        byte[] initial = readFile(canonical);
        String entryId = UUID.randomUUID().toString();
        store.saveText(working, entryId, "First", fixtureMetadata());
        byte[] current = readFile(canonical);
        assertArrayEquals(current, readFile(pending));
        TestDocumentsProvider.monitorReads(store.children(working).get("index.pending.json").uri, 2);
        assertThrows(IOException.class, () -> store.readProject(working));
        assertThrows(IOException.class, () -> store.updateEntry(working, entryId, null, "Second"));
        assertArrayEquals(current, readFile(canonical));
        assertArrayEquals(current, readFile(pending));
        writeFile(canonical, initial);
        assertEquals("First", entryById(store.readProject(working), entryId).getString("text"));
        writeFile(canonical, current);
        writeFile(pending, initial);
        assertEquals("First", entryById(store.readProject(working), entryId).getString("text"));
        byte[] conflict = new JSONObject(new String(current, StandardCharsets.UTF_8))
                .put("name", "External edit").toString().getBytes(StandardCharsets.UTF_8);
        writeFile(pending, conflict);
        assertThrows(IOException.class, () -> store.readProject(working));
        assertThrows(IOException.class, () -> store.updateEntry(working, entryId, null, "Second"));
        assertArrayEquals(current, readFile(canonical));
        assertArrayEquals(conflict, readFile(pending));
        writeFile(pending, new byte[]{'{'});
        assertEquals("First", entryById(store.readProject(working), entryId).getString("text"));
    }

    @Test public void failedFinishPreservesWorkingProjectForRetry() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Retry finish");
        String entryId = UUID.randomUUID().toString();
        byte[] photo = encodedPhoto(0xff253d66);
        long now = System.currentTimeMillis();
        JSONObject media = saveFixture(working, entryId, "photo", photo, now, now);
        store.updateEntry(working, entryId, "Keep this note", "Keep this draft");
        JSONObject before = store.readProject(working);
        File original = new File(new File(fixtureRoot, "Retry finish"), media.getString("path"));
        writeFile(original, new byte[]{1});
        assertThrows(IOException.class, () -> store.finishWorkingProject(working));
        assertEquals(working, store.currentProject());
        assertEquals(before.toString(), store.readProject(working).toString());
        assertEquals(0, exportedZipCount());

        writeFile(original, photo);
        Uri finished = store.finishWorkingProject(working);
        assertEquals(working, finished);
        assertEquals("Keep this draft", entryById(store.readProject(finished), entryId).getString("text"));
        assertArrayEquals(photo, bytes(store.mediaUri(finished, media.getString("path"))));
        assertEquals(0, exportedZipCount());
    }

    @Test public void finishRechecksBothIndexesAfterVerifyingMediaBeforeRepair() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Finish race");
        File folder = new File(fixtureRoot, "Finish race");
        File index = new File(folder, "index.json");
        File pending = new File(folder, "index.pending.json");
        byte[] initial = readFile(index);
        long at = System.currentTimeMillis();
        JSONObject media = saveFixture(project, "photo", "photo", encodedPhoto(0xff526455), at, at);
        Uri source = store.mediaUri(project, media.getString("path"));
        byte[] latest = readFile(pending);
        JSONObject changed = store.readProject(project);
        byte[] replacement = changed.put("revision", changed.getLong("revision") + 1).put("name", "External edit")
                .toString().getBytes(StandardCharsets.UTF_8);
        for (File target : new File[]{index, pending}) {
            writeFile(index, target == index ? initial : latest);
            writeFile(pending, latest);
            AtomicInteger reads = TestDocumentsProvider.monitorReads(source, 0, () -> {
                try { Files.write(target.toPath(), replacement); }
                catch (IOException failure) { throw new AssertionError(failure); }
            });
            assertThrows(IOException.class, () -> store.finishWorkingProject(project));
            assertTrue(reads.get() > 0);
            TestDocumentsProvider.clearFailures();
            assertEquals(project, store.currentProject());
            assertArrayEquals(target == index ? replacement : latest, readFile(index));
            assertArrayEquals(target == pending ? replacement : latest, readFile(pending));
        }
        writeFile(index, initial);
        writeFile(pending, latest);
        assertEquals(project, store.finishWorkingProject(project));
        assertArrayEquals(latest, readFile(index));
    }

    @Test public void interruptedLegacyFinishLeavesTheFolderAndDoesNotRewriteTheZip() throws Exception {
        verifyLegacyFinishRecovery(false);
    }

    @Test public void committedLegacyFinishRemainsReadableAfterRetiringItsJournal() throws Exception {
        verifyLegacyFinishRecovery(true);
    }

    private void verifyLegacyFinishRecovery(boolean committed) throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Older Finish");
        JSONObject index = store.readProject(working);
        byte[] snapshot = zip(Collections.singletonMap("index.json", index.toString().getBytes(StandardCharsets.UTF_8)));
        byte[] external = committed ? snapshot : new byte[]{1, 2, 3};
        Uri archive = writeArchive("Older Finish.zip", external);
        String key = sha256(archive.toString().getBytes(StandardCharsets.UTF_8));
        File publication = new File(new File(context.getFilesDir(), "archive-publications"), key);
        File retired = new File(context.getNoBackupFilesDir(), "retired-zip-finishes");
        assertTrue(publication.mkdirs());
        Files.write(new File(publication, "next.zip").toPath(), snapshot);
        JSONObject record = new JSONObject().put("schemaVersion", 1).put("projectUri", archive.toString())
                .put("projectId", index.getString("id")).put("purpose", "finish")
                .put("nextSha256", sha256(snapshot)).put("nextBytes", snapshot.length);
        Files.write(new File(publication, "publication.json").toPath(), record.toString().getBytes(StandardCharsets.UTF_8));
        try {
            if (!committed) assertArchiveRejected(archive);
            store.retryPending();
            assertArrayEquals(external, bytes(archive));
            assertFalse(new File(publication, "publication.json").exists());
            assertEquals(working, store.currentProject());
            assertEquals(index.toString(), store.readProject(working).toString());
            assertEquals(working, store.finishWorkingProject(working));
            assertEquals(1, exportedZipCount());
            if (committed) {
                assertEquals(index.getString("id"), store.readProject(archive).getString("id"));
                Uri imported = store.importWorkingProject(archive, fixtureTree);
                assertFalse(store.isArchive(imported));
                assertEquals(index.getString("id"), store.readProject(imported).getString("id"));
                assertEquals(1, exportedZipCount());
                assertArrayEquals(external, bytes(archive));
            } else {
                File[] retained = retired.listFiles(file -> file.getName().startsWith(key + "-"));
                assertNotNull(retained);
                assertEquals(1, retained.length);
                assertArrayEquals(snapshot, readFile(new File(retained[0], "next.zip")));
            }
        } finally {
            File[] retained = retired.listFiles(file -> file.getName().startsWith(key + "-"));
            if (retained != null) for (File owned : retained) deletePublicationTree(owned, owned);
        }
    }

    @Test public void importingAPendingLegacyCaptureRecoversItIntoTheFolderWithoutRewritingItsSource() throws Exception {
        Uri source = createProject("Pending archive capture");
        byte[] sourceBefore = bytes(source);
        byte[] recording = "Retained original from a prior ZIP save".getBytes(StandardCharsets.UTF_8);
        File pending = fixtureFile("audio", recording);
        String entryId = UUID.randomUUID().toString();
        long started = Instant.parse("2026-11-05T15:00:00Z").toEpochMilli();
        JSONObject metadata = fixtureMetadata();
        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        assertThrows(IOException.class, () -> store.saveCapture(source, entryId, "audio", pending,
                started, started + 4_000L, metadata, "complete"));
        assertArrayEquals(recording, readFile(pending));
        assertArrayEquals(sourceBefore, bytes(source));

        Uri pickerAlias = DocumentsContract.buildDocumentUri(source.getAuthority(), DocumentsContract.getDocumentId(source));
        assertNotEquals(source, pickerAlias);
        Uri recovered = store.importWorkingProject(pickerAlias, fixtureTree);
        assertFalse(store.isArchive(recovered));
        JSONObject media = entryById(store.readProject(recovered), entryId).getJSONArray("media").getJSONObject(0);
        assertArrayEquals(recording, bytes(store.mediaUri(recovered, media.getString("path"))));
        store.retryPending();
        assertFalse(pending.exists());
        assertEquals(recovered, store.importWorkingProject(source, fixtureTree));
        assertEquals(recovered, store.importWorkingProject(pickerAlias, fixtureTree));
        assertEquals(1, entryById(store.readProject(recovered), entryId).getJSONArray("media").length());
        assertArrayEquals(sourceBefore, bytes(source));
        assertEquals(1, exportedZipCount());
    }

    @Test public void anEarlierImportWithoutADestinationIdAlsoNeedsConfirmation() throws Exception {
        ProjectStore queue = isolatedQueue();
        Uri source = createProject("Already imported");
        File pending = queue.newPendingFile("photo");
        byte[] photo = encodedPhoto(0xff324879);
        writeFile(pending, photo);
        long at = System.currentTimeMillis();
        TestDocumentsProvider.failZipReads(source, 1);
        assertThrows(IOException.class, () -> queue.saveCapture(source, "old-import", "photo", pending,
                at, at, fixtureMetadata(), "complete"));
        Uri working = store.importWorkingProject(source, fixtureTree);
        String id = store.knownProjectId(working);
        String key = "imported-project-id:" + source;
        assertEquals(id, bookmarks.getString(key, null));
        assertTrue(bookmarks.edit().remove(key).commit());
        assertEquals(0, queue.retryPending());
        assertTrue(queue.pendingSnapshot(working).needsConfirmation());
        assertEquals(0, queue.pendingEntries(working).length());
        var review = queue.reviewUnsavedCaptures(working, id);
        assertEquals(1, review.older().size());
        beforeAutomaticSave(() -> {
            queue.confirmOlderCapture(review.older().get(0));
            assertEquals(1, queue.retryPending());
            return null;
        });
        assertFalse(pending.exists());
        JSONObject item = entryById(store.readProject(working), "old-import").getJSONArray("media").getJSONObject(0);
        assertArrayEquals(photo, bytes(store.mediaUri(working, item.getString("path"))));
    }

    @Test public void finishWaitsForAPendingCaptureRoutedFromTheLegacySource() throws Exception {
        Uri source = createProject("Legacy capture awaiting retry");
        byte[] sourceBefore = bytes(source);
        byte[] original = encodedPhoto(0xff253d66);
        File pending = fixtureFile("photo", original);
        String entryId = UUID.randomUUID().toString();
        long capturedAt = Instant.parse("2026-11-05T15:00:00Z").toEpochMilli();
        TestDocumentsProvider.failZipReads(source, 1);
        assertThrows(IOException.class, () -> store.saveCapture(source, entryId, "photo", pending,
                capturedAt, capturedAt, fixtureMetadata(), "complete"));

        Uri working = store.importWorkingProject(source, fixtureTree);
        assertEquals(0, store.readProject(working).getJSONArray("entries").length());
        IOException failure = assertThrows(IOException.class, () -> store.finishWorkingProject(working));
        assertTrue(failure.getMessage().contains("pending saves"));
        assertEquals(working, store.currentProject());
        assertArrayEquals(original, readFile(pending));

        File directory = new File(fixtureRoot, store.document(working).name);
        File index = new File(directory, "index.json");
        File mirror = new File(directory, "index.pending.json");
        byte[] imported = readFile(index);
        String replacementId = UUID.randomUUID().toString();
        byte[] replacement = store.readProject(working).put("id", replacementId).toString().getBytes(StandardCharsets.UTF_8);
        writeFile(index, replacement);
        writeFile(mirror, replacement);
        assertEquals(replacementId, store.readProject(working).getString("id"));
        assertEquals(0, store.pendingEntries(working).length());
        assertThrows(IOException.class, () -> store.importWorkingProject(source, fixtureTree));
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(replacement, readFile(index));
        assertArrayEquals(replacement, readFile(mirror));
        assertArrayEquals(original, readFile(pending));
        writeFile(index, imported);
        writeFile(mirror, imported);
        assertNotEquals(replacementId, store.readProject(working).getString("id"));
        assertEquals(1, store.pendingEntries(working).length());
        store.retryPending();
        assertFalse(pending.exists());
        assertEquals(working, store.finishWorkingProject(working));
        JSONObject media = entryById(store.readProject(working), entryId).getJSONArray("media").getJSONObject(0);
        assertArrayEquals(original, bytes(store.mediaUri(working, media.getString("path"))));
        assertArrayEquals(sourceBefore, bytes(source));
        assertEquals(1, exportedZipCount());
    }

    @Test public void finishWaitsForAnOlderWatchReceiptRoutedToTheFolder() throws Exception {
        Uri source = createProject("Earlier watch recording destination");
        Uri working = store.importWorkingProject(source, fixtureTree);
        assertEquals(source, store.beginWatchTransfer(source, false));
        try {
            IOException failure = assertThrows(IOException.class, () -> store.finishWorkingProject(working));
            assertTrue(failure.getMessage().contains("watch recording"));
            assertEquals(working, store.currentProject());
        } finally { store.endWatchTransfer(); }

        assertEquals(working, store.finishWorkingProject(working));
        assertThrows(IOException.class, () -> store.beginWatchTransfer(source, false));
        store.setCurrentProject(working);
        try { assertEquals(source, store.beginWatchTransfer(source, false)); }
        finally { store.endWatchTransfer(); }
    }

    @Test public void savedAudioAutomaticallyGetsItsOwnTranscriptInTheFinishedFolder() throws Exception {
        Uri working = store.createWorkingProject(fixtureTree, "Spoken project");
        String entryId = UUID.randomUUID().toString();
        byte[] spoken = readAll(InstrumentationRegistry.getInstrumentation().getContext().getAssets()
                .open("spoken-aac-stereo.m4a"));
        long start = Instant.parse("2026-11-09T18:00:00Z").toEpochMilli();
        JSONObject original = saveFixture(working, entryId, "audio", spoken, start, start + 6_000L);
        store.updateEntry(working, entryId, "Recorded observation", "Keep my typed note");
        assertEquals(0, exportedZipCount());

        // The save must enqueue the Android job itself. Force only its scheduling
        // window so a device's JobScheduler quotas cannot delay instrumentation.
        String command = "cmd jobscheduler run -f " + context.getPackageName() + " " + AudioTranscriptionJob.JOB_ID;
        ParcelFileDescriptor scheduled = InstrumentationRegistry.getInstrumentation().getUiAutomation()
                .executeShellCommand(command);
        String result = new String(readAll(new ParcelFileDescriptor.AutoCloseInputStream(scheduled)), StandardCharsets.UTF_8);
        JSONObject entry;
        JSONObject media;
        JSONObject transcript;
        long deadline = SystemClock.elapsedRealtime() + 45_000L;
        do {
            entry = entryById(store.readProject(working), entryId);
            media = entry.getJSONArray("media").getJSONObject(0);
            transcript = media.getJSONObject("transcript");
            if (!"pending".equals(transcript.getString("status"))) break;
            SystemClock.sleep(100L);
        } while (SystemClock.elapsedRealtime() < deadline);
        assertEquals("Unexpected transcription status after JobScheduler reported " + result,
                "complete", transcript.getString("status"));
        assertTrue(transcript.getString("text").contains("blue notebook is on the table"));
        assertEquals("Keep my typed note", entry.getString("text"));
        assertEquals(original.getString("id"), media.getString("id"));
        assertEquals(sha256(spoken), media.getString("sha256"));
        assertArrayEquals(spoken, bytes(store.mediaUri(working, original.getString("path"))));
        assertEquals(0, exportedZipCount());

        Uri finished = store.finishWorkingProject(working);
        assertEquals(working, finished);
        JSONObject exportedAudio = entryById(store.readProject(finished), entryId).getJSONArray("media").getJSONObject(0);
        assertEquals(transcript.getString("text"), exportedAudio.getJSONObject("transcript").getString("text"));
        assertArrayEquals(spoken, bytes(store.mediaUri(finished, original.getString("path"))));
        assertEquals(0, exportedZipCount());
    }

    @Test public void latestCreatedProjectPersistsIndependentlyOfSelectionOpeningAndImport() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri first = createProject("Created first");
        Uri latest = createProject("Created latest");
        store.setCurrentProject(first);
        assertEquals(latest, store.lastCreatedProject());

        Uri opened = writeEmptyProjectArchive("Opened newer elsewhere.zip", "2099-01-01T00:00:00Z");
        store.readProject(opened);
        store.rememberProject(opened);
        store.setCurrentProject(opened);
        assertEquals(latest, store.lastCreatedProject());

        File legacy = new File(fixtureRoot, "Imported legacy");
        assertTrue(legacy.mkdir());
        byte[] source = emptyIndex("Imported legacy").put("createdAt", "2100-01-01T00:00:00Z")
                .toString().getBytes(StandardCharsets.UTF_8);
        writeFile(new File(legacy, "index.json"), source);
        Uri legacyTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + "/" + legacy.getName());
        Uri imported = store.importLegacyProject(legacyTree, fixtureTree);
        ownedArchives.add(imported);
        assertEquals(imported, store.currentProject());
        assertEquals(latest, store.lastCreatedProject());
        assertEquals(latest, new ProjectStore(context).lastCreatedProject());
        assertEquals(latest.toString(), bookmarks.getString("last-created-project", null));
        assertArrayEquals(source, readFile(new File(legacy, "index.json")));
    }

    @Test public void failedCreationDoesNotChangeLatestCreatedProject() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri latest = createProject("Successful creation");
        Uri failed = DocumentsContract.buildDocumentUriUsingTree(fixtureTree,
                "root:" + fixtureRoot.getName() + "/Failed creation.zip");
        ownedArchives.add(failed);
        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        try {
            store.createProject(fixtureTree, "Failed creation");
            fail("The fixture must fail before project creation completes");
        } catch (IOException expected) {
            assertEquals(latest, store.lastCreatedProject());
            assertEquals(latest, new ProjectStore(context).lastCreatedProject());
            assertEquals(latest, store.currentProject());
        }
    }

    @Test public void unavailableLatestCreatedProjectNeverFallsBackToAnOlderProject() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri older = createProject("Accessible older project");
        Uri latest = createProject("Unavailable latest project");
        store.setCurrentProject(older);
        TestDocumentsProvider.failZipReads(latest, 1);
        assertEquals(latest, new ProjectStore(context).lastCreatedProject());
        try {
            store.readProject(latest);
            fail("Latest-project lookup must not consume provider access failures");
        } catch (IOException expected) { assertNotNull(expected.getMessage()); }
        assertTrue(new File(fixtureRoot, "Unavailable latest project.zip").delete());
        assertEquals(latest, store.lastCreatedProject());
        assertEquals(older, store.currentProject());
    }

    @Test public void upgradeLatestProjectUsesCreationTimeAndDeterministicTiesWithoutChangingPreferences() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri older = writeEmptyProjectArchive("A earlier.zip", "2026-11-05T15:00:00.000000001Z");
        Uri later = writeEmptyProjectArchive("Z later.zip", "2026-11-05T15:00:00.000000002Z");
        store.rememberProject(later);
        store.setCurrentProject(older);
        byte[] olderBytes = bytes(older), laterBytes = bytes(later);
        assertEquals("Submillisecond differences are creation order, not URI ties", later, store.lastCreatedProject());
        Uri tied = writeEmptyProjectArchive("B same time.zip", "2026-11-05T15:00:00.000000002Z");
        store.rememberProject(tied);
        assertEquals(tied, store.lastCreatedProject());
        assertEquals(tied, new ProjectStore(context).lastCreatedProject());
        assertEquals(older, store.currentProject());
        assertFalse("Only successful creation writes the explicit latest-project preference", bookmarks.contains("last-created-project"));
        assertArrayEquals(olderBytes, bytes(older));
        assertArrayEquals(laterBytes, bytes(later));
    }

    @Test public void upgradeLatestProjectRejectsIndeterminateBookmarksAndReturnsNullOnlyWhenEmpty() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        assertNull(store.lastCreatedProject());
        for (String invalid : new String[]{"not JSON", "[null]", "[42]", "[\"\"]", "[] garbage", "[] {}"}) {
            assertTrue(bookmarks.edit().putString("projects", invalid).commit());
            try { store.lastCreatedProject(); fail("Malformed bookmark inventory cannot mean there are no projects"); }
            catch (IOException expected) { assertNotNull(expected.getMessage()); }
        }
        assertTrue(bookmarks.edit().clear().commit());
        Uri older = writeEmptyProjectArchive("Known older.zip", "2025-01-01T00:00:00Z");
        Uri unknown = writeEmptyProjectArchive("Unavailable bookmark.zip", "2026-01-01T00:00:00Z");
        store.setCurrentProject(older);
        store.rememberProject(unknown);
        TestDocumentsProvider.failZipReads(unknown, 1);
        byte[] before = bytes(older);
        try { store.lastCreatedProject(); fail("An unreadable bookmark could be newer; do not guess an older target"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("could not be determined")); }
        assertEquals(older, store.currentProject());
        assertFalse(bookmarks.contains("last-created-project"));
        assertArrayEquals(before, bytes(older));
    }

    @Test public void upgradeLatestProjectDiscoveryNeverRepairsAnUnreadableArchive() throws Exception {
        assertTrue(bookmarks.edit().clear().commit());
        Uri project = createProject("Discovery must not recover");
        File pending = prepareFailedAudioPublication(project, Instant.parse("2026-11-05T15:00:00Z").toEpochMilli(),
                "Retained pending audio fixture".getBytes(StandardCharsets.UTF_8));
        byte[] original = readFile(pending);
        byte[] broken = "Externally unreadable ZIP while a private backup exists".getBytes(StandardCharsets.UTF_8);
        File canonical = new File(fixtureRoot, "Discovery must not recover.zip");
        writeFile(canonical, broken);
        assertTrue(bookmarks.edit().remove("last-created-project").commit());
        try { store.lastCreatedProject(); fail("Discovery must not repair a bookmarked source to determine its creation time"); }
        catch (IOException expected) { assertNotNull(expected.getMessage()); }
        assertArrayEquals(broken, readFile(canonical));
        assertArrayEquals(original, readFile(pending));
        assertEquals(project, store.currentProject());
        assertFalse(bookmarks.contains("last-created-project"));
    }

    @Test public void interruptedZipCleanupPreservesPlaybackRecoveryAndUnrelatedFiles() throws Exception {
        Uri source = createProject("Interrupted archive");
        byte[] original = "preserve this photo".getBytes(StandardCharsets.UTF_8);
        long at = Instant.parse("2026-11-05T10:00:00Z").toEpochMilli();
        JSONObject photo = saveFixture(source, "first", "photo", original, at, at);
        byte[] archive = bytes(source);
        ProjectStore local = isolatedQueue();
        File work = new File(fixtureRoot, "archive-work");
        File media = new File(fixtureRoot, "archive-media");
        assertTrue(work.mkdir());
        assertTrue(media.mkdir());
        File orphan = File.createTempFile("project-", ".zip", work);
        writeFile(orphan, archive);
        File partial = new File(media, sha256(original) + ".mp4.partial");
        writeFile(partial, original);
        File folder = new File(work, "project-1234.zip");
        assertTrue(folder.mkdir());
        List<File> keep = new ArrayList<>(Arrays.asList(new File(work, "project-notes.zip"),
                new File(work, "notes.zip"), new File(folder, "project-456.zip"),
                new File(media, "notes.partial"), new File(media, sha256(original) + ".jpg")));
        for (String name : new String[]{"archive-publications", "pending-captures", "working-project-edits"}) {
            File protectedDirectory = new File(fixtureRoot, name);
            assertTrue(protectedDirectory.mkdir());
            keep.add(new File(protectedDirectory, orphan.getName()));
        }
        for (File item : keep) writeFile(item, original);
        Uri imported = local.importWorkingProject(source, fixtureTree);
        assertFalse("Interrupted ZIP staging must be reclaimed", orphan.exists());
        assertFalse("Interrupted extraction must be reclaimed", partial.exists());
        assertTrue(folder.isDirectory());
        for (File item : keep) assertArrayEquals(item.getName(), original, readFile(item));
        assertArrayEquals(archive, bytes(source));
        assertArrayEquals(original, bytes(local.mediaUri(imported, photo.getString("path"))));
        assertEquals(sha256(original) + ".jpg", local.mediaUri(source, photo.getString("path")).getLastPathSegment());
    }

    @Test public void failedArchivePlaybackDoesNotLeaveAnExtraCopyOfTheOriginal() throws Exception {
        Uri source = createProject("Failed playback");
        byte[] original = "photo with a blocked cache destination".getBytes(StandardCharsets.UTF_8);
        long at = Instant.parse("2026-11-05T10:00:00Z").toEpochMilli();
        JSONObject photo = saveFixture(source, "first", "photo", original, at, at);
        ProjectStore local = isolatedQueue();
        File destination = new File(fixtureRoot, "archive-media/" + sha256(original) + ".jpg");
        assertTrue(destination.mkdirs());
        File keep = new File(destination, "keep");
        writeFile(keep, original);
        assertThrows(IOException.class, () -> local.mediaUri(source, photo.getString("path")));
        assertFalse("A failed extraction should not leave a whole media file",
                new File(destination.getPath() + ".partial").exists());
        assertArrayEquals(original, readFile(keep));
        assertArrayEquals(original, bytes(store.mediaUri(source, photo.getString("path"))));
    }

    @Test public void attachmentsPreserveOriginalTimesAndBytes() throws Exception {
        Uri project = createProject("Linked originals");
        long photoAt = Instant.parse("2026-11-05T15:10:00Z").toEpochMilli();
        long audioAt = photoAt + 8_000L;
        String entryId = UUID.randomUUID().toString();
        byte[] photoBytes = "JPEG storage fixture; not encoded media".getBytes(StandardCharsets.UTF_8);
        byte[] audioBytes = new byte[4096];
        for (int i = 0; i < audioBytes.length; i++) audioBytes[i] = (byte) (i * 31);

        JSONObject photo = saveFixture(project, entryId, "photo", photoBytes, photoAt, photoAt);
        JSONObject audio = saveFixture(project, entryId, "audio", audioBytes, audioAt, audioAt + 3_000L);
        JSONObject index = store.readProject(project);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(Instant.ofEpochMilli(photoAt).toString(), entry.getString("createdAt"));
        JSONArray media = entry.getJSONArray("media");
        assertEquals(2, media.length());
        assertEquals(Instant.ofEpochMilli(photoAt).toString(), media.getJSONObject(0).getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(audioAt).toString(), media.getJSONObject(1).getString("startedAt"));
        assertEquals(3_000L, media.getJSONObject(1).getLong("durationMs"));
        assertNotEquals(photo.getString("path"), audio.getString("path"));
        assertTrue(photo.getString("path").startsWith("media/"));
        assertArrayEquals(photoBytes, bytes(store.mediaUri(project, photo.getString("path"))));
        assertArrayEquals(audioBytes, bytes(store.mediaUri(project, audio.getString("path"))));
        assertFalse(pendingFiles.get(0).exists());
        assertFalse(pendingFiles.get(1).exists());
        assertTrue(store.isArchive(project));
        assertSingleExternalZip();
        Map<String, byte[]> members = archiveMembers(bytes(project));
        assertEquals(3, members.size());
        assertArrayEquals(photoBytes, members.get(photo.getString("path")));
        assertArrayEquals(audioBytes, members.get(audio.getString("path")));
        JSONObject archivedIndex = new JSONObject(new String(members.get("index.json"), StandardCharsets.UTF_8));
        assertEquals(index.getJSONArray("entries").toString(), archivedIndex.getJSONArray("entries").toString());
    }

    @Test public void copiedZipReopensWithoutBookmarksOrOriginalArchive() throws Exception {
        Uri project = createProject("Original project");
        long at = Instant.parse("2026-11-05T15:00:00Z").toEpochMilli();
        byte[] original = "Portable original bytes".getBytes(StandardCharsets.UTF_8);
        String linkedId = UUID.randomUUID().toString();
        JSONObject media = saveFixture(project, linkedId, "photo", original, at, at);
        store.saveText(project, linkedId, "Original apparatus description", fixtureMetadata());
        store.updateEntry(project, linkedId, "Apparatus at baseline", "Revised apparatus description\nSecond line retained.");
        JSONObject standalone = store.saveText(project, null, "A portable standalone note", defaultMetadataSnapshot());
        store.updateEntry(project, standalone.getString("id"), "Lab conditions", null);
        JSONObject originalIndex = store.readProject(project);
        assertSingleExternalZip();
        File source = new File(fixtureRoot, "Original project.zip");
        assertTrue(source.isFile());
        File copied = new File(fixtureRoot, "Copied elsewhere.zip");
        try (FileOutputStream output = new FileOutputStream(copied)) { output.write(bytes(project)); }
        assertTrue(source.delete());
        assertTrue(bookmarks.edit().clear().commit());

        // A plain document URI models ACTION_OPEN_DOCUMENT and carries no old tree.
        Uri copiedArchive = DocumentsContract.buildDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + "/" + copied.getName());
        ownedArchives.add(copiedArchive);
        ProjectStore fresh = new ProjectStore(context);
        assertTrue(fresh.projects().isEmpty());
        assertNull(fresh.currentProject());
        JSONObject reopened = fresh.readProject(copiedArchive);
        assertEquals(originalIndex.getString("id"), reopened.getString("id"));
        assertEquals(originalIndex.getJSONArray("entries").toString(), reopened.getJSONArray("entries").toString());
        assertEquals("Apparatus at baseline", entryById(reopened, linkedId).getString("title"));
        assertEquals("Revised apparatus description\nSecond line retained.", entryById(reopened, linkedId).getString("text"));
        assertEquals("Lab conditions", entryById(reopened, standalone.getString("id")).getString("title"));
        assertEquals(0, entryById(reopened, standalone.getString("id")).getJSONArray("media").length());
        assertArrayEquals(original, bytes(fresh.mediaUri(copiedArchive, media.getString("path"))));
        assertTrue(fresh.isArchive(copiedArchive));
        fresh.rememberProject(copiedArchive);
        fresh.setCurrentProject(copiedArchive);
        assertEquals(copiedArchive, fresh.currentProject());
        assertSingleExternalZip();
    }

    @Test public void textBeforeAudioAndLaterEditsKeepOneZipAndOriginalCapture() throws Exception {
        Uri project = createProject("Text and narration");
        String entryId = UUID.randomUUID().toString();
        long started = Instant.parse("2026-11-05T15:40:00Z").toEpochMilli();
        long ended = started + 12_000L;
        byte[] audioBytes = "Original narration bytes remain unchanged by note editing".getBytes(StandardCharsets.UTF_8);
        File pending = fixtureFile("audio", audioBytes);
        JSONObject captureMetadata = fixtureMetadata();
        store.beginCapture(project, entryId, "audio", pending, started, captureMetadata);

        // Text can be saved into the recording's entry before its audio finalizes.
        JSONObject textMetadata = defaultMetadataSnapshot();
        JSONObject initialText = store.saveText(project, entryId, "Pressure increasing.\nCheck valve A.", textMetadata);
        assertEquals(entryId, initialText.getString("id"));
        assertEquals(0, initialText.getJSONArray("media").length());
        assertEquals(textMetadata.toString(), initialText.getJSONObject("textMetadata").toString());
        assertEquals("enabled", initialText.getJSONObject("textMetadata").getJSONObject("optionalMetadata").getString("status"));
        assertTrue(pending.isFile());
        assertSingleExternalZip();

        JSONObject audio = store.saveCapture(project, entryId, "audio", pending, started, ended, captureMetadata, "complete");
        JSONObject attached = entryById(store.readProject(project), entryId);
        assertEquals(initialText.getString("createdAt"), attached.getString("createdAt"));
        assertEquals(initialText.getString("textCreatedAt"), attached.getString("textCreatedAt"));
        assertEquals(initialText.getString("text"), attached.getString("text"));
        assertEquals(1, attached.getJSONArray("media").length());
        assertEquals(Instant.ofEpochMilli(started).toString(), audio.getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(ended).toString(), audio.getString("endedAt"));
        assertEquals(12_000L, audio.getLong("durationMs"));
        assertFalse(pending.exists());

        JSONObject edited = store.updateEntry(project, entryId, "Valve A: pressure test", "Pressure stabilized.\nValve A closed at the end.");
        assertEquals("Valve A: pressure test", edited.getString("title"));
        assertEquals(initialText.getString("createdAt"), edited.getString("createdAt"));
        assertEquals(initialText.getString("textCreatedAt"), edited.getString("textCreatedAt"));
        assertEquals(textMetadata.toString(), edited.getJSONObject("textMetadata").toString());
        assertFalse(Instant.parse(edited.getString("textUpdatedAt")).isBefore(Instant.parse(initialText.getString("textUpdatedAt"))));
        assertEquals(audio.toString(), edited.getJSONArray("media").getJSONObject(0).toString());

        JSONObject standaloneMetadata = defaultMetadataSnapshot();
        long beforeText = System.currentTimeMillis();
        JSONObject standalone = store.saveText(project, null, "Ambient conditions entered without a recording.", standaloneMetadata);
        long afterText = System.currentTimeMillis();
        assertNotEquals(entryId, standalone.getString("id"));
        assertEquals(0, standalone.getJSONArray("media").length());
        long textCreated = Instant.parse(standalone.getString("textCreatedAt")).toEpochMilli();
        assertTrue(textCreated >= beforeText && textCreated <= afterText);
        assertEquals(standalone.getString("createdAt"), standalone.getString("textCreatedAt"));
        assertEquals(standaloneMetadata.toString(), standalone.getJSONObject("textMetadata").toString());
        assertNotNull(Instant.parse(standalone.getJSONObject("textMetadata").getString("observedAt")));
        store.updateEntry(project, standalone.getString("id"), "Ambient conditions", "Ambient conditions revised after observation.");

        JSONObject persisted = archivedIndex(bytes(project));
        assertEquals(2, persisted.getJSONArray("entries").length());
        assertEquals(edited.toString(), entryById(persisted, entryId).toString());
        JSONObject persistedStandalone = entryById(persisted, standalone.getString("id"));
        assertEquals("Ambient conditions", persistedStandalone.getString("title"));
        assertEquals("Ambient conditions revised after observation.", persistedStandalone.getString("text"));
        assertEquals(standalone.getString("createdAt"), persistedStandalone.getString("createdAt"));
        assertEquals(standalone.getString("textCreatedAt"), persistedStandalone.getString("textCreatedAt"));
        assertEquals(standaloneMetadata.toString(), persistedStandalone.getJSONObject("textMetadata").toString());
        assertEquals(0, persistedStandalone.getJSONArray("media").length());
        assertEquals(2, archiveMembers(bytes(project)).size());
        assertArrayEquals(audioBytes, archiveMembers(bytes(project)).get(audio.getString("path")));
        assertArrayEquals(audioBytes, bytes(store.mediaUri(project, audio.getString("path"))));
        assertEquals(project, store.currentProject());
        assertEquals(1, java.util.Collections.frequency(store.projects(), project));
        assertSingleExternalZip();
    }

    @Test public void failedTextEditRestoresPreviousZipAndRetriesExactlyOnce() throws Exception {
        Uri project = createProject("Retry edited note");
        String entryId = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T15:50:00Z").toEpochMilli();
        byte[] original = "Narration saved before a text edit failure".getBytes(StandardCharsets.UTF_8);
        JSONObject audio = saveFixture(project, entryId, "audio", original, at, at + 5_000L);
        store.saveText(project, entryId, "Original observation", fixtureMetadata());
        store.updateEntry(project, entryId, "Initial title", null);
        JSONObject beforeEntry = entryById(store.readProject(project), entryId);
        byte[] previousZip = bytes(project);
        int previousPending = store.pendingCount();

        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        try {
            store.updateEntry(project, entryId, "Corrected title", "Corrected observation retained for retry");
            fail("Injected failure during index-only publication must be reported");
        } catch (IOException expected) {
            assertArrayEquals("A failed edit must restore the exact previous project ZIP", previousZip, bytes(project));
        }
        assertEquals(previousPending + 1, store.pendingCount());
        assertEquals(beforeEntry.toString(), entryById(archivedIndex(bytes(project)), entryId).toString());
        assertSingleExternalZip();

        ProjectStore restarted = new ProjectStore(context);
        assertEquals(1, restarted.retryPending());
        assertEquals(previousPending, restarted.pendingCount());
        JSONObject recoveredIndex = restarted.readProject(project);
        assertEquals(1, recoveredIndex.getJSONArray("entries").length());
        JSONObject recovered = entryById(recoveredIndex, entryId);
        assertEquals("Corrected title", recovered.getString("title"));
        assertEquals("Corrected observation retained for retry", recovered.getString("text"));
        assertEquals(beforeEntry.getString("createdAt"), recovered.getString("createdAt"));
        assertEquals(beforeEntry.getString("textCreatedAt"), recovered.getString("textCreatedAt"));
        assertEquals(beforeEntry.getJSONObject("textMetadata").toString(), recovered.getJSONObject("textMetadata").toString());
        assertEquals(beforeEntry.getJSONArray("media").toString(), recovered.getJSONArray("media").toString());
        assertArrayEquals(original, bytes(restarted.mediaUri(project, audio.getString("path"))));
        assertEquals(2, archiveMembers(bytes(project)).size());
        byte[] committed = bytes(project);
        assertEquals(0, restarted.retryPending());
        assertArrayEquals("A second retry must not republish or duplicate the edit", committed, bytes(project));
        JSONObject repeated = restarted.saveText(project, entryId, recovered.getString("text"), fixtureMetadata());
        assertEquals(recovered.toString(), repeated.toString());
        assertArrayEquals("Repeating the same text with its stable entry ID must be a no-op", committed, bytes(project));
        assertEquals(project, restarted.currentProject());
        assertSingleExternalZip();
    }

    @Test public void failedZipPublicationRestoresPreviousArchiveAndRetriesWithoutDuplicates() throws Exception {
        Uri project = createProject("Retry project");
        byte[] previousZip = bytes(project);
        int previousPending = store.pendingCount();
        long at = Instant.parse("2026-11-05T15:20:00Z").toEpochMilli();
        String entryId = UUID.randomUUID().toString();
        byte[] original = "A capture that must survive index-write failure".getBytes(StandardCharsets.UTF_8);
        File pending = fixtureFile("audio", original);
        JSONObject metadata = fixtureMetadata();
        store.beginCapture(project, entryId, "audio", pending, at, metadata);
        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        try {
            store.saveCapture(project, entryId, "audio", pending, at, at + 4_000L, metadata, "complete");
            fail("Injected archive publication failure must be reported");
        } catch (IOException expected) {
            assertTrue("The local original must survive failed archive publication", pending.isFile());
        }
        assertEquals(previousPending + 1, store.pendingCount());
        assertArrayEquals(original, readFile(pending));
        assertArrayEquals("Previous ZIP must be restored after the failed/truncated provider write", previousZip, bytes(project));
        JSONObject canonicalBeforeRetry = archivedIndex(bytes(project));
        assertEquals(0, canonicalBeforeRetry.getJSONArray("entries").length());
        assertSingleExternalZip();

        ProjectStore restarted = new ProjectStore(context);
        assertEquals(1, restarted.retryPending());
        assertFalse(pending.exists());
        assertEquals(previousPending, restarted.pendingCount());
        JSONObject canonical = archivedIndex(bytes(project));
        assertEquals(1, canonical.getJSONArray("entries").length());
        JSONArray media = canonical.getJSONArray("entries").getJSONObject(0).getJSONArray("media");
        assertEquals(1, media.length());
        assertArrayEquals(original, bytes(restarted.mediaUri(project, media.getJSONObject(0).getString("path"))));
        assertEquals(2, archiveMembers(bytes(project)).size());
        assertSingleExternalZip();
        assertEquals(0, restarted.retryPending());
    }

    @Test public void legacyFolderConversionPreservesOriginalsAndRelationships() throws Exception {
        File legacy = new File(fixtureRoot, "Legacy beta1");
        File legacyMedia = new File(legacy, "media");
        assertTrue(legacyMedia.mkdirs());
        byte[] original = "Original legacy project media bytes".getBytes(StandardCharsets.UTF_8);
        JSONObject index = indexedFixture("Legacy beta1", "photo_fixture.jpg", original);
        byte[] indexBytes = index.toString(2).getBytes(StandardCharsets.UTF_8);
        writeFile(new File(legacy, "index.json"), indexBytes);
        writeFile(new File(legacyMedia, "photo_fixture.jpg"), original);
        Uri legacyTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + "/Legacy beta1");
        store.rememberProject(legacyTree);
        store.setCurrentProject(legacyTree);

        Uri archive = store.importLegacyProject(legacyTree, fixtureTree);
        ownedArchives.add(archive);
        assertTrue(store.isArchive(archive));
        assertFalse(store.projects().contains(legacyTree));
        assertEquals(1, java.util.Collections.frequency(store.projects(), archive));
        assertEquals(archive, store.currentProject());
        JSONObject converted = archivedIndex(bytes(archive));
        assertEquals(index.getString("id"), converted.getString("id"));
        assertEquals(index.getJSONArray("entries").toString(), converted.getJSONArray("entries").toString());
        assertArrayEquals(original, archiveMembers(bytes(archive)).get("media/photo_fixture.jpg"));
        assertArrayEquals("Legacy index must not be rewritten", indexBytes, readFile(new File(legacy, "index.json")));
        assertArrayEquals("Legacy media must remain unchanged", original, readFile(new File(legacyMedia, "photo_fixture.jpg")));
        assertEquals(2, legacy.listFiles().length);
        assertEquals(1, legacyMedia.listFiles().length);
    }

    @Test public void temporaryReadFailuresNeverOverwriteAnExternallyChangedProject() throws Exception {
        Uri project = createProject("Read failure conflict");
        JSONObject initialIndex = store.readProject(project);
        int baselinePending = store.pendingCount();
        long at = Instant.parse("2026-11-05T19:00:00Z").toEpochMilli();
        byte[] pendingBytes = "Local original awaiting safe publication".getBytes(StandardCharsets.UTF_8);
        File pending = prepareFailedAudioPublication(project, at, pendingBytes);

        // Another editor or sync client replaces the ZIP after our failed save.
        byte[] externalPhoto = "An externally added original must never be overwritten on a read error".getBytes(StandardCharsets.UTF_8);
        JSONObject externalIndex = indexedFixture(initialIndex.getString("name"), "external_photo.jpg", externalPhoto);
        externalIndex.put("id", initialIndex.getString("id"));
        externalIndex.put("createdAt", initialIndex.getString("createdAt"));
        externalIndex.put("revision", initialIndex.getLong("revision") + 1);
        Map<String, byte[]> members = new LinkedHashMap<>();
        members.put("index.json", externalIndex.toString().getBytes(StandardCharsets.UTF_8));
        members.put("media/external_photo.jpg", externalPhoto);
        byte[] externalZip = zip(members);
        File canonical = new File(fixtureRoot, "Read failure conflict.zip");
        writeFile(canonical, externalZip);

        TestDocumentsProvider.failZipReads(project, 1);
        try {
            store.readProject(project);
            fail("A transient provider read failure must be reported without writing a recovery copy");
        } catch (IOException expected) {
            assertArrayEquals(externalZip, readFile(canonical));
        }

        // retryPending checks the publication journal and then its capture journal.
        TestDocumentsProvider.failZipReads(project, 2);
        try {
            store.retryPending();
            fail("Unavailable external bytes must not be treated as an interrupted write");
        } catch (IOException expected) {
            assertArrayEquals(externalZip, readFile(canonical));
        }
        assertArrayEquals(pendingBytes, readFile(pending));
        assertEquals(baselinePending + 1, store.pendingCount());
        assertEquals(externalIndex.toString(), store.readProject(project).toString());
        try {
            store.retryPending();
            fail("Once readable, the external change must still require conflict resolution");
        } catch (IOException expected) {
            assertArrayEquals(externalZip, readFile(canonical));
        }
        assertArrayEquals(pendingBytes, readFile(pending));
        assertArrayEquals(externalPhoto, archiveMembers(readFile(canonical)).get("media/external_photo.jpg"));
        assertSingleExternalZip();
    }

    @Test public void fullyReadTruncatedZipStillRecoversAndRetriesOriginalExactlyOnce() throws Exception {
        Uri project = createProject("Confirmed truncated ZIP");
        byte[] previousZip = bytes(project);
        long at = Instant.parse("2026-11-05T19:10:00Z").toEpochMilli();
        byte[] original = "Original retained while a confirmed incomplete ZIP is repaired".getBytes(StandardCharsets.UTF_8);
        File pending = prepareFailedAudioPublication(project, at, original);
        File canonical = new File(fixtureRoot, "Confirmed truncated ZIP.zip");
        writeFile(canonical, "truncated ZIP bytes".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        assertArrayEquals(previousZip, readFile(canonical));
        assertArrayEquals(original, readFile(pending));
        assertEquals(1, store.retryPending());
        JSONObject index = store.readProject(project);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONArray media = index.getJSONArray("entries").getJSONObject(0).getJSONArray("media");
        assertEquals(1, media.length());
        assertEquals(Instant.ofEpochMilli(at).toString(), media.getJSONObject(0).getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(at + 4_000L).toString(), media.getJSONObject(0).getString("endedAt"));
        assertArrayEquals(original, bytes(store.mediaUri(project, media.getJSONObject(0).getString("path"))));
        assertFalse(pending.exists());
        byte[] committed = bytes(project);
        assertEquals(0, store.retryPending());
        assertArrayEquals(committed, bytes(project));
        assertSingleExternalZip();
    }

    @Test public void finalizedLegacyPendingCaptureRetriesIntoMigratedZipExactlyOnce() throws Exception {
        File legacy = new File(fixtureRoot, "Legacy pending beta1");
        File legacyMedia = new File(legacy, "media");
        assertTrue(legacyMedia.mkdirs());
        byte[] photoBytes = "An original already saved by beta1".getBytes(StandardCharsets.UTF_8);
        JSONObject legacyIndex = indexedFixture("Legacy pending beta1", "photo_fixture.jpg", photoBytes);
        byte[] legacyIndexBytes = legacyIndex.toString(2).getBytes(StandardCharsets.UTF_8);
        writeFile(new File(legacy, "index.json"), legacyIndexBytes);
        writeFile(new File(legacyMedia, "photo_fixture.jpg"), photoBytes);
        Uri legacyTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + "/Legacy pending beta1");
        store.rememberProject(legacyTree);
        store.setCurrentProject(legacyTree);

        int previousPending = store.pendingCount();
        String entryId = legacyIndex.getJSONArray("entries").getJSONObject(0).getString("id");
        long audioStart = Instant.parse("2026-11-05T15:11:00Z").toEpochMilli();
        long audioEnd = audioStart + 7_000L;
        byte[] audioBytes = "Finalized beta1 narration awaiting a successful save".getBytes(StandardCharsets.UTF_8);
        File pending = fixtureFile("audio", audioBytes);
        JSONObject metadata = fixtureMetadata();
        store.beginCapture(legacyTree, entryId, "audio", pending, audioStart, metadata);
        try {
            // Beta2 must preserve a finalized schema-v1 journal while an old
            // folder has not yet been converted; it cannot append loose files.
            store.saveCapture(legacyTree, entryId, "audio", pending, audioStart, audioEnd, metadata, "complete");
            fail("An unmigrated legacy destination must require conversion");
        } catch (IOException expected) {
            assertArrayEquals(audioBytes, readFile(pending));
        }
        JSONObject journal = new JSONObject(new String(readFile(new File(pending.getPath() + ".json")), StandardCharsets.UTF_8));
        assertEquals(1, journal.getInt("schemaVersion"));
        assertTrue(journal.getBoolean("finalized"));
        assertEquals(legacyTree.toString(), journal.getString("projectUri"));
        assertEquals(audioStart, journal.getLong("startedAtMs"));
        assertEquals(audioEnd, journal.getLong("endedAtMs"));
        assertEquals(previousPending + 1, store.pendingCount());
        assertArrayEquals(legacyIndexBytes, readFile(new File(legacy, "index.json")));
        assertEquals(1, legacyMedia.listFiles().length);

        ProjectStore upgraded = new ProjectStore(context);
        Uri archive = upgraded.importLegacyProject(legacyTree, fixtureTree);
        ownedArchives.add(archive);
        assertFalse(upgraded.projects().contains(legacyTree));
        assertEquals(1, java.util.Collections.frequency(upgraded.projects(), archive));
        assertEquals(archive, upgraded.currentProject());
        assertEquals(legacyIndex.getJSONArray("entries").toString(),
                archivedIndex(bytes(archive)).getJSONArray("entries").toString());

        // A separate store instance must resolve the persisted migration route
        // from the old journal's URI, not the currently selected project.
        ProjectStore restarted = new ProjectStore(context);
        restarted.setCurrentProject(null);
        assertEquals(1, restarted.retryPending());
        assertFalse(pending.exists());
        assertFalse(new File(pending.getPath() + ".json").exists());
        assertEquals(previousPending, restarted.pendingCount());
        JSONObject migrated = archivedIndex(bytes(archive));
        assertEquals(1, migrated.getJSONArray("entries").length());
        JSONObject entry = migrated.getJSONArray("entries").getJSONObject(0);
        assertEquals(entryId, entry.getString("id"));
        assertEquals("2026-11-05T15:10:00Z", entry.getString("createdAt"));
        JSONArray media = entry.getJSONArray("media");
        assertEquals(2, media.length());
        JSONObject photo = media.getJSONObject(0);
        JSONObject audio = media.getJSONObject(1);
        assertEquals(legacyIndex.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0).toString(), photo.toString());
        assertEquals("audio", audio.getString("kind"));
        assertEquals(Instant.ofEpochMilli(audioStart).toString(), audio.getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(audioEnd).toString(), audio.getString("endedAt"));
        assertEquals(7_000L, audio.getLong("durationMs"));
        assertArrayEquals(audioBytes, bytes(restarted.mediaUri(archive, audio.getString("path"))));
        assertArrayEquals(photoBytes, bytes(restarted.mediaUri(archive, photo.getString("path"))));
        assertEquals(3, archiveMembers(bytes(archive)).size());

        byte[] committed = bytes(archive);
        assertEquals(0, restarted.retryPending());
        assertArrayEquals("A second retry must not republish or duplicate the capture", committed, bytes(archive));
        assertArrayEquals("Migrating/retrying must not rewrite the legacy index", legacyIndexBytes, readFile(new File(legacy, "index.json")));
        assertArrayEquals(photoBytes, readFile(new File(legacyMedia, "photo_fixture.jpg")));
        assertEquals(2, legacy.listFiles().length);
        assertEquals(1, legacyMedia.listFiles().length);
    }

    @Test public void unsafeOrUnindexedZipPathsAreRejectedWithoutChangingInput() throws Exception {
        String[] unsafeNames = {"../escape.jpg", "/absolute.jpg", "media\\backslash.jpg", "C:/drive.jpg", "notes.txt"};
        for (int i = 0; i < unsafeNames.length; i++) {
            Map<String, byte[]> members = new LinkedHashMap<>();
            members.put("index.json", emptyIndex("Unsafe fixture").toString().getBytes(StandardCharsets.UTF_8));
            members.put(unsafeNames[i], new byte[] {1, 2, 3});
            assertArchiveRejected(writeArchive("unsafe-" + i + ".zip", zip(members)));
        }
    }

    @Test public void pendingMarkersSurviveRepeatedBeginAndFailedCaptureRetry() throws Exception {
        Uri project = createProject("Pending audio markers");
        String entryId = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T16:00:00Z").toEpochMilli();
        byte[] original = "Original audio with markers retained across failed publication".getBytes(StandardCharsets.UTF_8);
        int previousPending = store.pendingCount();
        File pending = fixtureFile("audio", original);
        String captureId = ProjectStore.captureIdFor(pending);
        JSONObject metadata = fixtureMetadata();
        byte[] previousZip = bytes(project);
        store.beginCapture(project, entryId, "audio", pending, at, metadata);
        store.addPendingAudioMarker(pending, "valve-open", 500L, "Valve opened", at + 500L);
        store.addPendingAudioMarker(pending, "pressure-peak", 1_900L, "Pressure peak", at + 1_900L);
        store.addPendingAudioMarker(pending, "valve-open", 500L, "Valve opened", at + 500L);
        JSONArray markers = store.pendingAudioMarkers(pending);
        assertEquals("A retried marker tap with a stable ID must not duplicate it", 2, markers.length());
        assertEquals(captureId, markers.getJSONObject(0).getString("mediaId"));
        assertEquals(500L, markers.getJSONObject(0).getLong("offsetMs"));
        assertEquals("Pressure peak", markers.getJSONObject(1).getString("label"));
        try {
            store.addPendingAudioMarker(pending, "valve-open", 750L, "Conflicting retry", at + 750L);
            fail("A stable marker ID must not silently replace an earlier observation");
        } catch (IOException expected) {
            assertEquals(markers.toString(), store.pendingAudioMarkers(pending).toString());
        }
        assertEquals(0, store.retryPending());
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());

        // The recorder journals once before preparation and again at actual start.
        store.beginCapture(project, entryId, "audio", pending, at, metadata);
        assertEquals(markers.toString(), store.pendingAudioMarkers(pending).toString());
        File journal = new File(pending.getPath() + ".json");
        byte[] beforeWrongIdentity = readFile(journal);
        try {
            store.beginCapture(project, "another-entry", "audio", pending, at, metadata);
            fail("An existing capture journal must not be reassigned to another entry");
        } catch (IOException expected) {
            assertArrayEquals(beforeWrongIdentity, readFile(journal));
        }

        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        try {
            store.saveCapture(project, entryId, "audio", pending, at, at + 4_000L, metadata, "complete");
            fail("Injected capture publication failure must be reported");
        } catch (IOException expected) {
            assertArrayEquals(previousZip, bytes(project));
            assertArrayEquals(original, readFile(pending));
        }
        assertEquals(previousPending + 1, store.pendingCount());
        assertEquals(markers.toString(), store.pendingAudioMarkers(pending).toString());
        byte[] finalizedJournal = readFile(journal);
        assertTrue(new JSONObject(new String(finalizedJournal, StandardCharsets.UTF_8)).getBoolean("finalized"));
        try {
            store.beginCapture(project, entryId, "audio", pending, at, metadata);
            fail("Repeated begin must not downgrade a finalized retryable capture");
        } catch (IOException expected) {
            assertArrayEquals(finalizedJournal, readFile(journal));
        }

        ProjectStore restarted = new ProjectStore(context);
        assertEquals(1, restarted.retryPending());
        JSONObject entry = entryById(restarted.readProject(project), entryId);
        assertEquals(1, entry.getJSONArray("media").length());
        JSONObject audio = entry.getJSONArray("media").getJSONObject(0);
        assertEquals(captureId, audio.getString("id"));
        assertEquals(markers.toString(), audio.getJSONArray("markers").toString());
        assertEquals(Instant.ofEpochMilli(at).toString(), audio.getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(at + 4_000L).toString(), audio.getString("endedAt"));
        assertArrayEquals(original, bytes(restarted.mediaUri(project, audio.getString("path"))));
        assertFalse(pending.exists());
        assertFalse(journal.exists());
        assertEquals(previousPending, restarted.pendingCount());
        byte[] committed = bytes(project);
        assertEquals(0, restarted.retryPending());
        assertArrayEquals(committed, bytes(project));
        assertSingleExternalZip();
    }

    @Test public void markersStayWithTheirExactAudioThroughEditsAndCopiedZip() throws Exception {
        Uri project = createProject("Multiple marked recordings");
        String entryId = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T16:10:00Z").toEpochMilli();
        byte[] firstBytes = "First original audio".getBytes(StandardCharsets.UTF_8);
        byte[] secondBytes = "Second distinct original audio".getBytes(StandardCharsets.UTF_8);
        byte[] photoBytes = "An attached original photo".getBytes(StandardCharsets.UTF_8);
        JSONObject first = saveMarkedAudioFixture(project, entryId, firstBytes, at, "first-marker", 800L, "First valve");
        JSONObject second = saveMarkedAudioFixture(project, entryId, secondBytes, at + 10_000L, "second-marker", 800L, "Second valve");
        JSONObject photo = saveFixture(project, entryId, "photo", photoBytes, at + 15_000L, at + 15_000L);
        store.addAudioMarker(project, entryId, second.getString("id"), "later-marker", 2_500L, "Initial label", at + 12_500L);
        store.updateAudioMarker(project, entryId, second.getString("id"), "later-marker", "Second recording peak");
        assertTrue(store.deleteAudioMarker(project, entryId, second.getString("id"), "second-marker"));
        JSONObject beforeEdit = entryById(store.readProject(project), entryId);
        JSONArray originalMedia = beforeEdit.getJSONArray("media");
        assertEquals(first.getJSONArray("markers").toString(), mediaById(beforeEdit, first.getString("id")).getJSONArray("markers").toString());
        JSONArray secondMarkers = mediaById(beforeEdit, second.getString("id")).getJSONArray("markers");
        assertEquals(1, secondMarkers.length());
        assertEquals(second.getString("id"), secondMarkers.getJSONObject(0).getString("mediaId"));
        assertEquals("later-marker", secondMarkers.getJSONObject(0).getString("id"));
        assertEquals(2_500L, secondMarkers.getJSONObject(0).getLong("offsetMs"));
        assertEquals("Second recording peak", secondMarkers.getJSONObject(0).getString("label"));
        assertEquals(Instant.ofEpochMilli(at + 12_500L).toString(), secondMarkers.getJSONObject(0).getString("createdAt"));
        assertOriginalMediaIdentity(first, mediaById(beforeEdit, first.getString("id")));
        assertOriginalMediaIdentity(second, mediaById(beforeEdit, second.getString("id")));

        JSONArray tags = ProjectStore.normalizeTags(" #Pressure , calibration, PRESSURE,  room   temp, Cafe\u0301 ");
        assertEquals(new JSONArray().put("pressure").put("calibration").put("room temp").put("caf\u00e9").toString(), tags.toString());
        store.updateEntry(project, entryId, "Two valve observations", "Both recordings belong to the same experiment.", fixtureMetadata(), tags);
        JSONObject persisted = store.readProject(project);
        JSONObject edited = entryById(persisted, entryId);
        assertEquals("Two valve observations", edited.getString("title"));
        assertEquals("Both recordings belong to the same experiment.", edited.getString("text"));
        assertEquals(tags.toString(), edited.getJSONArray("tags").toString());
        assertEquals(originalMedia.toString(), edited.getJSONArray("media").toString());
        assertEquals(beforeEdit.getString("createdAt"), edited.getString("createdAt"));
        assertEquals(4, archiveMembers(bytes(project)).size());
        assertEquals(project, store.currentProject());
        assertSingleExternalZip();

        Uri copied = writeArchive("Portable marked project.zip", bytes(project));
        File source = new File(fixtureRoot, "Multiple marked recordings.zip");
        assertTrue(source.delete());
        assertTrue(bookmarks.edit().clear().commit());
        ProjectStore fresh = new ProjectStore(context);
        assertTrue(fresh.projects().isEmpty());
        assertNull(fresh.currentProject());
        JSONObject reopened = fresh.readProject(copied);
        assertEquals(persisted.toString(), reopened.toString());
        assertArrayEquals(firstBytes, bytes(fresh.mediaUri(copied, first.getString("path"))));
        assertArrayEquals(secondBytes, bytes(fresh.mediaUri(copied, second.getString("path"))));
        assertArrayEquals(photoBytes, bytes(fresh.mediaUri(copied, photo.getString("path"))));
        assertSingleExternalZip();
    }

    @Test public void atomicTitleTextTagsRetryPreservesAudioMarkersAndOriginals() throws Exception {
        Uri project = createProject("Atomic tagged edits");
        String entryId = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T16:20:00Z").toEpochMilli();
        byte[] original = "Audio original independent of title text and tags".getBytes(StandardCharsets.UTF_8);
        JSONObject audio = saveMarkedAudioFixture(project, entryId, original, at, "critical-point", 1_100L, "Valve transition");
        store.updateEntry(project, entryId, "Before", "Initial text", fixtureMetadata(), ProjectStore.normalizeTags("baseline"));
        JSONObject before = entryById(store.readProject(project), entryId);
        byte[] previousZip = bytes(project);
        int previousPending = store.pendingCount();
        JSONArray afterTags = ProjectStore.normalizeTags("analysis, reviewed");
        TestDocumentsProvider.failNextZipWriteAfterTruncate();
        try {
            store.updateEntry(project, entryId, "After", "Revised text", fixtureMetadata(), afterTags);
            fail("An interrupted combined edit must not report success");
        } catch (IOException expected) {
            assertArrayEquals("No subset of the combined edit may be published", previousZip, bytes(project));
        }
        assertEquals(before.toString(), entryById(archivedIndex(bytes(project)), entryId).toString());
        assertEquals(previousPending + 1, store.pendingCount());
        ProjectStore restarted = new ProjectStore(context);
        assertEquals(1, restarted.retryPending());
        JSONObject after = entryById(restarted.readProject(project), entryId);
        assertEquals("After", after.getString("title"));
        assertEquals("Revised text", after.getString("text"));
        assertEquals(afterTags.toString(), after.getJSONArray("tags").toString());
        assertEquals(before.getString("createdAt"), after.getString("createdAt"));
        assertEquals(before.getString("textCreatedAt"), after.getString("textCreatedAt"));
        assertEquals(before.getJSONObject("textMetadata").toString(), after.getJSONObject("textMetadata").toString());
        assertEquals(before.getJSONArray("media").toString(), after.getJSONArray("media").toString());
        assertArrayEquals(original, bytes(restarted.mediaUri(project, audio.getString("path"))));
        assertEquals(previousPending, restarted.pendingCount());
        byte[] committed = bytes(project);
        assertEquals(0, restarted.retryPending());
        assertArrayEquals(committed, bytes(project));
        assertSingleExternalZip();
    }

    @Test public void invalidImportedAudioMarkersAreRejectedWithoutChangingArchive() throws Exception {
        byte[] original = "Audio fixture for imported marker validation".getBytes(StandardCharsets.UTF_8);
        JSONObject validIndex = indexedFixture("Imported markers", "audio_fixture.m4a", original);
        JSONObject validAudio = validIndex.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
        validAudio.put("kind", "audio");
        validAudio.put("endedAt", "2026-11-05T15:10:05Z");
        validAudio.put("durationMs", 5_000L);
        JSONObject validMarker = new JSONObject().put("id", "fixture-marker")
                .put("mediaId", validAudio.getString("id")).put("offsetMs", 1_250L)
                .put("label", "Valve opened").put("createdAt", "2026-11-05T15:10:01.250Z");
        validAudio.put("markers", new JSONArray().put(validMarker));
        Uri validArchive = writeIndexArchive("valid-markers.zip", validIndex, original);
        assertEquals(validIndex.getJSONArray("entries").toString(), store.readProject(validArchive).getJSONArray("entries").toString());

        // Encoded AAC duration may include padding beyond the wall-clock interval.
        JSONObject paddedIndex = new JSONObject(validIndex.toString());
        JSONObject paddedAudio = paddedIndex.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
        paddedAudio.getJSONObject("metadata").put("encodedDurationMs", 6_000L);
        paddedAudio.getJSONArray("markers").getJSONObject(0).put("offsetMs", 5_500L);
        Uri paddedArchive = writeIndexArchive("valid-padded-markers.zip", paddedIndex, original);
        assertEquals(paddedIndex.getJSONArray("entries").toString(), store.readProject(paddedArchive).getJSONArray("entries").toString());

        String[] invalidCases = {"negative", "fractional", "string", "past-end", "wrong-media", "missing-id", "bad-time", "duplicate", "non-audio"};
        for (String invalidCase : invalidCases) {
            JSONObject invalidIndex = new JSONObject(validIndex.toString());
            JSONObject audio = invalidIndex.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
            JSONObject marker = audio.getJSONArray("markers").getJSONObject(0);
            switch (invalidCase) {
                case "negative": marker.put("offsetMs", -1); break;
                case "fractional": marker.put("offsetMs", 1.5); break;
                case "string": marker.put("offsetMs", "1250"); break;
                case "past-end": marker.put("offsetMs", 5_001L); break;
                case "wrong-media": marker.put("mediaId", "another-audio-id"); break;
                case "missing-id": marker.remove("id"); break;
                case "bad-time": marker.put("createdAt", "not-a-timestamp"); break;
                case "duplicate": audio.getJSONArray("markers").put(new JSONObject(marker.toString())); break;
                case "non-audio": audio.put("kind", "video"); break;
                default: throw new AssertionError("Missing invalid marker fixture");
            }
            assertArchiveRejected(writeIndexArchive("invalid-marker-" + invalidCase + ".zip", invalidIndex, original));
        }
    }

    @Test public void invalidTagsLeaveZipUntouchedAndEmptyTagsClearOnlyTags() throws Exception {
        Uri project = createProject("Validated tags");
        JSONArray tags = ProjectStore.normalizeTags(" #Baseline, baseline,  room   temp ");
        JSONObject text = store.saveText(project, null, "Standalone note with tags", fixtureMetadata(), tags);
        String entryId = text.getString("id");
        assertEquals(new JSONArray().put("baseline").put("room temp").toString(), text.getJSONArray("tags").toString());
        store.updateEntry(project, entryId, "Preserve tags on title change", null);
        JSONObject before = entryById(store.readProject(project), entryId);
        assertEquals(tags.toString(), before.getJSONArray("tags").toString());
        byte[] previousZip = bytes(project);
        int previousPending = store.pendingCount();
        JSONArray tooMany = new JSONArray();
        for (int i = 0; i < 25; i++) tooMany.put("tag-" + i);
        JSONArray[] invalidTags = {
                new JSONArray().put(true),
                new JSONArray().put(new JSONObject().put("name", "not-a-string")),
                new JSONArray().put(new String(new char[41]).replace('\0', 'x')),
                tooMany
        };
        for (JSONArray invalid : invalidTags) {
            try {
                store.updateEntry(project, entryId, "Must not commit", "Must not replace text", fixtureMetadata(), invalid);
                fail("Invalid tags must reject the entire edit");
            } catch (IOException expected) {
                assertArrayEquals(previousZip, bytes(project));
                assertEquals(previousPending, store.pendingCount());
            }
        }
        store.setEntryTags(project, entryId, new JSONArray());
        JSONObject cleared = entryById(store.readProject(project), entryId);
        assertFalse(cleared.has("tags"));
        assertEquals(before.getString("title"), cleared.getString("title"));
        assertEquals(before.getString("text"), cleared.getString("text"));
        assertEquals(before.getString("createdAt"), cleared.getString("createdAt"));
        assertEquals(before.getString("textCreatedAt"), cleared.getString("textCreatedAt"));
        assertEquals(before.getString("textUpdatedAt"), cleared.getString("textUpdatedAt"));
        assertEquals(before.getJSONObject("textMetadata").toString(), cleared.getJSONObject("textMetadata").toString());
        assertEquals(before.getJSONArray("media").toString(), cleared.getJSONArray("media").toString());
        assertSingleExternalZip();
    }

    @Test public void duplicateZipMembersAreRejected() throws Exception {
        byte[] original = new byte[] {1, 2, 3};
        Map<String, byte[]> members = new LinkedHashMap<>();
        members.put("index.json", indexedFixture("Duplicate fixture", "one.jpg", original).toString().getBytes(StandardCharsets.UTF_8));
        members.put("media/one.jpg", original);
        members.put("media/two.jpg", original);
        byte[] duplicated = replaceAscii(zip(members), "media/two.jpg", "media/one.jpg");
        assertArchiveRejected(writeArchive("duplicates.zip", duplicated));
    }

    @Test public void missingOrCorruptReferencedOriginalIsRejected() throws Exception {
        byte[] original = "Expected original bytes".getBytes(StandardCharsets.UTF_8);
        JSONObject index = indexedFixture("Integrity fixture", "photo_fixture.jpg", original);
        Map<String, byte[]> missing = new LinkedHashMap<>();
        missing.put("index.json", index.toString().getBytes(StandardCharsets.UTF_8));
        assertArchiveRejected(writeArchive("missing.zip", zip(missing)));

        Map<String, byte[]> corrupt = new LinkedHashMap<>(missing);
        byte[] changed = original.clone();
        changed[0] ^= 1;
        corrupt.put("media/photo_fixture.jpg", changed);
        assertArchiveRejected(writeArchive("checksum-mismatch.zip", zip(corrupt)));
    }

    @Test public void unfinishedCaptureDoesNotHideAnAttachedLegacyPublication() throws Exception {
        ProjectStore queue = isolatedQueue();
        File audio = queue.newPendingFile("audio");
        String id = ProjectStore.captureIdFor(audio);
        JSONObject journal = new JSONObject().put("captureId", id).put("file", audio.getName())
                .put("kind", "audio").put("finalized", false);
        writeFile(new File(audio.getPath() + ".json"), journal.toString().getBytes(StandardCharsets.UTF_8));
        assertFalse(queue.pendingCounts().needsPublication);
        File archive = new File(fixtureRoot, "archive-publications/legacy");
        assertTrue(archive.mkdirs());
        writeFile(new File(archive, "publication.json"), new JSONObject().put("captureId", id)
                .toString().getBytes(StandardCharsets.UTF_8));
        ProjectStore.PendingCounts counts = queue.pendingCounts();
        assertEquals(1, counts.pendingCount);
        assertEquals(0, counts.finalizedCount);
        assertTrue("A ZIP publication still needs a retry", counts.needsPublication);
    }

    private ProjectStore isolatedQueue() {
        return new ProjectStore(new ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return fixtureRoot; }
            @Override public File getCacheDir() { return fixtureRoot; }
        });
    }

    private void beforeAutomaticSave(java.util.concurrent.Callable<Void> operation) throws Exception {
        var field = ProjectPublisher.class.getDeclaredField("WORKER");
        field.setAccessible(true);
        var worker = (java.util.concurrent.ExecutorService) field.get(null);
        worker.submit(operation).get(10, TimeUnit.SECONDS);
    }

    @Test public void aConfirmedOlderCaptureCanPublishBeforeManualRetryWithoutDuplication() throws Exception {
        ProjectStore queue = isolatedQueue();
        Uri project = queue.createWorkingProject(fixtureTree, "Automatic save");
        long at = System.currentTimeMillis();
        byte[] photo = encodedPhoto(0xff216485);
        File original = queue.newPendingFile("photo");
        queue.beginCapture(project, "old-photo", "photo", original, at, fixtureMetadata());
        writeFile(original, photo);
        File journal = new File(original.getPath() + ".json");
        JSONObject older = new JSONObject(new String(readFile(journal), StandardCharsets.UTF_8));
        queue.abandonCapture(original, "End simulated recording");
        older.remove("projectId");
        writeFile(journal, older.put("finalized", true).put("endedAtMs", at).put("status", "complete")
                .toString().getBytes(StandardCharsets.UTF_8));
        var choice = queue.reviewUnsavedCaptures(project, queue.knownProjectId(project)).older().get(0);
        try (var saving = TestDocumentsProvider.blockNextWorkingIndexWrite(project)) {
            queue.confirmOlderCapture(choice);
            assertTrue("Confirmation starts a background save", saving.awaitBlocked(10, TimeUnit.SECONDS));
            assertArrayEquals(photo, readFile(original));
            assertTrue(journal.exists());
        }
        assertEquals("The background worker already saved the only item", 0, queue.retryPending());
        assertEquals(0, queue.pendingCount());
        assertFalse(original.exists());
        assertFalse(journal.exists());
        JSONObject saved = queue.readProject(project);
        assertEquals(1, saved.getJSONArray("entries").length());
        JSONArray media = entryById(saved, "old-photo").getJSONArray("media");
        assertEquals(1, media.length());
        assertArrayEquals(photo, bytes(queue.mediaUri(project, media.getJSONObject(0).getString("path"))));
        assertEquals(1, new File(fixtureRoot, "Automatic save/media").list().length);
    }

    @Test public void upgradedCaptureWaitsForConfirmationBeforeSavingIntoTheSameFolder() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Old phone");
        ProjectStore queue = isolatedQueue();
        File folder = new File(fixtureRoot, "Old phone");
        File index = new File(folder, "index.json");
        File mirror = new File(folder, "index.pending.json");
        byte[] initial = readFile(index);
        JSONObject second = store.readProject(project).put("id", UUID.randomUUID().toString()).put("name", "New owner");
        byte[] replacement = second.toString().getBytes(StandardCharsets.UTF_8);
        long at = System.currentTimeMillis();
        byte[] photo = encodedPhoto(0xff216485);
        File original = queue.newPendingFile("photo");
        JSONObject metadata = fixtureMetadata();
        queue.beginCapture(project, "old-photo", "photo", original, at, metadata);
        writeFile(original, photo);
        File journal = new File(original.getPath() + ".json");
        JSONObject older = new JSONObject(new String(readFile(journal), StandardCharsets.UTF_8));
        queue.abandonCapture(original, "End simulated recording");
        older.remove("projectId");
        byte[] saved = older.put("finalized", true).put("endedAtMs", at).put("status", "complete")
                .toString().getBytes(StandardCharsets.UTF_8);
        writeFile(journal, saved);
        writeFile(index, replacement);
        writeFile(mirror, replacement);
        assertEquals("New owner", store.readProject(project).getString("name"));
        assertEquals(0, queue.retryPending());
        assertEquals(0, queue.pendingEntries(project).length());
        assertEquals(1, queue.pendingCount());
        assertFalse(queue.pendingCounts().needsPublication);
        assertThrows(IOException.class, () -> queue.saveCapture(project, "old-photo", "photo", original,
                at, at, metadata, "complete"));
        assertArrayEquals(saved, readFile(journal));
        assertArrayEquals(photo, readFile(original));
        assertArrayEquals(replacement, readFile(index));
        assertArrayEquals(replacement, readFile(mirror));
        assertEquals(0, new File(folder, "media").list().length);
        assertTrue(queue.pendingSnapshot(project).needsConfirmation());
        ProjectStore.OlderCapture stale = queue.reviewUnsavedCaptures(project, second.getString("id")).older().get(0);
        writeFile(index, initial);
        writeFile(mirror, initial);
        assertThrows(IOException.class, () -> queue.confirmOlderCapture(stale));
        assertEquals("Old phone", store.readProject(project).getString("name"));
        assertEquals(0, queue.retryPending());
        assertArrayEquals(saved, readFile(journal));
        ProjectStore.OlderCapture choice = queue.reviewUnsavedCaptures(project, store.knownProjectId(project)).older().get(0);
        writeFile(journal, older.put("entryId", "changed").toString().getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> queue.confirmOlderCapture(choice));
        writeFile(journal, saved);
        byte[] changed = photo.clone();
        changed[changed.length / 2] ^= 1;
        writeFile(original, changed);
        assertThrows(IOException.class, () -> queue.confirmOlderCapture(choice));
        assertArrayEquals(saved, readFile(journal));
        writeFile(original, photo);
        beforeAutomaticSave(() -> {
            queue.confirmOlderCapture(choice);
            assertThrows(IOException.class, () -> queue.confirmOlderCapture(choice));
            assertFalse(queue.pendingSnapshot(project).needsConfirmation());
            assertEquals(1, queue.pendingEntries(project).length());
            assertEquals(1, queue.retryPending());
            return null;
        });
        assertEquals(0, queue.pendingCount());
        assertArrayEquals(photo, readFile(new File(folder, "media").listFiles()[0]));
        assertEquals("old-photo", store.readProject(project).getJSONArray("entries").getJSONObject(0).getString("id"));
    }

    @Test public void confirmingAnOlderDuplicateCannotDiscardDifferentAnnotations() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Older duplicate");
        ProjectStore queue = isolatedQueue();
        String id = store.knownProjectId(project);
        File original = queue.newPendingFile("photo");
        File journal = new File(original.getPath() + ".json");
        byte[] photo = encodedPhoto(0xff883414);
        long at = System.currentTimeMillis();
        JSONObject metadata = fixtureMetadata();
        queue.beginCapture(project, "published", "photo", original, at, metadata);
        writeFile(original, photo);
        JSONObject record = new JSONObject(new String(readFile(journal), StandardCharsets.UTF_8));
        record.remove("projectId");
        record.put("finalized", true).put("endedAtMs", at).put("status", "complete");
        queue.saveCapture(project, "published", "photo", original, at, at, metadata, "complete");
        writeFile(original, photo);
        String matched = record.toString();
        record.getJSONObject("metadata").put("observation", "Only in the journal");
        byte[] different = record.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(journal, different);
        assertTrue(queue.reviewUnsavedCaptures(project, id).older().isEmpty());
        assertArrayEquals(different, readFile(journal));
        writeFile(journal, matched.getBytes(StandardCharsets.UTF_8));
        var choice = queue.reviewUnsavedCaptures(project, id).older().get(0);
        beforeAutomaticSave(() -> {
            queue.confirmOlderCapture(choice);
            File folder = new File(fixtureRoot, "Older duplicate");
            JSONObject edited = store.readProject(project);
            edited.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0)
                    .getJSONObject("metadata").put("observation", "Edited after confirmation");
            byte[] external = edited.toString().getBytes(StandardCharsets.UTF_8);
            writeFile(new File(folder, "index.json"), external);
            writeFile(new File(folder, "index.pending.json"), external);
            assertThrows(IOException.class, queue::retryPending);
            assertArrayEquals(photo, readFile(original));
            assertTrue(journal.exists());
            assertArrayEquals(external, readFile(new File(folder, "index.json")));
            return null;
        });
    }

    @Test public void olderJournalWithoutPrivateMediaNeedsAnExactPublishedCopy() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Completed photo");
        String id = store.knownProjectId(project);
        ProjectStore queue = isolatedQueue();
        File original = queue.newPendingFile("photo");
        File journal = new File(original.getPath() + ".json");
        byte[] photo = encodedPhoto(0xff008855);
        long at = System.currentTimeMillis();
        JSONObject metadata = fixtureMetadata();
        queue.beginCapture(project, "published", "photo", original, at, metadata);
        writeFile(original, photo);
        JSONObject record = new JSONObject(new String(readFile(journal), StandardCharsets.UTF_8));
        record.remove("projectId");
        record.put("finalized", true).put("endedAtMs", at).put("status", "complete");
        JSONObject media = queue.saveCapture(project, "published", "photo", original, at, at, metadata, "complete");
        assertFalse(original.exists());
        byte[] remnant = record.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(journal, remnant);
        File folder = new File(fixtureRoot, "Completed photo");
        File published = new File(folder, media.getString("path"));
        File index = new File(folder, "index.json");
        byte[] before = readFile(index);
        byte[] changed = photo.clone();
        changed[0] ^= 1;
        writeFile(published, changed);
        assertTrue(queue.reviewUnsavedCaptures(project, id).older().isEmpty());
        assertThrows(IOException.class, () -> queue.finishWorkingProject(project));
        assertArrayEquals(remnant, readFile(journal));
        writeFile(published, photo);
        var available = queue.reviewUnsavedCaptures(project, id);
        assertEquals(1, available.older().size());
        writeFile(published, changed);
        assertThrows(IOException.class, () -> queue.confirmOlderCapture(available.older().get(0)));
        assertArrayEquals(remnant, readFile(journal));
        writeFile(published, photo);
        queue.confirmOlderCapture(available.older().get(0));
        assertFalse(journal.exists());
        assertArrayEquals(before, readFile(index));
        assertArrayEquals(photo, readFile(published));
        assertEquals(project, queue.finishWorkingProject(project));
    }

    @Test public void replacementFolderCannotReceiveAnEarlierProjectsPendingCapture() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Replaced");
        ProjectStore queue = isolatedQueue();
        JSONObject first = store.readProject(project);
        byte[] firstIndex = first.toString().getBytes(StandardCharsets.UTF_8);
        byte[] replacement = first.put("id", UUID.randomUUID().toString()).put("name", "Replacement")
                .toString().getBytes(StandardCharsets.UTF_8);
        File index = new File(fixtureRoot, "Replaced/index.json");
        File original = queue.newPendingFile("photo");
        long at = System.currentTimeMillis();
        byte[] photo = encodedPhoto(0xff648521);
        JSONObject metadata = fixtureMetadata();
        queue.beginCapture(project, "same-entry", "photo", original, at, metadata);
        writeFile(original, photo);
        writeFile(index, replacement);
        assertEquals("Replacement", store.readProject(project).getString("name"));
        assertThrows(IOException.class, () -> queue.saveCapture(project, "same-entry", "photo", original,
                at, at, metadata, "complete"));
        assertThrows(IOException.class, queue::retryPending);
        assertArrayEquals(photo, readFile(original));
        assertArrayEquals(replacement, readFile(index));
        assertEquals(0, new File(fixtureRoot, "Replaced/media").list().length);
        assertEquals(1, queue.pendingCount());
        assertEquals(0, queue.pendingEntries(project).length());
        writeFile(index, firstIndex);
        assertEquals(1, queue.retryPending());
        assertEquals(0, queue.pendingCount());
        assertFalse(original.exists());
        assertArrayEquals(photo, readFile(new File(fixtureRoot, "Replaced/media").listFiles()[0]));
    }

    @Test public void inaccessibleQueuesDoNotReportSuccessfulRecoveryOrZeroPendingItems() throws Exception {
        ProjectStore queue = isolatedQueue();
        assertEquals(0, queue.retryPending());
        assertEquals(0, queue.pendingCount());
        for (String name : new String[]{"pending-captures", "working-project-edits", "archive-publications"}) {
            File blocked = new File(fixtureRoot, name);
            assertTrue(blocked.createNewFile());
            assertThrows(IOException.class, queue::retryPending);
            assertThrows(UncheckedIOException.class, queue::pendingCounts);
            assertThrows(UncheckedIOException.class, queue::pendingCount);
            assertTrue(blocked.delete());
        }
        assertEquals(0, queue.retryPending());
        assertEquals(0, queue.pendingCount());
    }

    @Test public void inaccessibleCaptureQueueBlocksClosingUntilItCanBeChecked() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Verify captures");
        ProjectStore queue = isolatedQueue();
        File blocked = new File(fixtureRoot, "pending-captures");
        assertTrue(blocked.createNewFile());
        assertThrows(IOException.class, () -> queue.finishWorkingProject(project));
        assertThrows(IOException.class, () -> queue.pendingEntries(project));
        assertTrue(blocked.delete());
        File edits = new File(fixtureRoot, "working-project-edits");
        assertTrue(edits.createNewFile());
        assertThrows(IOException.class, () -> queue.finishWorkingProject(project));
        assertTrue(edits.delete());
        assertEquals(project, queue.finishWorkingProject(project));
    }

    @Test public void invalidEditMarkerBlocksOnlyItsOwnProject() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Invalid edit");
        Uri other = store.createWorkingProject(fixtureTree, "Independent notebook");
        ProjectStore queue = isolatedQueue();
        String key = sha256(project.toString().getBytes(StandardCharsets.UTF_8));
        File marker = new File(fixtureRoot, "working-project-edits/" + key + "/edit.json");
        assertTrue(marker.mkdirs());
        assertEquals(1, queue.pendingCount());
        assertThrows(IOException.class, queue::retryPending);
        assertThrows(IOException.class, () -> queue.finishWorkingProject(project));
        assertTrue(marker.isDirectory());
        assertEquals(other, queue.finishWorkingProject(other));
        assertTrue(marker.delete());
        assertEquals(project, queue.finishWorkingProject(project));
    }

    @Test public void anUnavailablePublicationQueueDoesNotStrandAnIndependentCapture() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Independent capture");
        ProjectStore queue = isolatedQueue();
        File original = queue.newPendingFile("photo");
        byte[] photo = encodedPhoto(0xff175842);
        writeFile(original, photo);
        long at = System.currentTimeMillis();
        TestDocumentsProvider.monitorReads(store.children(project).get("index.json").uri, 1);
        assertThrows(IOException.class, () -> queue.saveCapture(project, "independent", "photo", original,
                at, at, fixtureMetadata(), "complete"));
        File blocked = new File(fixtureRoot, "archive-publications");
        assertTrue(blocked.createNewFile());
        assertThrows(IOException.class, queue::retryPending);
        assertFalse(original.exists());
        assertArrayEquals(photo, readFile(new File(fixtureRoot, "Independent capture/media").listFiles()[0]));
        assertEquals(1, store.readProject(project).getJSONArray("entries").length());
        assertTrue(blocked.delete());
        assertEquals(0, queue.retryPending());
    }

    @Test public void pendingCountsIncludeOrphansAndDoNotDoubleCountRecoveryFiles() throws Exception {
        ProjectStore queue = isolatedQueue();
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        int size = benchmark ? 128 : 4;
        File pending = new File(fixtureRoot, "pending-captures");
        assertTrue(pending.mkdir());
        for (int i = 0; i < size; i++) {
            String id = "capture-" + i;
            File audio = new File(pending, id + ".m4a");
            assertTrue(audio.createNewFile());
            JSONObject journal = new JSONObject().put("captureId", id).put("file", audio.getName())
                    .put("kind", "audio").put("finalized", i % 2 == 0);
            writeFile(new File(pending, audio.getName() + (i == 0 ? ".json.bak" : ".json")),
                    journal.toString().getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(new File(pending, "capture-orphan.mp4").createNewFile());
        checkCounts(queue, size + 1, size / 2, benchmark, "pendingCountsNs");
        for (int i = 0; i < size / 4; i++) {
            File archive = new File(fixtureRoot, "archive-publications/linked-" + i);
            assertTrue(archive.mkdirs());
            writeFile(new File(archive, "publication.json"), new JSONObject().put("captureId", "capture-" + 2 * i)
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        File standalone = new File(fixtureRoot, "archive-publications/standalone");
        File damaged = new File(fixtureRoot, "archive-publications/damaged");
        File edit = new File(fixtureRoot, "working-project-edits/pending");
        assertTrue(standalone.mkdirs());
        assertTrue(damaged.mkdirs());
        assertTrue(edit.mkdirs());
        writeFile(new File(standalone, "publication.json"), "{}".getBytes(StandardCharsets.UTF_8));
        writeFile(new File(damaged, "publication.json"), new byte[]{'{'});
        assertTrue(new File(edit, "edit.json.bak").createNewFile());
        checkCounts(queue, size + 4, size / 2 + 2, benchmark, "mixedRecoveryCountsNs");
    }

    private void checkCounts(ProjectStore queue, int total, int ready, boolean benchmark, String label) {
        JSONArray samples = new JSONArray();
        for (int i = benchmark ? -2 : 0; i < (benchmark ? 7 : 1); i++) {
            long start = System.nanoTime();
            ProjectStore.PendingCounts counts = queue.pendingCounts();
            long elapsed = System.nanoTime() - start;
            assertEquals(total, counts.pendingCount);
            assertEquals(ready, counts.finalizedCount);
            if (i >= 0) samples.put(elapsed);
        }
        assertEquals(total, queue.pendingCount());
        assertEquals(ready, queue.retryablePendingCount());
        assertEquals(total - ready, queue.unfinishedPendingCount());
        if (benchmark) {
            Bundle result = new Bundle();
            result.putString(label, samples.toString());
            InstrumentationRegistry.getInstrumentation().sendStatus(0, result);
        }
    }

    @Test public void aMisplacedJournalCannotPublishOrRemoveAnotherOriginal() throws Exception {
        Uri project = store.createWorkingProject(fixtureTree, "Journal identity");
        ProjectStore isolated = isolatedQueue();
        File original = isolated.newPendingFile("photo");
        byte[] photo = encodedPhoto(0xff175842);
        writeFile(original, photo);
        long start = System.currentTimeMillis();
        TestDocumentsProvider.monitorReads(store.children(project).get("index.json").uri, 1);
        assertThrows(IOException.class, () -> isolated.saveCapture(project, "linked", "photo", original,
                start, start, fixtureMetadata(), "complete"));
        File journal = new File(original.getPath() + ".json");
        File misplaced = new File(original.getParentFile(), "capture-unrelated.jpg.json");
        Files.move(journal.toPath(), misplaced.toPath());
        byte[] record = readFile(misplaced);
        assertThrows(IOException.class, isolated::retryPending);
        assertEquals(0, isolated.retryablePendingCount());
        assertEquals(0, isolated.pendingEntries(project).length());
        assertArrayEquals(photo, readFile(original));
        assertArrayEquals(record, readFile(misplaced));
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        Uri other = store.createWorkingProject(fixtureTree, "Unrelated folder");
        assertThrows(IOException.class, () -> isolated.finishWorkingProject(project));
        assertEquals(other, isolated.finishWorkingProject(other));
        Files.move(misplaced.toPath(), journal.toPath());
        assertEquals(1, isolated.retryPending());
        assertEquals(1, store.readProject(project).getJSONArray("entries").length());
    }

    @Test public void unfinalizedCaptureIsRetainedButNeverAdvertisedAsSaved() throws Exception {
        Uri project = createProject("Interrupted project");
        int previousPending = store.pendingCount();
        File pending = fixtureFile("audio", "unfinished recorder bytes".getBytes(StandardCharsets.UTF_8));
        store.beginCapture(project, UUID.randomUUID().toString(), "audio", pending,
                Instant.parse("2026-11-05T15:30:00Z").toEpochMilli(), fixtureMetadata());
        assertEquals(0, store.retryPending());
        assertEquals(previousPending + 1, store.pendingCount());
        assertTrue(pending.exists());
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
    }

    @Test public void disabledMetadataDoesNotInventCoordinatesOrSensorReadings() throws Exception {
        SharedPreferences preferences = context.getSharedPreferences("fieldnote", Context.MODE_PRIVATE);
        boolean hadPreference = preferences.contains("metadata_enabled");
        boolean previous = preferences.getBoolean("metadata_enabled", true);
        try {
            assertTrue(preferences.edit().putBoolean("metadata_enabled", false).commit());
            JSONObject snapshot = MetadataCollector.snapshot(context);
            assertNotNull(Instant.parse(snapshot.getString("observedAt")));
            assertTrue(snapshot.getJSONObject("timezone").has("name"));
            JSONObject location = snapshot.getJSONObject("location");
            assertEquals("disabled", location.getString("status"));
            assertFalse(location.has("latitudeDegrees"));
            assertFalse(location.has("longitudeDegrees"));
            assertEquals("disabled", snapshot.getJSONObject("sensors").getString("status"));
            assertFalse(snapshot.getJSONObject("sensors").has("observations"));
            assertTrue(preferences.edit().putBoolean("metadata_enabled", true).commit());
            JSONObject queued = MetadataCollector.snapshot(context, false);
            assertEquals("A request made while disabled stays private if the setting changes before collection",
                    "disabled", queued.getJSONObject("optionalMetadata").getString("status"));
            assertFalse(queued.has("battery"));
            assertFalse(queued.getJSONObject("sensors").has("observations"));
        } finally {
            SharedPreferences.Editor editor = preferences.edit();
            if (hadPreference) editor.putBoolean("metadata_enabled", previous);
            else editor.remove("metadata_enabled");
            assertTrue(editor.commit());
        }
    }

    @Test public void availableMetadataIsEnabledByDefaultAndAlwaysTimestamped() throws Exception {
        long before = System.currentTimeMillis();
        JSONObject snapshot = defaultMetadataSnapshot();
        long after = System.currentTimeMillis();
        long observed = Instant.parse(snapshot.getString("observedAt")).toEpochMilli();
        assertTrue(observed >= before && observed <= after);
        assertFalse(snapshot.getJSONObject("timezone").getString("name").isEmpty());
        assertTrue(snapshot.getJSONObject("timezone").has("utcOffsetMinutes"));
        assertEquals("available", snapshot.getJSONObject("device").getString("status"));
        assertTrue(snapshot.getJSONObject("location").has("status"));
        assertTrue(snapshot.getJSONObject("sensors").has("status"));
    }

    @Test public void publicationScheduleIdentitySurvivesParcelCopyAndSeparatesReplacementJobs() {
        PersistableBundle startedExtras = new PersistableBundle();
        startedExtras.putString(ProjectPublisher.EXTRA_SCHEDULE_ID, UUID.randomUUID().toString());
        PersistableBundle stoppedExtras;
        Parcel parcel = Parcel.obtain();
        try {
            startedExtras.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            stoppedExtras = PersistableBundle.CREATOR.createFromParcel(parcel);
        } finally { parcel.recycle(); }
        assertNotSame("Binder callbacks reconstruct extras instead of preserving object identity", startedExtras, stoppedExtras);
        String startedIdentity = ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID, startedExtras);
        String stoppedIdentity = ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID, stoppedExtras);
        assertEquals(startedIdentity, stoppedIdentity);

        PersistableBundle replacementExtras = new PersistableBundle();
        replacementExtras.putString(ProjectPublisher.EXTRA_SCHEDULE_ID, UUID.randomUUID().toString());
        String replacementIdentity = ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID, replacementExtras);
        assertNotEquals("Reusing Android's job ID must not reuse the replaced schedule's identity", startedIdentity, replacementIdentity);
        assertNotEquals(startedIdentity, ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID + 1, stoppedExtras));

        Object startedOwner = new Object();
        Object replacementOwner = new Object();
        Map<String, Object> owners = new LinkedHashMap<>();
        owners.put(startedIdentity, startedOwner);
        owners.put(replacementIdentity, replacementOwner);
        assertSame(startedOwner, owners.get(stoppedIdentity));
        assertSame("A reconstructed stop callback must remove its original owner", startedOwner, owners.remove(stoppedIdentity));
        assertSame("A late old stop must leave the replacement owner intact", replacementOwner, owners.get(replacementIdentity));
        assertEquals(1, owners.size());

        String legacyIdentity = ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID, null);
        assertEquals(legacyIdentity, ProjectPublisher.scheduleIdentity(ProjectPublisher.JOB_ID, new PersistableBundle()));
        assertNotEquals(legacyIdentity, startedIdentity);
        assertNotEquals(legacyIdentity, replacementIdentity);
    }

    private JSONObject defaultMetadataSnapshot() throws Exception {
        SharedPreferences preferences = context.getSharedPreferences("fieldnote", Context.MODE_PRIVATE);
        boolean hadPreference = preferences.contains("metadata_enabled");
        boolean previous = preferences.getBoolean("metadata_enabled", true);
        try {
            assertTrue(preferences.edit().remove("metadata_enabled").commit());
            JSONObject snapshot = MetadataCollector.snapshot(context);
            assertEquals("enabled", snapshot.getJSONObject("optionalMetadata").getString("status"));
            return snapshot;
        } finally {
            SharedPreferences.Editor editor = preferences.edit();
            if (hadPreference) editor.putBoolean("metadata_enabled", previous);
            else editor.remove("metadata_enabled");
            assertTrue(editor.commit());
        }
    }

    private JSONObject entryById(JSONObject index, String entryId) throws Exception {
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            if (entryId.equals(entry.getString("id"))) return entry;
        }
        throw new AssertionError("Missing entry " + entryId);
    }

    private JSONObject mediaById(JSONObject entry, String mediaId) throws Exception {
        JSONArray media = entry.getJSONArray("media");
        for (int i = 0; i < media.length(); i++) {
            JSONObject item = media.getJSONObject(i);
            if (mediaId.equals(item.getString("id"))) return item;
        }
        throw new AssertionError("Missing media " + mediaId);
    }

    private void assertOriginalMediaIdentity(JSONObject original, JSONObject current) throws Exception {
        for (String key : new String[] {"id", "kind", "filename", "path", "startedAt", "endedAt", "attachedAt", "sha256", "status"})
            assertEquals("Original media field changed: " + key, original.getString(key), current.getString(key));
        for (String key : new String[] {"durationMs", "bytes"})
            assertEquals("Original media field changed: " + key, original.getLong(key), current.getLong(key));
        assertEquals(original.getJSONObject("metadata").toString(), current.getJSONObject("metadata").toString());
    }

    private JSONObject saveMarkedAudioFixture(Uri project, String entryId, byte[] original,
                                             long at, String markerId, long offset, String label) throws Exception {
        File file = fixtureFile("audio", original);
        JSONObject metadata = fixtureMetadata();
        store.beginCapture(project, entryId, "audio", file, at, metadata);
        store.addPendingAudioMarker(file, markerId, offset, label, at + offset);
        return store.saveCapture(project, entryId, "audio", file, at, at + 5_000L, metadata, "complete");
    }

    private JSONObject saveFixture(Uri project, String entryId, String kind, byte[] value,
                                   long start, long end) throws Exception {
        File file = fixtureFile(kind, value);
        JSONObject metadata = fixtureMetadata();
        store.beginCapture(project, entryId, kind, file, start, metadata);
        return store.saveCapture(project, entryId, kind, file, start, end, metadata, "complete");
    }

    private File prepareFailedAudioPublication(Uri project, long at, byte[] original) throws Exception {
        File pending = fixtureFile("audio", original);
        String entryId = UUID.randomUUID().toString();
        JSONObject metadata = fixtureMetadata();
        store.beginCapture(project, entryId, "audio", pending, at, metadata);
        TestDocumentsProvider.failNextZipWrite();
        try {
            store.saveCapture(project, entryId, "audio", pending, at, at + 4_000L, metadata, "complete");
            fail("The fixture must leave a durable pending publication");
        } catch (IOException expected) {
            assertArrayEquals(original, readFile(pending));
        }
        return pending;
    }

    private Uri createProject(String name) throws IOException {
        Uri archive = store.createProject(fixtureTree, name);
        ownedArchives.add(archive);
        return archive;
    }

    private File fixtureFile(String kind, byte[] value) throws Exception {
        File file = store.newPendingFile(kind);
        pendingFiles.add(file);
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(value); }
        return file;
    }

    private JSONObject fixtureMetadata() throws Exception {
        return new JSONObject().put("source", "instrumentation-byte-fixture-not-encoded-media")
                .put("location", new JSONObject().put("status", "unavailable"));
    }

    private byte[] bytes(Uri uri) throws IOException {
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("Provider did not return media bytes");
        return readAll(input);
    }

    private byte[] readFile(File file) throws IOException { return readAll(new FileInputStream(file)); }

    private byte[] readAll(InputStream input) throws IOException {
        try (InputStream owned = input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = owned.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toByteArray();
        }
    }

    private void assertSingleExternalZip() {
        File[] external = fixtureRoot.listFiles();
        assertNotNull(external);
        assertEquals("A project must publish one archive, without external loose files or project directories", 1, external.length);
        assertTrue(external[0].isFile());
        assertTrue(external[0].getName().endsWith(".zip"));
    }

    private void assertWorkingFolderHasIndexAndMedia(Uri working) {
        String prefix = "root:" + fixtureRoot.getName() + "/";
        String documentId = DocumentsContract.getDocumentId(working);
        assertTrue(documentId.startsWith(prefix));
        File directory = new File(fixtureRoot, documentId.substring(prefix.length()));
        assertTrue(new File(directory, "index.json").isFile());
        assertTrue(new File(directory, "media").isDirectory());
    }

    private int exportedZipCount() {
        File[] archives = fixtureRoot.listFiles(file -> file.isFile() && file.getName().endsWith(".zip"));
        assertNotNull(archives);
        return archives.length;
    }

    private byte[] encodedPhoto(int color) {
        Bitmap bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(color);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, encoded));
            return encoded.toByteArray();
        } finally { bitmap.recycle(); }
    }

    private JSONObject archivedIndex(byte[] archive) throws Exception {
        byte[] value = archiveMembers(archive).get("index.json");
        assertNotNull("ZIP must contain its authoritative metadata index", value);
        return new JSONObject(new String(value, StandardCharsets.UTF_8));
    }

    private Map<String, byte[]> archiveMembers(byte[] archive) throws IOException {
        Map<String, byte[]> members = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) { zip.closeEntry(); continue; }
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                int count;
                while ((count = zip.read(buffer)) != -1) output.write(buffer, 0, count);
                assertNull("Valid published archives must not contain duplicate members", members.put(entry.getName(), output.toByteArray()));
                zip.closeEntry();
            }
        }
        return members;
    }

    private JSONObject emptyIndex(String name) throws Exception {
        return new JSONObject().put("schemaVersion", 1).put("format", "fieldnote-project")
                .put("id", UUID.randomUUID().toString()).put("name", name)
                .put("createdAt", "2026-11-05T15:00:00Z").put("revision", 0)
                .put("entries", new JSONArray());
    }

    private Uri writeEmptyProjectArchive(String name, String createdAt) throws Exception {
        Map<String, byte[]> members = new LinkedHashMap<>();
        members.put("index.json", emptyIndex(name).put("createdAt", createdAt).toString().getBytes(StandardCharsets.UTF_8));
        return writeArchive(name, zip(members));
    }

    private Uri writeIndexArchive(String name, JSONObject index, byte[] singleOriginal) throws Exception {
        Map<String, byte[]> members = new LinkedHashMap<>();
        members.put("index.json", index.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject media = index.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
        members.put(media.getString("path"), singleOriginal);
        return writeArchive(name, zip(members));
    }

    private JSONObject indexedFixture(String name, String filename, byte[] original) throws Exception {
        JSONObject media = new JSONObject().put("id", "fixture-photo")
                .put("kind", "photo").put("filename", filename).put("path", "media/" + filename)
                .put("startedAt", "2026-11-05T15:10:00Z").put("endedAt", "2026-11-05T15:10:00Z")
                .put("durationMs", 0).put("attachedAt", "2026-11-05T15:10:01Z")
                .put("bytes", original.length).put("sha256", sha256(original))
                .put("status", "complete").put("metadata", fixtureMetadata());
        JSONObject entry = new JSONObject().put("id", "fixture-entry")
                .put("createdAt", "2026-11-05T15:10:00Z").put("media", new JSONArray().put(media));
        return emptyIndex(name).put("entries", new JSONArray().put(entry));
    }

    private String sha256(byte[] bytes) throws Exception {
        StringBuilder result = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes))
            result.append(String.format(Locale.US, "%02x", value & 0xff));
        return result.toString();
    }

    private byte[] zip(Map<String, byte[]> members) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream output = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> member : members.entrySet()) {
                output.putNextEntry(new ZipEntry(member.getKey()));
                output.write(member.getValue());
                output.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private Uri writeArchive(String name, byte[] archive) throws IOException {
        File file = new File(fixtureRoot, name);
        writeFile(file, archive);
        Uri archiveUri = DocumentsContract.buildDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + "/" + name);
        ownedArchives.add(archiveUri);
        return archiveUri;
    }

    private void writeFile(File file, byte[] value) throws IOException {
        assertInsideFixture(file);
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(value); }
    }

    private void assertArchiveRejected(Uri archive) throws Exception {
        byte[] before = bytes(archive);
        try {
            store.readProject(archive);
            fail("Unsafe or incomplete ZIP must not be accepted as a project");
        } catch (IOException expected) {
            assertArrayEquals("Rejected import must not rewrite its source", before, bytes(archive));
        }
    }

    private byte[] replaceAscii(byte[] archive, String oldName, String newName) {
        byte[] oldBytes = oldName.getBytes(StandardCharsets.US_ASCII);
        byte[] newBytes = newName.getBytes(StandardCharsets.US_ASCII);
        assertEquals(oldBytes.length, newBytes.length);
        byte[] result = archive.clone();
        int changed = 0;
        for (int i = 0; i <= result.length - oldBytes.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(result, i, i + oldBytes.length), oldBytes)) {
                System.arraycopy(newBytes, 0, result, i, newBytes.length);
                changed++;
                i += oldBytes.length - 1;
            }
        }
        assertEquals("Replace the local header and central-directory name only", 2, changed);
        return result;
    }

    private void deleteFixtureTree(File target) throws IOException {
        assertInsideFixture(target);
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children == null) throw new IOException("Cannot list fixture for cleanup");
            for (File child : children) deleteFixtureTree(child);
        }
        if (target.exists() && !target.delete()) throw new IOException("Could not remove owned fixture");
    }

    private void assertInsideFixture(File target) throws IOException {
        String base = fixtureRoot.getCanonicalPath();
        String path = target.getCanonicalPath();
        if (!path.equals(base) && !path.startsWith(base + File.separator)) throw new IOException("Fixture path escaped test root");
    }

    private void deleteOwnPending(File file) throws IOException {
        File directory = new File(context.getFilesDir(), "pending-captures").getCanonicalFile();
        if (!directory.equals(file.getCanonicalFile().getParentFile())) throw new IOException("Pending fixture path escaped staging");
        if (file.exists() && !file.delete()) throw new IOException("Could not remove owned pending fixture");
    }

    private void deleteOwnPublication(Uri archive) throws Exception {
        // Only remove this test URI's recovery directory, never another project's.
        File parent = new File(context.getFilesDir(), "archive-publications").getCanonicalFile();
        File owned = new File(parent, sha256(archive.toString().getBytes(StandardCharsets.UTF_8))).getCanonicalFile();
        if (!parent.equals(owned.getParentFile())) throw new IOException("Publication fixture escaped its root");
        deletePublicationTree(owned, owned);
    }

    private void deletePublicationTree(File target, File ownedRoot) throws IOException {
        String allowed = ownedRoot.getCanonicalPath();
        String actual = target.getCanonicalPath();
        if (!actual.equals(allowed) && !actual.startsWith(allowed + File.separator))
            throw new IOException("Publication fixture escaped its owned directory");
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children == null) throw new IOException("Could not list publication fixture");
            for (File child : children) deletePublicationTree(child, ownedRoot);
        }
        if (target.exists() && !target.delete()) throw new IOException("Could not remove publication fixture");
    }
}

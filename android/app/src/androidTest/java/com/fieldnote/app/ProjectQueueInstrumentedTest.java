package com.fieldnote.app;

import static org.junit.Assert.*;

import android.app.job.JobScheduler;
import android.app.job.JobInfo;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.AtomicFile;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Byte fixtures exercise durable queuing; native recorder acceptance lives separately. */
@RunWith(AndroidJUnit4.class)
public final class ProjectQueueInstrumentedTest {
    private Context context;
    private ProjectStore store;
    private SharedPreferences bookmarks;
    private Map<String, ?> previousBookmarks;
    private File fixtureRoot;
    private Uri fixtureTree;
    private Uri project;
    private ExecutorService captures;
    private final ConcurrentLinkedQueue<File> ownedPending = new ConcurrentLinkedQueue<>();
    private final List<Uri> ownedProjects = new ArrayList<>();
    private final List<AtomicFile> ownedWatchReceipts = new ArrayList<>();

    @Before public void setUp() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        store = new ProjectStore(context);
        bookmarks = context.getSharedPreferences("fieldnote-folders", Context.MODE_PRIVATE);
        previousBookmarks = bookmarks.getAll();
        TestDocumentsProvider.clearFailures();
        ProjectPublisher.retry(context);
        awaitCondition("A previous publisher must finish before queue fixtures start", 10_000L,
                () -> !ProjectPublisher.snapshot().running);
        String name = "queue-instrumentation-" + UUID.randomUUID();
        File base = TestDocumentsProvider.rootDirectory(context);
        assertTrue(base.isDirectory() || base.mkdirs());
        fixtureRoot = new File(base, name);
        assertTrue(fixtureRoot.mkdir());
        fixtureTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "root:" + name);
        captures = Executors.newFixedThreadPool(4);
    }

    @After public void tearDown() throws Exception {
        TestDocumentsProvider.clearFailures();
        if (captures != null) {
            captures.shutdown();
            assertTrue("Capture fixture tasks must exit before cleanup", captures.awaitTermination(10, TimeUnit.SECONDS));
        }
        if (context != null) {
            // Release provider holds first, then let any accepted originals finish.
            // Never delete an original while its publisher could still be reading it.
            ProjectPublisher.retry(context);
            awaitCondition("Publisher must leave its critical section before cleanup", 15_000L,
                    () -> !ProjectPublisher.snapshot().running);
            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            if (scheduler != null) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> scheduler.cancel(ProjectPublisher.JOB_ID));
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                awaitCondition("A stopped late job must unwind before fixture cleanup", 10_000L,
                        () -> !ProjectPublisher.snapshot().running);
            }
        }
        for (File file : ownedPending) {
            deleteOwnedPending(file);
            deleteOwnedPending(new File(file.getPath() + ".json"));
            deleteOwnedPending(new File(file.getPath() + ".json.bak"));
            deleteOwnedPending(new File(file.getPath() + ".json.new"));
        }
        for (AtomicFile receipt : ownedWatchReceipts) receipt.delete();
        for (Uri ownedProject : ownedProjects) {
            File parent = new File(context.getFilesDir(), "archive-publications").getCanonicalFile();
            File owned = new File(parent, sha256(ownedProject.toString().getBytes(StandardCharsets.UTF_8))).getCanonicalFile();
            assertEquals(parent, owned.getParentFile());
            deleteOwnedTree(owned, owned);
        }
        if (fixtureRoot != null) deleteOwnedTree(fixtureRoot, fixtureRoot);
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
    }

    private class IsolatedQueueContext extends ContextWrapper {
        final AtomicInteger schedulerQueries = new AtomicInteger();

        IsolatedQueueContext() { super(context); }
        @Override public Context getApplicationContext() { return this; }
        @Override public File getFilesDir() { return fixtureRoot; }
        @Override public File getCacheDir() { return fixtureRoot; }
        @Override public Object getSystemService(String name) {
            if (!Context.JOB_SCHEDULER_SERVICE.equals(name)) return super.getSystemService(name);
            schedulerQueries.incrementAndGet();
            return null;
        }
    }

    @Test public void startupAvoidsEmptySaveJobsAndStillRecoversAPendingCapture() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        ProjectPublisher.kick(isolated);
        awaitCondition("an empty startup scan finishes", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertEquals("Empty startup does not consume an Android job", 0, isolated.schedulerQueries.get());
        assertEquals("", ProjectPublisher.snapshot().error);
        ProjectStore local = new ProjectStore(isolated);
        Uri project = createWorkingProject("Startup recovery");
        File original = local.newPendingFile("photo");
        Files.write(original.toPath(), "queued original".getBytes(StandardCharsets.UTF_8));
        TestDocumentsProvider.monitorReads(local.children(project).get("index.json").uri, 1);
        assertThrows(IOException.class, () -> local.saveCapture(project, "entry", "photo", original, 100, 100,
                new JSONObject(), "complete"));
        ProjectPublisher.kick(isolated);
        awaitCondition("the startup worker recovers an old capture", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertTrue("A nonempty queue requests system recovery", isolated.schedulerQueries.get() > 0);
        assertFalse(original.exists());
        assertEquals(1, local.readProject(project).getJSONArray("entries").length());
        assertEquals(0, local.pendingCount());
    }

    @Test public void retryWithNoRecoverableWorkDoesNotStartAJobOrReportASchedulerError() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        ProjectPublisher.retry(isolated);
        awaitCondition("the explicit queue check completes", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertEquals(0, isolated.schedulerQueries.get());
        assertEquals("", ProjectPublisher.snapshot().error);
        assertEquals(0, ProjectPublisher.snapshot().pendingCount);
        File incomplete = new ProjectStore(isolated).newPendingFile("photo");
        ProjectPublisher.retry(isolated);
        awaitCondition("the explicit retry leaves unfinished originals alone", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertEquals(0, isolated.schedulerQueries.get());
        assertTrue(incomplete.exists());
        assertEquals(1, ProjectPublisher.snapshot().unfinishedCount);
    }

    @Test public void startupLeavesUnfinishedCapturesVisibleWithoutSchedulingRetries() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        ProjectStore local = new ProjectStore(isolated);
        Uri project = createWorkingProject("Incomplete capture");
        File original = local.newPendingFile("audio");
        local.beginCapture(project, "entry", "audio", original, 100, new JSONObject());
        try {
            for (int pass = 0; pass < 2; pass++) {
                ProjectPublisher.kick(isolated);
                awaitCondition("the pending scan finishes", 10_000, () -> !ProjectPublisher.snapshot().running);
                assertEquals(1, ProjectPublisher.snapshot().unfinishedCount);
                assertEquals(0, ProjectPublisher.snapshot().finalizedCount);
                assertEquals("", ProjectPublisher.snapshot().error);
                assertEquals(0, isolated.schedulerQueries.get());
                assertTrue(original.exists());
            }
        } finally { local.abandonCapture(original, "Fixture complete"); }
    }

    @Test public void startupReportsAnUnreadableJournalEvenWithNoFinalizedCaptures() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        File original = new ProjectStore(isolated).newPendingFile("audio");
        File journal = new File(original.getPath() + ".json");
        Files.write(journal.toPath(), "{".getBytes(StandardCharsets.UTF_8));
        ProjectPublisher.kick(isolated);
        awaitCondition("the unreadable item is reported", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertTrue(original.exists());
        assertTrue(journal.exists());
        assertEquals(1, ProjectPublisher.snapshot().unfinishedCount);
        assertFalse(ProjectPublisher.snapshot().error.isEmpty());
    }

    @Test public void unreadableStartupQueueRetainsAnErrorAndRequestsRecovery() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        assertTrue(new File(fixtureRoot, "pending-captures").createNewFile());
        ProjectPublisher.kick(isolated);
        awaitCondition("the failed scan finishes", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertTrue(isolated.schedulerQueries.get() > 0);
        assertTrue(ProjectPublisher.snapshot().error.contains("Cannot inspect pending-captures"));
    }

    private final class HeldStartupContext extends IsolatedQueueContext {
        final CountDownLatch scanning = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override public File getFilesDir() {
            scanning.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Scan timed out");
            } catch (InterruptedException interrupted) { throw new IllegalStateException(interrupted); }
            return super.getFilesDir();
        }
    }

    @Test public void reopeningDuringAnEmptyStartupScanDoesNotScheduleAJob() throws Exception {
        HeldStartupContext isolated = new HeldStartupContext();
        try {
            ProjectPublisher.kick(isolated);
            assertTrue(isolated.scanning.await(5, TimeUnit.SECONDS));
            ProjectPublisher.kick(isolated);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        } finally { isolated.release.countDown(); }
        awaitCondition("both startup requests finish", 10_000, () -> !ProjectPublisher.snapshot().running);
        assertEquals(0, isolated.schedulerQueries.get());
        assertEquals("", ProjectPublisher.snapshot().error);
    }

    @Test public void startupScanSupersedesOlderQueuedCounts() throws Exception {
        IsolatedQueueContext isolated = new IsolatedQueueContext();
        File transientPhoto = new ProjectStore(isolated).newPendingFile("photo");
        assertTrue(transientPhoto.exists());
        var refresh = ProjectPublisher.class.getDeclaredMethod("refreshCounts", Context.class);
        var executor = ProjectPublisher.class.getDeclaredField("WORKER");
        refresh.setAccessible(true);
        executor.setAccessible(true);
        ExecutorService worker = (ExecutorService) executor.get(null);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertTrue(new Handler(Looper.getMainLooper()).post(() -> {
            entered.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }));
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            refresh.invoke(null, isolated);
            worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
            assertTrue(transientPhoto.delete());
            ProjectPublisher.kick(isolated);
            worker.submit(() -> {}).get(2, TimeUnit.SECONDS);
        } finally { release.countDown(); }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        assertFalse(ProjectPublisher.snapshot().running);
        assertEquals(0, ProjectPublisher.snapshot().pendingCount);
    }

    @Test public void startupScanDoesNotClearANewerCaptureRequest() throws Exception {
        Uri target = createWorkingProject("New during startup");
        HeldStartupContext isolated = new HeldStartupContext();
        QueuedCapture staged;
        try {
            ProjectPublisher.kick(isolated);
            assertTrue(isolated.scanning.await(5, TimeUnit.SECONDS));
            assertTrue(ProjectPublisher.snapshot().running);
            staged = stageFixture(target, "new", "photo", 100, 100, "arrived during startup", null);
            InstrumentationRegistry.getInstrumentation().waitForIdleSync();
            assertEquals("Only the real capture needs scheduling", 0, isolated.schedulerQueries.get());
        } finally { isolated.release.countDown(); }
        awaitOwnQueueDrained(java.util.Collections.singletonList(staged));
        assertEquals(1, store.readProject(target).getJSONArray("entries").length());
    }

    @Test public void publisherCallbacksStayResponsiveWhileCaptureJournalIsLocked() throws Exception {
        java.lang.reflect.Field field = ProjectStore.class.getDeclaredField("CAPTURE_LOCK");
        field.setAccessible(true);
        Object captureLock = field.get(null);
        CountDownLatch acquired = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> writer = captures.submit(() -> {
            synchronized (captureLock) {
                acquired.countDown();
                release.await();
            }
            return null;
        });
        try {
            assertTrue("The background journal writer owns the capture lock", acquired.await(3, TimeUnit.SECONDS));
            CountDownLatch requested = new CountDownLatch(1);
            CountDownLatch responsive = new CountDownLatch(1);
            Handler main = new Handler(Looper.getMainLooper());
            assertTrue(main.post(() -> {
                ProjectPublisher.retry(context); // Queues pump before the sentinel below.
                requested.countDown();
                main.post(responsive::countDown);
            }));
            assertTrue("The main thread accepts the publication request", requested.await(3, TimeUnit.SECONDS));
            assertTrue("Publisher callbacks must not wait for capture-journal disk I/O on the main thread",
                    responsive.await(3, TimeUnit.SECONDS));
            assertFalse("Responsiveness must be established before the writer releases its lock", writer.isDone());
        } finally {
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
        }
        awaitCondition("The publisher finishes after the journal writer releases its lock", 10_000L,
                () -> !ProjectPublisher.snapshot().running);
        assertEquals(store.pendingCount(), ProjectPublisher.snapshot().pendingCount);
        assertEquals(store.retryablePendingCount(), ProjectPublisher.snapshot().finalizedCount);
    }

    @Test public void watchRecordingRetriesStayInTheInitiallySelectedProject() throws Exception {
        Uri originalProject = createWorkingProject("Watch destination");
        String clipId = ownWatchClip();
        long start = System.currentTimeMillis();
        long end = start + 150;
        byte[] audio = watchFixtureAudio();
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, end, audio.length, new ByteArrayInputStream(audio, 0, audio.length / 2)));
        assertFalse(watchPending(clipId).exists());

        Uri nextProject = createWorkingProject("Project selected after disconnect");
        assertEquals(nextProject, store.currentProject());
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, end + 1, audio.length, new ByteArrayInputStream(audio)));
        assertFalse(watchPending(clipId).exists());
        WatchRecordingImporter.importRecording(context, clipId, start, end, audio.length,
                new ByteArrayInputStream(audio));
        awaitWatchPublication(clipId);

        WatchRecordingImporter.importRecording(context, clipId, start, end, audio.length,
                new ByteArrayInputStream(audio));
        byte[] altered = audio.clone();
        altered[altered.length - 1] ^= 1;
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, end, altered.length, new ByteArrayInputStream(altered)));

        JSONArray entries = store.readProject(originalProject).getJSONArray("entries");
        assertEquals(1, entries.length());
        JSONArray originals = entries.getJSONObject(0).getJSONArray("media");
        assertEquals(1, originals.length());
        JSONObject original = originals.getJSONObject(0);
        assertEquals("wear-os", original.getJSONObject("metadata").getString("source"));
        assertTrue(original.getJSONObject("metadata").getLong("encodedDurationMs") > 0);
        assertEquals(Instant.ofEpochMilli(start).toString(), original.getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(end).toString(), original.getString("endedAt"));
        assertArrayEquals(audio, readUri(store.mediaUri(originalProject, original.getString("path"))));
        assertEquals(0, store.readProject(nextProject).getJSONArray("entries").length());
    }

    @Test public void olderWatchReceiptWaitsForConfirmationAcrossDisconnectAndRetry() throws Exception {
        Uri destination = createWorkingProject("Earlier watch");
        String clip = ownWatchClip();
        long start = System.currentTimeMillis();
        byte[] audio = watchFixtureAudio();
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clip,
                start, start + 150, audio.length, new ByteArrayInputStream(audio, 0, audio.length / 2)));
        File receipt = new File(context.getFilesDir(), "watch-recording-receipts/" + clip + ".json");
        JSONObject older = new JSONObject(new String(readFile(receipt), StandardCharsets.UTF_8));
        older.remove("projectId");
        Files.write(receipt.toPath(), older.toString().getBytes(StandardCharsets.UTF_8));
        File index = new File(fixtureRoot, "Earlier watch/index.json");
        byte[] original = readFile(index);
        String replacement = UUID.randomUUID().toString();
        Files.write(index.toPath(), store.readProject(destination).put("id", replacement).toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(replacement, store.readProject(destination).getString("id"));
        for (int i = 0; i < 2; i++) {
            WatchRecordingImporter.importRecording(context, clip, start, start + 150, audio.length, new ByteArrayInputStream(audio));
            assertTrue(store.pendingSnapshot(destination).needsConfirmation());
            assertEquals(0, store.retryPending());
            assertEquals(0, store.pendingEntries(destination).length());
            assertArrayEquals(audio, readFile(watchPending(clip)));
            assertEquals(0, store.readProject(destination).getJSONArray("entries").length());
        }
        Files.write(index.toPath(), original);
        String originalId = store.readProject(destination).getString("id");
        assertNotEquals(replacement, originalId);
        var review = store.reviewUnsavedCaptures(destination, originalId);
        assertEquals(1, review.older().size());
        store.confirmOlderCapture(review.older().get(0));
        awaitWatchPublication(clip);
        WatchRecordingImporter.importRecording(context, clip, start, start + 150, audio.length, new ByteArrayInputStream(audio));
        assertFalse(watchPending(clip).exists());
        JSONArray entries = store.readProject(destination).getJSONArray("entries");
        assertEquals(1, entries.length());
        JSONObject item = entries.getJSONObject(0).getJSONArray("media").getJSONObject(0);
        assertArrayEquals(audio, readUri(store.mediaUri(destination, item.getString("path"))));
    }

    @Test public void watchRetryCannotSwitchNotebooksWhenTheFolderIsReplaced() throws Exception {
        Uri project = createWorkingProject("Watch identity");
        String clip = ownWatchClip();
        long start = System.currentTimeMillis();
        byte[] audio = watchFixtureAudio();
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clip,
                start, start + 150, audio.length, new ByteArrayInputStream(audio, 0, audio.length / 2)));
        File index = new File(fixtureRoot, "Watch identity/index.json");
        byte[] original = readFile(index);
        String replacement = UUID.randomUUID().toString();
        Files.write(index.toPath(), store.readProject(project).put("id", replacement).toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(replacement, store.readProject(project).getString("id"));
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clip,
                start, start + 150, audio.length, new ByteArrayInputStream(audio)));
        assertFalse(watchPending(clip).exists());
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        Files.write(index.toPath(), original);
        assertNotEquals(replacement, store.readProject(project).getString("id"));
        WatchRecordingImporter.importRecording(context, clip, start, start + 150, audio.length, new ByteArrayInputStream(audio));
        awaitWatchPublication(clip);
        assertEquals(1, store.readProject(project).getJSONArray("entries").length());
    }

    @Test public void watchRetryCannotAcknowledgeDifferentRetainedBytesOfTheSameLength() throws Exception {
        Uri destination = createWorkingProject("Interrupted watch transfer");
        String clipId = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        byte[] altered = audio.clone();
        altered[altered.length - 1] ^= 1;
        File retained = watchPending(clipId);
        File directory = retained.getParentFile();
        assertTrue(directory.isDirectory() || directory.mkdirs());
        long start = System.currentTimeMillis();
        Files.write(retained.toPath(), altered);
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, start + 150, audio.length, new ByteArrayInputStream(audio)));
        assertArrayEquals(altered, readFile(retained));
        assertEquals(0, store.pendingEntries(destination).length());
        assertEquals(0, store.readProject(destination).getJSONArray("entries").length());

        Files.write(retained.toPath(), audio);
        WatchRecordingImporter.importRecording(context, clipId, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        awaitWatchPublication(clipId);
        Files.write(retained.toPath(), altered);
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, start + 150, audio.length, new ByteArrayInputStream(audio)));
        assertArrayEquals(altered, readFile(retained));
        assertEquals(0, store.pendingEntries(destination).length());
        assertEquals(1, store.readProject(destination).getJSONArray("entries").length());
    }

    private File stageWatchDuringOutage(Uri project, String clipId, long start, byte[] audio) throws Exception {
        TestDocumentsProvider.monitorReads(store.children(project).get("index.json").uri, 100);
        WatchRecordingImporter.importRecording(context, clipId, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        awaitCondition("the offline folder keeps the watch clip queued", 10_000,
                () -> !ProjectPublisher.snapshot().running);
        File retained = watchPending(clipId);
        assertArrayEquals(audio, readFile(retained));
        assertTrue(new File(retained.getPath() + ".json").isFile());
        return retained;
    }

    @Test public void watchRetryRestoresMissingBytesForAnUnresolvedReceipt() throws Exception {
        Uri project = createWorkingProject("Interrupted watch publication");
        String clipId = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        long start = System.currentTimeMillis();
        File retained = stageWatchDuringOutage(project, clipId, start, audio);
        Files.delete(retained.toPath());
        Files.move(new File(retained.getPath() + ".json").toPath(), new File(retained.getPath() + ".json.bak").toPath());
        WatchRecordingImporter.importRecording(context, clipId, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        assertArrayEquals(audio, readFile(retained));
        TestDocumentsProvider.clearFailures();
        ProjectPublisher.retry(context);
        awaitWatchPublication(clipId);
        JSONObject index = store.readProject(project);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject saved = index.getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
        assertArrayEquals(audio, readUri(store.mediaUri(project, saved.getString("path"))));
    }

    @Test public void reviewingAnOlderWatchClipDoesNotWaitForAnotherTransfer() throws Exception {
        Uri destination = createWorkingProject("Concurrent watch review");
        String clip = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        long start = System.currentTimeMillis();
        File retained = stageWatchDuringOutage(destination, clip, start, audio);
        File journal = new File(retained.getPath() + ".json");
        JSONObject older = new JSONObject(new String(readFile(journal), StandardCharsets.UTF_8));
        older.remove("projectId");
        Files.write(journal.toPath(), older.toString().getBytes(StandardCharsets.UTF_8));
        TestDocumentsProvider.clearFailures();
        String other = ownWatchClip();
        CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1);
        InputStream delayed = new ByteArrayInputStream(audio, 0, audio.length / 2) {
            @Override public int read(byte[] bytes, int offset, int length) {
                reading.countDown();
                try { assertTrue(release.await(20, TimeUnit.SECONDS)); }
                catch (InterruptedException stopped) { throw new AssertionError(stopped); }
                return super.read(bytes, offset, length);
            }
        };
        var transfer = captures.submit(() -> assertThrows(IOException.class, () ->
                WatchRecordingImporter.importRecording(context, other, start + 200, start + 350, audio.length, delayed)));
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            var review = captures.submit(() -> store.reviewUnsavedCaptures(destination, store.knownProjectId(destination)));
            var ready = review.get(5, TimeUnit.SECONDS);
            assertEquals(1, ready.older().size());
            assertFalse(transfer.isDone());
            assertArrayEquals(audio, readFile(retained));
        } finally {
            release.countDown();
            transfer.get(10, TimeUnit.SECONDS);
        }
    }

    @Test public void anOlderWatchSaveStillHasToMatchItsOriginalReceipt() throws Exception {
        Uri destination = createWorkingProject("Old watch receipt");
        String clip = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        File retained = stageWatchDuringOutage(destination, clip, System.currentTimeMillis(), audio);
        File journal = new File(retained.getPath() + ".json");
        File receipt = new File(context.getFilesDir(), "watch-recording-receipts/" + clip + ".json");
        for (File file : new File[]{receipt, journal}) {
            JSONObject old = new JSONObject(new String(readFile(file), StandardCharsets.UTF_8));
            old.remove("projectId");
            old.remove("receivedBytes");
            old.remove("receivedSha256");
            Files.write(file.toPath(), old.toString().getBytes(StandardCharsets.UTF_8));
        }
        byte[] changed = audio.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(retained.toPath(), changed);
        TestDocumentsProvider.clearFailures();
        String id = store.knownProjectId(destination);
        var invalid = store.reviewUnsavedCaptures(destination, id);
        assertTrue(invalid.older().isEmpty());
        assertEquals(1, invalid.unavailable());
        assertArrayEquals(changed, readFile(retained));
        Files.write(retained.toPath(), audio);
        var ready = store.reviewUnsavedCaptures(destination, id);
        assertEquals(1, ready.older().size());
        store.confirmOlderCapture(ready.older().get(0));
        awaitWatchPublication(clip);
        assertEquals(1, store.readProject(destination).getJSONArray("entries").length());
    }

    @Test public void delayedWatchPublicationRejectsChangedBytesBeforeIndexing() throws Exception {
        Uri project = createWorkingProject("Watch copy verification");
        String clipId = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        File retained = stageWatchDuringOutage(project, clipId, System.currentTimeMillis(), audio);
        byte[] changed = audio.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(retained.toPath(), changed);
        TestDocumentsProvider.clearFailures();
        assertThrows(IOException.class, store::retryPending);
        assertArrayEquals(changed, readFile(retained));
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        Files.write(retained.toPath(), audio);
        assertEquals(1, store.retryPending());
        assertEquals(1, store.readProject(project).getJSONArray("entries").length());
    }

    @Test public void watchRecordingRequiresASelectedProjectAndFinalizedAudio() throws Exception {
        Uri destination = createWorkingProject("Reject invalid watch audio");
        String clipId = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        long start = System.currentTimeMillis();
        long end = start + 150;
        store.setCurrentProject(null);
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, end, audio.length, new ByteArrayInputStream(audio)));
        assertFalse(watchPending(clipId).exists());

        store.setCurrentProject(destination);
        byte[] invalid = new byte[audio.length];
        System.arraycopy(audio, 0, invalid, 0, 8); // Keep the ftyp header but omit the track and samples.
        assertThrows(IOException.class, () -> WatchRecordingImporter.importRecording(context, clipId,
                start, end, invalid.length, new ByteArrayInputStream(invalid)));
        assertFalse(watchPending(clipId).exists());
        assertEquals(0, store.pendingEntries(destination).length());
        assertEquals(0, store.readProject(destination).getJSONArray("entries").length());

        WatchRecordingImporter.importRecording(context, clipId, start, end, audio.length,
                new ByteArrayInputStream(audio));
        awaitWatchPublication(clipId);
        assertEquals(1, store.readProject(destination).getJSONArray("entries").length());
    }

    @Test public void separateWatchRecordingsFollowTheProjectSelectedForEachTransfer() throws Exception {
        Uri firstProject = createWorkingProject("First watch project");
        String first = ownWatchClip();
        String second = ownWatchClip();
        String third = ownWatchClip();
        byte[] audio = watchFixtureAudio();
        long start = System.currentTimeMillis();
        // Identical encoded bytes from distinct capture IDs still produce separate notes.
        WatchRecordingImporter.importRecording(context, first, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        WatchRecordingImporter.importRecording(context, second, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        Uri secondProject = createWorkingProject("Second watch project");
        WatchRecordingImporter.importRecording(context, third, start, start + 150, audio.length,
                new ByteArrayInputStream(audio));
        awaitWatchPublication(first, second, third);

        JSONArray firstEntries = store.readProject(firstProject).getJSONArray("entries");
        JSONArray secondEntries = store.readProject(secondProject).getJSONArray("entries");
        assertEquals(2, firstEntries.length());
        assertEquals(1, secondEntries.length());
        assertEquals(1, entryById(firstEntries, "watch-" + first).getJSONArray("media").length());
        assertEquals(1, entryById(firstEntries, "watch-" + second).getJSONArray("media").length());
        assertEquals(1, entryById(secondEntries, "watch-" + third).getJSONArray("media").length());
    }

    @Test public void blockedZipAllowsConcurrentAudioPhotoAndVideoStagingWithoutLostLinks() throws Exception {
        project = createProject("Concurrent queued originals");
        int baselinePending = store.pendingCount();
        byte[] previousZip = readUri(project);
        String firstEntry = UUID.randomUUID().toString();
        String secondEntry = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T18:00:00Z").toEpochMilli();
        List<QueuedCapture> queued = new ArrayList<>();
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextZipWrite(project)) {
            queued.add(captures.submit(() -> stageFixture(firstEntry, "audio", at, at + 4_000L, "first audio", "first-marker")).get(3, TimeUnit.SECONDS));
            assertTrue("The first publication must enter the provider hold", barrier.awaitBlocked(10, TimeUnit.SECONDS));
            assertTrue(barrier.isBlocked());

            CountDownLatch start = new CountDownLatch(1);
            Future<QueuedCapture> audio = captures.submit(() -> {
                start.await();
                return stageFixture(secondEntry, "audio", at + 10_000L, at + 14_000L, "second audio", "second-marker");
            });
            Future<QueuedCapture> photo = captures.submit(() -> {
                start.await();
                return stageFixture(firstEntry, "photo", at + 1_500L, at + 1_500L, "apparatus photo", null);
            });
            Future<QueuedCapture> video = captures.submit(() -> {
                start.await();
                return stageFixture(secondEntry, "video", at + 10_500L, at + 13_500L, "apparatus video", null);
            });
            start.countDown();
            queued.add(audio.get(3, TimeUnit.SECONDS));
            queued.add(photo.get(3, TimeUnit.SECONDS));
            queued.add(video.get(3, TimeUnit.SECONDS));
            assertTrue("Every staging operation must finish while ZIP publication is still blocked", barrier.isBlocked());
            assertFalse(barrier.timedOut());

            Future<JSONArray> overlay = captures.submit(() -> {
                assertEquals(baselinePending + 4, store.pendingCount());
                assertEquals(4, store.retryablePendingCount());
                return store.pendingEntries(project);
            });
            JSONArray pendingEntries = overlay.get(3, TimeUnit.SECONDS);
            assertEquals(2, pendingEntries.length());
            assertEquals(2, entryById(pendingEntries, firstEntry).getJSONArray("media").length());
            assertEquals(2, entryById(pendingEntries, secondEntry).getJSONArray("media").length());
            for (QueuedCapture capture : queued) assertStaged(capture, pendingEntries);
            assertArrayEquals("A local queue overlay must not imply external publication", previousZip, readUri(project));

            // Duplicate scheduling requests and a repeated durable stage use the same IDs.
            QueuedCapture repeated = queued.get(1);
            captures.submit(() -> store.stageCapture(project, repeated.entryId, repeated.kind, repeated.file,
                    repeated.start, repeated.end, repeated.metadata, "complete")).get(3, TimeUnit.SECONDS);
            for (int i = 0; i < 4; i++) ProjectPublisher.kick(context);
            assertTrue(barrier.isBlocked());
            barrier.release();
        }
        awaitOwnQueueDrained(queued);
        JSONObject index = store.readProject(project);
        assertEquals(2, index.getJSONArray("entries").length());
        for (QueuedCapture capture : queued) assertPublished(capture, index);
        assertEquals(2, entryById(index.getJSONArray("entries"), firstEntry).getJSONArray("media").length());
        assertEquals(2, entryById(index.getJSONArray("entries"), secondEntry).getJSONArray("media").length());
        assertEquals(baselinePending, store.pendingCount());
        assertSingleZip();
        byte[] committed = readUri(project);
        ProjectPublisher.retry(context);
        awaitCondition("An empty repeated drain must finish", 10_000L, () -> !ProjectPublisher.snapshot().running);
        assertArrayEquals("Repeated drain must not append duplicate media or republish", committed, readUri(project));
    }

    @Test public void failedBackgroundPublicationRetainsOriginalAndMarkersUntilExplicitRetry() throws Exception {
        project = createProject("Queued failure recovery");
        int baselinePending = store.pendingCount();
        byte[] previousZip = readUri(project);
        String entryId = UUID.randomUUID().toString();
        long at = Instant.parse("2026-11-05T18:10:00Z").toEpochMilli();
        QueuedCapture queued;
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextZipWrite(project)) {
            queued = captures.submit(() -> stageFixture(entryId, "audio", at, at + 5_000L, "retryable queued original", "retry-marker")).get(3, TimeUnit.SECONDS);
            assertTrue(barrier.awaitBlocked(10, TimeUnit.SECONDS));
            assertTrue(barrier.isBlocked());
            TestDocumentsProvider.failNextZipWriteAfterTruncate();
            barrier.release();
        }
        awaitCondition("A failed publisher must expose retained work and leave its worker", 10_000L,
                () -> !ProjectPublisher.snapshot().running && !ProjectPublisher.snapshot().error.isEmpty());
        assertEquals(baselinePending + 1, store.pendingCount());
        assertTrue(queued.file.isFile());
        assertArrayEquals(queued.bytes, readFile(queued.file));
        JSONObject journal = new JSONObject(new String(readFile(new File(queued.file.getPath() + ".json")), StandardCharsets.UTF_8));
        assertTrue(journal.getBoolean("finalized"));
        assertEquals(queued.local.getJSONArray("markers").toString(), journal.getJSONArray("markers").toString());
        assertArrayEquals("Truncated provider output must be restored to the last committed ZIP", previousZip, readUri(project));
        assertEquals(0, store.readProject(project).getJSONArray("entries").length());
        assertEquals(1, store.pendingEntries(project).length());

        ProjectPublisher.retry(context);
        List<QueuedCapture> capturesToDrain = new ArrayList<>();
        capturesToDrain.add(queued);
        awaitOwnQueueDrained(capturesToDrain);
        JSONObject index = new ProjectStore(context).readProject(project);
        assertEquals(1, index.getJSONArray("entries").length());
        assertEquals(1, entryById(index.getJSONArray("entries"), entryId).getJSONArray("media").length());
        assertPublished(queued, index);
        assertEquals(baselinePending, store.pendingCount());
        assertSingleZip();
    }

    @Test public void backgroundQueuePublishesFinalizedCaptureAndRetainsUnfinishedOriginal() throws Exception {
        project = createProject("Unfinished capture beside queue");
        int baselinePending = store.pendingCount();
        int baselineUnfinished = store.unfinishedPendingCount();
        long at = Instant.parse("2026-11-05T18:20:00Z").toEpochMilli();
        String completeEntry = UUID.randomUUID().toString();
        String unfinishedEntry = UUID.randomUUID().toString();
        byte[] unfinishedBytes = "Unfinished camera output must not be presented as a saved original".getBytes(StandardCharsets.UTF_8);
        QueuedCapture complete;
        File unfinished;
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextZipWrite(project)) {
            complete = captures.submit(() -> stageFixture(completeEntry, "audio", at, at + 3_000L,
                    "complete audio beside unfinished photo", "complete-marker")).get(3, TimeUnit.SECONDS);
            assertTrue(barrier.awaitBlocked(10, TimeUnit.SECONDS));
            unfinished = captures.submit(() -> {
                File file = store.newPendingFile("photo");
                ownedPending.add(file);
                try (FileOutputStream output = new FileOutputStream(file)) { output.write(unfinishedBytes); }
                store.beginCapture(project, unfinishedEntry, "photo", file, at + 1_000L, new JSONObject());
                return file;
            }).get(3, TimeUnit.SECONDS);
            assertTrue(barrier.isBlocked());
            assertFalse(barrier.timedOut());
            barrier.release();
        }
        List<QueuedCapture> accepted = new ArrayList<>();
        accepted.add(complete);
        awaitOwnQueueDrained(accepted);
        JSONObject index = store.readProject(project);
        assertEquals(1, index.getJSONArray("entries").length());
        assertPublished(complete, index);
        assertArrayEquals(unfinishedBytes, readFile(unfinished));
        JSONObject journal = new JSONObject(new String(readFile(new File(unfinished.getPath() + ".json")), StandardCharsets.UTF_8));
        assertFalse(journal.getBoolean("finalized"));
        assertEquals(unfinishedEntry, journal.getString("entryId"));
        assertEquals(baselinePending + 1, store.pendingCount());
        assertEquals(baselineUnfinished + 1, store.unfinishedPendingCount());
        assertEquals(0, store.pendingEntries(project).length());
        byte[] committed = readUri(project);
        ProjectPublisher.retry(context);
        awaitCondition("Unfinished output must not keep a publishing loop alive", 10_000L,
                () -> !ProjectPublisher.snapshot().running);
        assertArrayEquals(committed, readUri(project));
        assertArrayEquals(unfinishedBytes, readFile(unfinished));
        assertSingleZip();
    }

    @Test public void newlyStagedHealthyProjectBypassesUnrelatedFailureCooldownWithoutResettingBackoff() throws Exception {
        project = createProject("Unavailable project");
        Uri healthyProject = createProject("Healthy project");
        long at = Instant.parse("2026-11-05T18:30:00Z").toEpochMilli();
        QueuedCapture failing;
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextZipWrite(project)) {
            failing = captures.submit(() -> stageFixture(UUID.randomUUID().toString(), "audio", at, at + 3_000L,
                    "unavailable project original", "unavailable-marker")).get(3, TimeUnit.SECONDS);
            assertTrue(barrier.awaitBlocked(10, TimeUnit.SECONDS));
            TestDocumentsProvider.failNextZipWriteAfterTruncate();
            barrier.release();
        }
        awaitCondition("The unavailable project must enter automatic retry cooldown", 10_000L,
                () -> !ProjectPublisher.snapshot().running && !ProjectPublisher.snapshot().error.isEmpty());
        assertTrue(failing.file.isFile());

        // App refreshes and ordinary retry kicks must still respect that cooldown.
        ProjectPublisher.kick(context);
        assertFalse("An ordinary kick must not bypass failure backoff", ProjectPublisher.snapshot().running);
        captures.submit(() -> store.stageCapture(project, failing.entryId, failing.kind, failing.file,
                failing.start, failing.end, failing.metadata, "complete")).get(3, TimeUnit.SECONDS);
        assertFalse("Repeating an already-staged capture is not newly durable work", ProjectPublisher.snapshot().running);
        TestDocumentsProvider.failZipReads(project, 100);
        try {
            QueuedCapture healthy;
            try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextZipWrite(healthyProject)) {
                healthy = captures.submit(() -> stageFixture(healthyProject, UUID.randomUUID().toString(), "audio",
                        at + 10_000L, at + 14_000L, "healthy original during another project's cooldown", "healthy-marker"))
                        .get(3, TimeUnit.SECONDS);
                assertTrue("New durable work must reach its healthy ZIP before the 30-second cooldown",
                        barrier.awaitBlocked(10, TimeUnit.SECONDS));
                assertFalse(barrier.timedOut());
                barrier.release();
            }
            awaitOwnQueueDrained(java.util.Collections.singletonList(healthy));
            JSONObject healthyIndex = store.readProject(healthyProject);
            assertEquals(1, healthyIndex.getJSONArray("entries").length());
            assertPublished(healthyProject, healthy, healthyIndex);
            assertTrue("The unrelated failed original must remain recoverable", failing.file.isFile());
            assertArrayEquals(failing.bytes, readFile(failing.file));

            JobScheduler scheduler = context.getSystemService(JobScheduler.class);
            assertNotNull(scheduler);
            awaitCondition("New work must not reset the growing retry delay of the still-failing project", 10_000L, () -> {
                JobInfo job = scheduler.getPendingJob(ProjectPublisher.JOB_ID);
                return job != null && job.getMinLatencyMillis() > 45_000L;
            });
            ProjectPublisher.kick(context);
            assertFalse("Ordinary kicks still wait after the healthy original has published", ProjectPublisher.snapshot().running);
        } finally { TestDocumentsProvider.clearFailures(); }
    }

    @Test public void captureStagedDuringFailingPassGetsImmediateFollowUpPass() throws Exception {
        project = createProject("Failing active project");
        Uri healthyProject = createProject("Project staged during failure");
        long at = Instant.parse("2026-11-05T18:40:00Z").toEpochMilli();
        QueuedCapture failing;
        QueuedCapture healthy;
        try {
            try (TestDocumentsProvider.WriteBarrier firstWrite = TestDocumentsProvider.blockNextZipWrite(project)) {
                failing = captures.submit(() -> stageFixture(UUID.randomUUID().toString(), "audio", at, at + 3_000L,
                        "original in active failing pass", "active-failure-marker")).get(3, TimeUnit.SECONDS);
                assertTrue(firstWrite.awaitBlocked(10, TimeUnit.SECONDS));
                // The current pass has already taken its journal-file snapshot. This
                // second capture therefore requires a separate pass after it fails.
                try (TestDocumentsProvider.WriteBarrier secondWrite = TestDocumentsProvider.blockNextZipWrite(healthyProject)) {
                    healthy = captures.submit(() -> stageFixture(healthyProject, UUID.randomUUID().toString(), "audio",
                            at + 10_000L, at + 15_000L, "capture accepted during a failing pass", "follow-up-marker"))
                            .get(3, TimeUnit.SECONDS);
                    assertTrue(firstWrite.isBlocked());
                    TestDocumentsProvider.failZipReads(project, 100);
                    TestDocumentsProvider.failNextZipWriteAfterTruncate();
                    firstWrite.release();
                    assertTrue("A failed active pass must not strand work staged after its snapshot",
                            secondWrite.awaitBlocked(10, TimeUnit.SECONDS));
                    assertFalse(secondWrite.timedOut());
                    secondWrite.release();
                }
            }
            awaitOwnQueueDrained(java.util.Collections.singletonList(healthy));
            JSONObject index = store.readProject(healthyProject);
            assertEquals(1, index.getJSONArray("entries").length());
            assertPublished(healthyProject, healthy, index);
            assertTrue(failing.file.isFile());
            assertArrayEquals(failing.bytes, readFile(failing.file));
            assertFalse(ProjectPublisher.snapshot().error.isEmpty());
        } finally { TestDocumentsProvider.clearFailures(); }
    }

    private Uri createProject(String name) throws IOException {
        Uri created = store.createProject(fixtureTree, name);
        ownedProjects.add(created);
        return created;
    }

    private Uri createWorkingProject(String name) throws IOException {
        Uri created = store.createWorkingProject(fixtureTree, name);
        ownedProjects.add(created);
        return created;
    }

    private String ownWatchClip() {
        String clipId = UUID.randomUUID().toString();
        ownedPending.add(watchPending(clipId));
        ownedWatchReceipts.add(new AtomicFile(new File(context.getFilesDir(),
                "watch-recording-receipts/" + clipId + ".json")));
        return clipId;
    }

    private File watchPending(String clipId) {
        return new File(context.getFilesDir(), "pending-captures/capture-watch-" + clipId + ".m4a");
    }

    private byte[] watchFixtureAudio() throws IOException {
        // Generated AAC-LC silence: ffmpeg -f lavfi -i anullsrc=r=44100:cl=mono -t 0.15 -c:a aac.
        return readAll(InstrumentationRegistry.getInstrumentation().getContext()
                .getAssets().open("watch-aac-silence.m4a"));
    }

    private void awaitWatchPublication(String... clipIds) throws Exception {
        awaitCondition("Every watch original must publish", 15_000L, () -> {
            if (ProjectPublisher.snapshot().running) return false;
            for (String clipId : clipIds) {
                File pending = watchPending(clipId);
                if (pending.exists() || new File(pending.getPath() + ".json").exists()) return false;
            }
            return true;
        });
    }

    private QueuedCapture stageFixture(String entryId, String kind, long start, long end,
                                       String payload, String markerId) throws Exception {
        return stageFixture(project, entryId, kind, start, end, payload, markerId);
    }

    private QueuedCapture stageFixture(Uri destination, String entryId, String kind, long start, long end,
                                       String payload, String markerId) throws Exception {
        byte[] bytes = (payload + "; storage fixture, not encoded media").getBytes(StandardCharsets.UTF_8);
        File file = store.newPendingFile(kind);
        ownedPending.add(file);
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(bytes); }
        JSONObject metadata = new JSONObject().put("fixture", payload);
        store.beginCapture(destination, entryId, kind, file, start, metadata);
        if (markerId != null) store.addPendingAudioMarker(file, markerId, 750L, payload + " marker", start + 750L);
        JSONObject local = store.stageCapture(destination, entryId, kind, file, start, end, metadata, "complete");
        return new QueuedCapture(entryId, kind, file, bytes, start, end, metadata, local);
    }

    private void assertStaged(QueuedCapture capture, JSONArray pendingEntries) throws Exception {
        assertTrue(capture.local.getBoolean("_pending"));
        assertFalse("A staged summary must not fabricate an uncomputed checksum", capture.local.has("sha256"));
        assertTrue(capture.file.isFile());
        JSONObject entry = entryById(pendingEntries, capture.entryId);
        assertTrue(entry.getBoolean("_pending"));
        JSONObject pendingMedia = mediaById(entry, capture.local.getString("id"));
        assertEquals(capture.local.toString(), pendingMedia.toString());
        JSONObject journal = new JSONObject(new String(readFile(new File(capture.file.getPath() + ".json")), StandardCharsets.UTF_8));
        assertTrue(journal.getBoolean("finalized"));
        assertEquals(project.toString(), journal.getString("projectUri"));
        assertEquals(capture.entryId, journal.getString("entryId"));
        assertEquals(capture.start, journal.getLong("startedAtMs"));
        assertEquals(capture.end, journal.getLong("endedAtMs"));
    }

    private void assertPublished(QueuedCapture capture, JSONObject index) throws Exception {
        assertPublished(project, capture, index);
    }

    private void assertPublished(Uri destination, QueuedCapture capture, JSONObject index) throws Exception {
        JSONObject entry = entryById(index.getJSONArray("entries"), capture.entryId);
        JSONObject media = mediaById(entry, capture.local.getString("id"));
        assertFalse(media.optBoolean("_pending", false));
        assertEquals(capture.kind, media.getString("kind"));
        assertEquals(Instant.ofEpochMilli(capture.start).toString(), media.getString("startedAt"));
        assertEquals(Instant.ofEpochMilli(capture.end).toString(), media.getString("endedAt"));
        assertEquals(capture.end - capture.start, media.getLong("durationMs"));
        assertEquals(sha256(capture.bytes), media.getString("sha256"));
        assertEquals(capture.metadata.toString(), media.getJSONObject("metadata").toString());
        if (capture.local.has("markers")) {
            assertEquals(capture.local.getJSONArray("markers").toString(), media.getJSONArray("markers").toString());
            assertEquals(media.getString("id"), media.getJSONArray("markers").getJSONObject(0).getString("mediaId"));
        }
        assertArrayEquals(capture.bytes, readUri(store.mediaUri(destination, media.getString("path"))));
        assertFalse(capture.file.exists());
        assertFalse(new File(capture.file.getPath() + ".json").exists());
    }

    private void awaitOwnQueueDrained(List<QueuedCapture> queued) throws Exception {
        awaitCondition("Every staged original must publish after the provider is released", 15_000L, () -> {
            if (ProjectPublisher.snapshot().running) return false;
            for (QueuedCapture capture : queued)
                if (capture.file.exists() || new File(capture.file.getPath() + ".json").exists()) return false;
            return true;
        });
    }

    private void awaitCondition(String message, long timeoutMs, Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        do {
            if (condition.met()) return;
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail(message);
    }

    private JSONObject entryById(JSONArray entries, String id) throws Exception {
        for (int i = 0; i < entries.length(); i++)
            if (id.equals(entries.getJSONObject(i).getString("id"))) return entries.getJSONObject(i);
        throw new AssertionError("Missing entry " + id);
    }

    private JSONObject mediaById(JSONObject entry, String id) throws Exception {
        JSONArray media = entry.getJSONArray("media");
        for (int i = 0; i < media.length(); i++)
            if (id.equals(media.getJSONObject(i).getString("id"))) return media.getJSONObject(i);
        throw new AssertionError("Missing media " + id);
    }

    private void assertSingleZip() {
        File[] files = fixtureRoot.listFiles();
        assertNotNull(files);
        assertEquals(1, files.length);
        assertTrue(files[0].isFile());
        assertTrue(files[0].getName().endsWith(".zip"));
    }

    private byte[] readUri(Uri uri) throws IOException {
        InputStream input = context.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException("Test provider did not open the original");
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

    private String sha256(byte[] value) throws Exception {
        StringBuilder result = new StringBuilder();
        for (byte item : MessageDigest.getInstance("SHA-256").digest(value))
            result.append(String.format(Locale.US, "%02x", item & 0xff));
        return result.toString();
    }

    private void deleteOwnedPending(File file) throws IOException {
        File allowed = new File(context.getFilesDir(), "pending-captures").getCanonicalFile();
        if (!allowed.equals(file.getCanonicalFile().getParentFile())) throw new IOException("Queue fixture escaped staging");
        if (file.exists() && !file.delete()) throw new IOException("Could not remove owned queue fixture");
    }

    private void deleteOwnedTree(File target, File ownedRoot) throws IOException {
        String allowed = ownedRoot.getCanonicalPath();
        String actual = target.getCanonicalPath();
        if (!actual.equals(allowed) && !actual.startsWith(allowed + File.separator))
            throw new IOException("Queue fixture escaped its owned directory");
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children == null) throw new IOException("Could not list owned queue fixture");
            for (File child : children) deleteOwnedTree(child, ownedRoot);
        }
        if (target.exists() && !target.delete()) throw new IOException("Could not remove owned queue fixture");
    }

    private interface Condition { boolean met() throws Exception; }

    private static final class QueuedCapture {
        final String entryId;
        final String kind;
        final File file;
        final byte[] bytes;
        final long start;
        final long end;
        final JSONObject metadata;
        final JSONObject local;
        QueuedCapture(String entryId, String kind, File file, byte[] bytes, long start, long end,
                      JSONObject metadata, JSONObject local) {
            this.entryId = entryId;
            this.kind = kind;
            this.file = file;
            this.bytes = bytes;
            this.start = start;
            this.end = end;
            this.metadata = metadata;
            this.local = local;
        }
    }
}

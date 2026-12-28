package com.fieldnote.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.AtomicFile;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

@RunWith(AndroidJUnit4.class)
public final class AudioTranscriptionJobInstrumentedTest {
    @Test public void startupChecksForTranscriptsAndInterruptedModelLoadsBeforeScheduling() throws Exception {
        try (RecoveryContext app = new RecoveryContext()) {
            app.kick();
            assertEquals(0, app.schedulerQueries.get());
            assertTrue(app.queue.mkdir());
            File backup = new File(app.queue, "queued.json.bak");
            assertTrue(backup.createNewFile());
            app.kick();
            assertEquals(1, app.schedulerQueries.get());
            assertTrue(backup.delete());
            app.kick();
            assertEquals(1, app.schedulerQueries.get());
            assertTrue(app.getSharedPreferences("fieldnote-transcription", Context.MODE_PRIVATE)
                    .edit().putString("loading_large_model", SpeechModel.FULL.id).commit());
            app.kick();
            assertEquals(2, app.schedulerQueries.get());
        }
    }

    @Test public void startupReclaimsOnlyTheInterruptedTranscriptionInput() throws Exception {
        try (RecoveryContext app = new RecoveryContext()) {
            Path input = app.root.toPath().resolve("offline-transcription-input.m4a");
            Path untouched = app.root.toPath().resolve("recording.m4a");
            byte[] bytes = new byte[]{5, 6, 7};
            Files.write(input, bytes);
            Files.write(untouched, bytes);
            app.kick();
            assertFalse(Files.exists(input));
            assertArrayEquals(bytes, Files.readAllBytes(untouched));
            assertEquals(0, app.schedulerQueries.get());
            Files.createDirectory(input);
            app.kick();
            assertTrue(Files.isDirectory(input));
        }
    }

    @Test public void inaccessibleTranscriptionQueueNeedsARetry() throws Exception {
        try (RecoveryContext app = new RecoveryContext()) {
            assertTrue(app.queue.createNewFile());
            Method process = AudioTranscriptionJob.class.getDeclaredMethod("process", Context.class);
            process.setAccessible(true);
            assertTrue((Boolean) process.invoke(null, app));
            assertTrue(app.queue.isFile());
            app.kick();
            assertEquals(1, app.schedulerQueries.get());
        }
    }

    @Test public void smallCacheCleanupChecksQueuedClipsAndRecreatesOnlyTheBundledFiles() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModels.select(app, SpeechModel.SMALL);
            Path optional = Files.createDirectory(app.root.toPath().resolve(SpeechModel.LGRAPH.id));
            Path untouched = Files.createFile(optional.resolve("keep"));
            Path original = Files.write(app.root.toPath().resolve("my-recording.m4a"), new byte[]{4, 3, 2, 1});
            Path cache = Files.createDirectory(app.root.toPath().resolve(SpeechModel.SMALL.id));
            Path data = Files.createFile(Files.createDirectory(cache.resolve("am")).resolve("final.mdl"));
            File record = app.queueRecording("pending-small");
            byte[] queued = Files.readAllBytes(record.toPath());
            assertTrue(app.clearSmall().getMessage().contains("queued"));
            assertArrayEquals(queued, Files.readAllBytes(record.toPath()));
            assertTrue(Files.exists(data));
            Files.write(record.toPath(), new byte[]{'{'});
            assertTrue(app.clearSmall().getMessage().contains("queue"));
            assertTrue(Files.exists(data));
            Files.delete(record.toPath());
            assertNull(app.clearSmall());
            assertFalse(Files.exists(cache));
            assertFalse(Files.exists(cache.resolveSibling(SpeechModel.SMALL.id + ".pending")));
            assertTrue(Files.isRegularFile(untouched));
            assertTrue(SpeechModels.isReady(app, SpeechModel.SMALL));
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(app));
            assertEquals(cache, SpeechModels.directory(app, SpeechModel.SMALL).toPath());
            assertTrue(Files.size(data) > 0);
            assertArrayEquals(new byte[]{4, 3, 2, 1}, Files.readAllBytes(original));
        }
    }

    @Test public void removingAnOptionalModelPreservesSelectionsAndPendingTranscriptions() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.LGRAPH;
            Path installed = Files.createDirectory(app.root.toPath().resolve(model.id));
            Path data = Files.createFile(Files.createDirectory(installed.resolve("am")).resolve("final.mdl"));
            Path small = Files.createDirectory(app.root.toPath().resolve(SpeechModel.SMALL.id));
            Path source = Files.createFile(app.root.toPath().resolve("download.zip"));
            SpeechModels.select(app, model);
            assertTrue(app.remove(model).getMessage().contains("Select"));
            assertEquals(model, SpeechModels.selected(app));
            assertTrue(app.remove(SpeechModel.SMALL).getMessage().contains("bundled"));
            assertTrue(Files.isDirectory(small));
            File record = app.queueRecording("first");
            SpeechModels.select(app, SpeechModel.SMALL);
            Files.move(record.toPath(), new File(record + ".bak").toPath());
            assertTrue(app.remove(model).getMessage().contains("queued"));
            assertTrue(record.isFile());
            assertTrue(Files.isRegularFile(data));
            assertTrue(record.delete());
            File unrelated = app.queueRecording("second");
            assertNull(app.remove(model));
            assertFalse(Files.exists(installed));
            assertFalse(Files.exists(app.root.toPath().resolve(model.id + ".pending")));
            assertTrue(unrelated.isFile());
            assertTrue(Files.isRegularFile(source));
            assertTrue(Files.isDirectory(small));
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(app));
        }
    }

    @Test public void removalRequiresReadableMatchingQueueRecordsAndNoInterruptedLoad() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.FULL;
            Path installed = Files.createDirectory(app.root.toPath().resolve(model.id));
            Path data = Files.createFile(installed.resolve("preserve"));
            assertTrue(app.queue.createNewFile());
            assertTrue(app.remove(model).getMessage().contains("queue"));
            assertTrue(app.queue.delete());
            File record = app.queueRecording("other");
            Path misplaced = Files.move(record.toPath(), app.queue.toPath().resolve("other.json"));
            assertTrue(app.remove(model).getMessage().contains("queue"));
            Files.write(misplaced, new byte[]{'{'});
            assertTrue(app.remove(model).getMessage().contains("queue"));
            Files.delete(misplaced);
            assertTrue(app.getSharedPreferences("fieldnote-transcription", Context.MODE_PRIVATE)
                    .edit().putString("loading_large_model", model.id).commit());
            assertTrue(app.remove(model).getMessage().contains("load"));
            assertTrue(Files.isRegularFile(data));
        }
    }

    @Test public void insufficientRoomForSmallKeepsTheRecordingQueuedUntilSpaceReturns() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            ProjectStore store = new ProjectStore(app);
            Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                    "root:" + app.root.getName());
            Uri project = store.createWorkingProject(tree, "Space");
            File original = store.newPendingFile("audio");
            try (var spoken = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("spoken-aac-stereo.m4a")) {
                Files.copy(spoken, original.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            long at = System.currentTimeMillis();
            IOException deferred = assertThrows(IOException.class, () -> store.saveCapture(project, "space", "audio", original,
                    at, at + 6218, new JSONObject().put("source", "fixture"), "complete"));
            assertTrue(deferred.getMessage(), deferred.getMessage().contains("scheduler"));
            File[] records = app.queue.listFiles();
            assertEquals(1, records.length);
            Path path = records[0].toPath();
            byte[] queued = Files.readAllBytes(path);
            Method process = AudioTranscriptionJob.class.getDeclaredMethod("process", Context.class);
            process.setAccessible(true);
            Context full = new ContextWrapper(app) {
                @Override public Context getApplicationContext() { return this; }
                @Override public File getNoBackupFilesDir() { return new File(app.root, "unavailable-model-storage"); }
            };
            assertEquals(0, full.getNoBackupFilesDir().getUsableSpace());
            JSONObject item = store.readProject(project).getJSONArray("entries").getJSONObject(0).getJSONArray("media").getJSONObject(0);
            AtomicInteger reads = TestDocumentsProvider.monitorReads(store.mediaUri(project, item.getString("path")), 0);
            try {
                assertTrue("Retry after private storage becomes available", (Boolean) process.invoke(null, full));
                assertEquals("Do not copy the audio when the model cannot fit", 0, reads.get());
            } finally { TestDocumentsProvider.clearFailures(); }
            assertArrayEquals(queued, Files.readAllBytes(path));
            assertFalse(new File(app.root, "offline-transcription-input.m4a").exists());
            assertEquals("pending", store.readProject(project).getJSONArray("entries").getJSONObject(0)
                    .getJSONArray("media").getJSONObject(0).getJSONObject("transcript").getString("status"));
            assertFalse((Boolean) process.invoke(null, app));
            assertFalse(Files.exists(path));
            JSONObject result = store.readProject(project).getJSONArray("entries").getJSONObject(0)
                    .getJSONArray("media").getJSONObject(0).getJSONObject("transcript");
            assertEquals("complete", result.getString("status"));
            assertFalse(result.getString("text").isEmpty());
        }
    }

    @Test public void queuedAudioAndFinishedTextSurviveAProjectSwapInTheSameFolder() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            ProjectStore store = new ProjectStore(app);
            Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                    "root:" + app.root.getName());
            Uri project = store.createWorkingProject(tree, "Swap");
            File original = store.newPendingFile("audio");
            Files.write(original.toPath(), new byte[]{1, 2, 3});
            long at = System.currentTimeMillis();
            IOException error = assertThrows(IOException.class, () -> store.saveCapture(project, "entry", "audio", original,
                    at, at + 1000, new JSONObject().put("source", "fixture"), "complete"));
            assertTrue(error.getMessage(), error.getMessage().contains("scheduler"));
            Path path = app.queue.listFiles()[0].toPath();
            Path index = app.root.toPath().resolve("Swap/index.json");
            Path mirror = index.resolveSibling("index.pending.json");
            byte[] originalIndex = Files.readAllBytes(index);
            byte[] replacement = new JSONObject(new String(originalIndex, StandardCharsets.UTF_8))
                    .put("id", java.util.UUID.randomUUID().toString()).put("name", "Replacement")
                    .toString().getBytes(StandardCharsets.UTF_8);
            Files.write(index, replacement);
            Files.write(mirror, replacement);
            Method process = AudioTranscriptionJob.class.getDeclaredMethod("process", Context.class);
            process.setAccessible(true);
            byte[] queued = Files.readAllBytes(path);
            assertTrue((Boolean) process.invoke(null, app));
            assertArrayEquals(queued, Files.readAllBytes(path));
            JSONObject result = new JSONObject().put("status", "complete").put("text", "Only for the first project");
            byte[] ready = new JSONObject(new String(queued, StandardCharsets.UTF_8))
                    .put("result", result).toString().getBytes(StandardCharsets.UTF_8);
            Files.write(path, ready);
            assertTrue((Boolean) process.invoke(null, app));
            assertArrayEquals(ready, Files.readAllBytes(path));
            assertArrayEquals(replacement, Files.readAllBytes(index));
            assertArrayEquals(replacement, Files.readAllBytes(mirror));
            Files.write(index, originalIndex);
            Files.write(mirror, originalIndex);
            assertFalse((Boolean) process.invoke(null, app));
            assertFalse(Files.exists(path));
            JSONObject item = store.readProject(project).getJSONArray("entries").getJSONObject(0)
                    .getJSONArray("media").getJSONObject(0);
            assertEquals(result.toString(), item.getJSONObject("transcript").toString());
        }
    }

    @Test public void completedTranscriptCanPublishAfterItsModelIsRemoved() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            Path installed = Files.createDirectory(app.root.toPath().resolve(SpeechModel.LGRAPH.id));
            SpeechModels.select(app, SpeechModel.LGRAPH);
            ProjectStore store = new ProjectStore(app);
            Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                    "root:" + app.root.getName());
            Uri project = store.createWorkingProject(tree, "Reconnect");
            File original = store.newPendingFile("audio");
            Files.write(original.toPath(), new byte[]{1, 2, 3});
            long at = System.currentTimeMillis();
            IOException error = assertThrows(IOException.class, () -> store.saveCapture(project, "entry", "audio", original,
                    at, at + 1000, new JSONObject().put("source", "fixture"), "complete"));
            assertTrue(error.getMessage(), error.getMessage().contains("scheduler"));
            File[] records = app.queue.listFiles();
            assertEquals(1, records.length);
            Path path = records[0].toPath();
            JSONObject request = new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
            assertEquals(SpeechModel.LGRAPH.id, request.getString("modelId"));
            SpeechModels.select(app, SpeechModel.SMALL);
            for (String invalid : new String[]{"pending", "unknown", "complete"}) {
                request.put("result", new JSONObject().put("status", invalid));
                Files.write(path, request.toString().getBytes(StandardCharsets.UTF_8));
                assertTrue(app.remove(SpeechModel.LGRAPH).getMessage().contains("queue"));
                assertTrue(Files.isDirectory(installed));
            }
            JSONObject result = new JSONObject().put("status", "complete").put("text", "Ready for reconnection");
            request.put("result", result).put("resumeAtUs", 1).put("priorText", "unfinished");
            Files.write(path, request.toString().getBytes(StandardCharsets.UTF_8));
            IOException mixed = app.remove(SpeechModel.LGRAPH);
            assertNotNull("A result cannot also be an unfinished checkpoint", mixed);
            assertTrue(mixed.getMessage().contains("queue"));
            request.remove("resumeAtUs");
            request.remove("priorText");
            byte[] saved = request.toString().getBytes(StandardCharsets.UTF_8);
            Files.write(path, saved);
            assertNull(app.remove(SpeechModel.LGRAPH));
            assertFalse(Files.exists(installed));
            assertArrayEquals(saved, Files.readAllBytes(path));
            Method process = AudioTranscriptionJob.class.getDeclaredMethod("process", Context.class);
            process.setAccessible(true);
            assertFalse((Boolean) process.invoke(null, app));
            assertFalse(Files.exists(path));
            JSONObject item = store.readProject(project).getJSONArray("entries").getJSONObject(0)
                    .getJSONArray("media").getJSONObject(0);
            assertEquals(result.toString(), item.getJSONObject("transcript").toString());
        }
    }

    @Test public void removalRechecksNewCapturesBetweenQueueReads() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.LGRAPH;
            Path installed = Files.createDirectory(app.root.toPath().resolve(model.id));
            app.queueRecording("different-model");
            Object queue = jobField("QUEUE").get(null);
            AtomicBoolean checkedOutsideLock = new AtomicBoolean();
            Context interleaved = new ContextWrapper(app) {
                private int lookups;
                @Override public Context getApplicationContext() { return this; }
                @Override public File getFilesDir() {
                    if (++lookups == 2) {
                        checkedOutsideLock.set(!Thread.holdsLock(queue));
                        SpeechModels.select(app, model);
                        app.enqueue("during-removal");
                        SpeechModels.select(app, SpeechModel.SMALL);
                    }
                    return app.root;
                }
            };
            CompletableFuture<IOException> result = new CompletableFuture<>();
            AudioTranscriptionJob.removeUnusedModel(interleaved, model, result::complete);
            assertTrue(result.get(10, TimeUnit.SECONDS).getMessage().contains("queue changed"));
            assertTrue("Checking queue identity should not block captures", checkedOutsideLock.get());
            assertTrue(Files.isDirectory(installed));
            assertEquals(2, app.queue.listFiles().length);
            assertTrue(app.remove(model).getMessage().contains("queued"));
        }
    }

    @Test public void newRecordingsUseSmallWhileAPreviousLargeModelLoadAwaitsRecovery() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.FULL;
            org.junit.Assume.assumeTrue(SpeechModels.isSupported(app, model));
            Files.createDirectory(app.root.toPath().resolve(model.id));
            SpeechModels.select(app, model);
            assertEquals(model, SpeechModels.selected(app));
            SharedPreferences marker = app.getSharedPreferences("fieldnote-transcription", Context.MODE_PRIVATE);
            Context loading = new ContextWrapper(app) {
                @Override public File getNoBackupFilesDir() {
                    assertEquals(model.id, marker.getString("loading_large_model", null));
                    assertEquals(model, SpeechModels.selected(app));
                    app.enqueue("earlier");
                    return new File(app.root, "unavailable");
                }
            };
            Method load = AudioTranscriptionJob.class.getDeclaredMethod("loadEngine", Context.class, SpeechModel.class);
            load.setAccessible(true);
            assertTrue(assertThrows(InvocationTargetException.class, () -> load.invoke(null, loading, model))
                    .getCause() instanceof IOException);
            assertFalse(marker.contains("loading_large_model"));
            File[] queued = app.queue.listFiles();
            assertEquals(1, queued.length);
            File earlier = queued[0];
            byte[] first = Files.readAllBytes(earlier.toPath());
            assertEquals(model.id, new JSONObject(new String(first, StandardCharsets.UTF_8)).getString("modelId"));
            assertTrue(marker.edit().putString("loading_large_model", model.id).commit());
            app.enqueue("latest");
            File[] recent = app.queue.listFiles(file -> !file.equals(earlier));
            assertEquals(1, recent.length);
            JSONObject latest = new JSONObject(new String(Files.readAllBytes(recent[0].toPath()), StandardCharsets.UTF_8));
            assertEquals(SpeechModel.SMALL.id, latest.getString("modelId"));
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(app));
            assertTrue(marker.contains("loading_large_model"));
            assertArrayEquals(first, Files.readAllBytes(earlier.toPath()));
        }
    }

    @Test public void removalWaitsForTheTranscriberToCloseAndRechecksSelection() throws Exception {
        ExecutorService worker = drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.LGRAPH;
            Path installed = Files.createDirectory(app.root.toPath().resolve(model.id));
            CompletableFuture<Void> closeEngine = new CompletableFuture<>();
            CompletableFuture<IOException> result = new CompletableFuture<>();
            worker.execute(closeEngine::join);
            try {
                AudioTranscriptionJob.removeUnusedModel(app, model, result::complete);
                assertFalse(result.isDone());
                SpeechModels.select(app, model);
            } finally { closeEngine.complete(null); }
            assertTrue(result.get(10, TimeUnit.SECONDS).getMessage().contains("Select"));
            assertTrue(Files.isDirectory(installed));
        }
    }

    @Test public void cleanupOfDetachedModelDoesNotFollowLinksOrTouchTheSource() throws Exception {
        drainTranscriptionWorker();
        try (RecoveryContext app = new RecoveryContext()) {
            SpeechModel model = SpeechModel.LGRAPH;
            Path source = Files.createDirectory(app.root.toPath().resolve("extracted"));
            Path original = Files.createFile(source.resolve("original"));
            Path installed = Files.createDirectory(app.root.toPath().resolve(model.id));
            Files.createSymbolicLink(installed.resolve("link"), source);
            SpeechModels.stageRemoval(app, model);
            assertFalse(SpeechModels.isReady(app, model));
            assertTrue(Files.isDirectory(app.root.toPath().resolve(model.id + ".pending")));
            SpeechModels.clearStaging(app, model);
            assertTrue(Files.isRegularFile(original));
            assertFalse(Files.exists(app.root.toPath().resolve(model.id + ".pending")));
            Files.createSymbolicLink(installed, source);
            assertFalse(SpeechModels.isReady(app, model));
            assertTrue(app.remove(model).getMessage().contains("installed"));
            assertTrue(Files.isRegularFile(original));
        }
    }

    @Test public void matchingStopPreservesRetryUntilTheJobFinishMessageIsHandled() throws Exception {
        drainTranscriptionWorker();
        Method stop = AudioTranscriptionJob.class.getDeclaredMethod("stopRun", String.class);
        stop.setAccessible(true);
        Field finishing = jobField("finishingToken");
        Field retry = jobField("backingOff");
        synchronized (jobField("SCHEDULER").get(null)) {
            assertNull(jobField("active").get(null));
            assertNull(finishing.get(null));
            boolean previous = retry.getBoolean(null);
            try {
                finishing.set(null, "latest");
                retry.setBoolean(null, true);
                assertFalse((Boolean) stop.invoke(null, "earlier"));
                assertTrue((Boolean) stop.invoke(null, "latest"));
                retry.setBoolean(null, false);
                assertFalse((Boolean) stop.invoke(null, "latest"));
            } finally {
                finishing.set(null, null);
                retry.setBoolean(null, previous);
            }
        }
    }

    private static Field jobField(String name) throws ReflectiveOperationException {
        Field field = AudioTranscriptionJob.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static ExecutorService drainTranscriptionWorker() throws Exception {
        ExecutorService worker = (ExecutorService) jobField("WORKER").get(null);
        worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
        return worker;
    }

    private static final class RecoveryContext extends ContextWrapper implements AutoCloseable {
        final File root;
        final File queue;
        final AtomicInteger schedulerQueries = new AtomicInteger();
        final String preferences = "recovery-" + UUID.randomUUID();

        RecoveryContext() throws IOException {
            super(InstrumentationRegistry.getInstrumentation().getTargetContext());
            Path base = TestDocumentsProvider.rootDirectory(super.getApplicationContext()).toPath();
            root = Files.createTempDirectory(Files.createDirectories(base), "transcript-recovery-").toFile();
            queue = new File(root, "pending-transcripts");
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public File getFilesDir() { return root; }
        @Override public File getNoBackupFilesDir() { return root; }
        @Override public File getCacheDir() { return root; }
        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences(preferences, mode);
        }
        @Override public Object getSystemService(String name) {
            if (!Context.JOB_SCHEDULER_SERVICE.equals(name)) return super.getSystemService(name);
            schedulerQueries.incrementAndGet();
            return null;
        }

        void kick() throws Exception {
            ExecutorService worker = drainTranscriptionWorker();
            AudioTranscriptionJob.kick(this);
            worker.submit(() -> {}).get(10, TimeUnit.SECONDS);
        }

        void enqueue(String mediaId) {
            IOException error = assertThrows(IOException.class, () -> AudioTranscriptionJob.enqueue(
                    this, Uri.parse("content://test/tree/project"), "project", mediaId, "abcd"));
            assertTrue(error.getMessage().contains("scheduler"));
        }

        File queueRecording(String mediaId) {
            enqueue(mediaId);
            File[] files = queue.listFiles();
            assertEquals(1, files.length);
            return files[0];
        }

        IOException clearSmall() throws Exception {
            CompletableFuture<IOException> result = new CompletableFuture<>();
            AudioTranscriptionJob.clearSmallCache(this, result::complete);
            return result.get(10, TimeUnit.SECONDS);
        }

        IOException remove(SpeechModel model) throws Exception {
            CompletableFuture<IOException> result = new CompletableFuture<>();
            AudioTranscriptionJob.removeUnusedModel(this, model, result::complete);
            return result.get(10, TimeUnit.SECONDS);
        }

        @Override public void close() throws IOException {
            deleteSharedPreferences(preferences);
            try (Stream<Path> entries = Files.walk(root.toPath())) {
                for (Path file : (Iterable<Path>) entries.sorted(Comparator.reverseOrder())::iterator) Files.delete(file);
            }
        }
    }

    @Test public void legacyCheckpointKeepsTheBundledModel() throws Exception {
        verifyCheckpointModel(null, SpeechModel.SMALL);
    }

    @Test public void laterCheckpointKeepsTheRecordingModel() throws Exception {
        verifyCheckpointModel(SpeechModel.LGRAPH.id, SpeechModel.LGRAPH);
    }

    @Test public void abandonedLargeModelLoadQuarantinesTheModelBeforeAnotherAttempt() throws Exception {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File modelStorage = Files.createTempDirectory(target.getCacheDir().toPath(), "large-model-load-").toFile();
        String preferencePrefix = "model-test-" + UUID.randomUUID() + "-";
        Set<String> fixturePreferences = new HashSet<>();
        Context context = new ContextWrapper(target) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getNoBackupFilesDir() { return modelStorage; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                String fixture = preferencePrefix + name;
                fixturePreferences.add(fixture);
                return super.getSharedPreferences(fixture, mode);
            }
        };
        try {
            Method recover = AudioTranscriptionJob.class.getDeclaredMethod("recoverAbandonedModelLoad", Context.class);
            Method load = AudioTranscriptionJob.class.getDeclaredMethod("loadEngine", Context.class, SpeechModel.class);
            recover.setAccessible(true);
            load.setAccessible(true);

            SharedPreferences marker = context.getSharedPreferences("fieldnote-transcription", Context.MODE_PRIVATE);
            assertTrue(marker.edit().putString("loading_large_model", SpeechModel.FULL.id).commit());
            recover.invoke(null, context);
            assertTrue(SpeechModels.isQuarantined(context, SpeechModel.FULL));
            assertFalse(marker.contains("loading_large_model"));

            // Full is absent in this isolated directory. The interrupted-load error proves
            // the loader skips it before touching model files or trying native allocation.
            Throwable skipped = assertThrows(InvocationTargetException.class,
                    () -> load.invoke(null, context, SpeechModel.FULL)).getCause();
            assertTrue(skipped instanceof IOException);
            assertEquals("The previous load of this speech model was interrupted.", skipped.getMessage());

            Throwable unavailable = assertThrows(InvocationTargetException.class,
                    () -> load.invoke(null, context, SpeechModel.GIGASPEECH)).getCause();
            assertTrue(unavailable instanceof IOException);
            assertFalse(marker.contains("loading_large_model"));
            recover.invoke(null, context);
            assertFalse(SpeechModels.isQuarantined(context, SpeechModel.GIGASPEECH));
        } finally {
            for (String fixture : fixturePreferences) target.deleteSharedPreferences(fixture);
            assertTrue(modelStorage.delete());
        }
    }

    private static void verifyCheckpointModel(String originalModelId, SpeechModel expectedModel) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File file = File.createTempFile("transcription-checkpoint-", ".json", context.getCacheDir());
        try {
            JSONObject original = new JSONObject()
                    .put("projectUri", "content://example/recording-project")
                    .put("projectId", "project-1")
                    .put("mediaId", "audio-1")
                    .put("sha256", "abc")
                    .put("resumeAtUs", 10_000_000L)
                    .put("priorText", "The recording begins.");
            if (originalModelId != null) original.put("modelId", originalModelId);
            Files.write(file.toPath(), original.toString().getBytes(StandardCharsets.UTF_8));

            // Exercise the private queue path without scheduling a real transcription.
            Method read = AudioTranscriptionJob.class.getDeclaredMethod("read", File.class);
            Method checkpoint = AudioTranscriptionJob.class.getDeclaredMethod("checkpoint", File.class,
                    AudioTranscriptionJob.Request.class, long.class, String.class);
            read.setAccessible(true);
            checkpoint.setAccessible(true);
            Object request = read.invoke(null, file);
            String resumedText = "The recording begins. The recording continues.";
            checkpoint.invoke(null, file, request, 20_000_000L, resumedText);

            JSONObject updated = ProjectJson.parseObject(new String(new AtomicFile(file).readFully(),
                    StandardCharsets.UTF_8));
            assertEquals(expectedModel.id, updated.getString("modelId"));
            assertEquals(20_000_000L, updated.getLong("resumeAtUs"));
            assertEquals(resumedText, updated.getString("priorText"));
        } finally {
            new AtomicFile(file).delete();
        }
    }
}

package com.fieldnote.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** Transcribes durable audio off the capture and publication workers. */
public final class AudioTranscriptionJob extends JobService {
    static final String ACTION_TRANSCRIPT_UPDATED = "com.fieldnote.app.TRANSCRIPT_UPDATED";
    static final int JOB_ID = 0x464e5458;
    private static final String EXTRA_TOKEN = "token";
    private static final String LOADING_LARGE_MODEL = "loading_large_model";
    private static final int MAX_RECORD_BYTES = 6 * OfflineTranscriber.MAX_TRANSCRIPT_CHARS + 16 * 1024;
    private static final long PREFERRED_START_WINDOW_MS = 5_000L;
    private static final Object QUEUE = new Object();
    private static final Object SCHEDULER = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "Fieldnote-transcription");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private static Run active;
    private static volatile SpeechModel openingModel;
    private static String finishingToken;
    private static boolean backingOff;
    private static long generation;

    static void enqueue(Context context, Uri project, String projectId, String mediaId, String sha256)
            throws IOException {
        Context app = context.getApplicationContext();
        boolean newlyQueued;
        synchronized (QUEUE) {
            Request request = new Request(project, projectId, mediaId, sha256.toLowerCase(Locale.ROOT),
                    SpeechModels.selected(app));
            File path = recordPath(app, request);
            newlyQueued = !path.isFile() && !backup(path).isFile();
            if (newlyQueued) write(path, request);
            else {
                if (!request.sameIdentity(read(path))) throw new IOException("Transcription queue identity mismatch.");
            }
        }
        synchronized (SCHEDULER) {
            if (newlyQueued) generation++;
            // A recording in an inaccessible folder must not delay a new recording.
            if (active == null && finishingToken == null) schedule(app, newlyQueued && backingOff);
        }
    }

    static void removeUnusedModel(Context context, SpeechModel model, Consumer<IOException> complete) {
        if (model == SpeechModel.SMALL) {
            complete.accept(new IOException("Small is bundled with Fieldnote."));
            return;
        }
        scheduleCleanup(context, model, complete);
    }

    static void clearSmallCache(Context context, Consumer<IOException> complete) {
        scheduleCleanup(context, SpeechModel.SMALL, complete);
    }

    private static void scheduleCleanup(Context context, SpeechModel model, Consumer<IOException> complete) {
        Context app = context.getApplicationContext();
        synchronized (SCHEDULER) {
            if (active == null) {
                // Cancelled jobs may still hold native handles until the worker closes the engine.
                WORKER.execute(() -> {
                    IOException failure = null;
                    try { clearModelFiles(app, model); }
                    catch (IOException error) { failure = error; }
                    catch (RuntimeException error) { failure = new IOException("Could not access model storage.", error); }
                    complete.accept(failure);
                });
                return;
            }
        }
        complete.accept(new IOException("Wait for the current transcription to finish."));
    }

    private static void clearModelFiles(Context app, SpeechModel model) throws IOException {
        synchronized (model) {
            if (model.id.equals(modelLoadState(app).getString(LOADING_LARGE_MODEL, null))) {
                throw new IOException("Wait for recovery of the interrupted model load.");
            }
            SpeechModels.clearStaging(app, model);
            Set<File> checked = records(app);
            for (File path : checked) {
                Request request;
                try { request = readQueued(app, path); }
                catch (IOException invalid) {
                    throw new IOException("Could not check the transcription queue.", invalid);
                }
                if (request.model == model && request.result == null) {
                    throw new IOException("A queued transcription still uses this model.");
                }
            }
            synchronized (QUEUE) {
                // Only this worker updates existing records. Captures can add new ones between reads.
                if (!checked.equals(records(app))) throw new IOException("The transcription queue changed. Please try again.");
                if (model == SpeechModel.SMALL) SpeechModels.stageSmallCacheCleanup(app);
                else SpeechModels.stageRemoval(app, model);
            }
            try { SpeechModels.clearStaging(app, model); }
            catch (IOException | RuntimeException failure) {
                throw new IOException("Restart Fieldnote to retry freeing model storage.", failure);
            }
        }
    }

    /** Startup fallback for work left in private storage after process or system interruption. */
    static void kick(Context context) {
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            clearTranscriptInput(transcriptInput(app));
            try {
                if (!modelLoadState(app).contains(LOADING_LARGE_MODEL) && records(app).isEmpty()) return;
            } catch (IOException | SecurityException unavailable) {
                // An inaccessible queue still needs Android's retry and backoff.
            }
            synchronized (SCHEDULER) {
                if (active != null || finishingToken != null) return;
                try { schedule(app, false); }
                catch (IOException ignored) { /* The next capture or startup can retry the durable queue. */ }
            }
        });
    }

    private static void schedule(Context app, boolean replace) throws IOException {
        try {
            JobScheduler scheduler = app.getSystemService(JobScheduler.class);
            if (scheduler == null) throw new IOException("Android's job scheduler is unavailable.");
            if (!replace && scheduler.getPendingJob(JOB_ID) != null) return;
            PersistableBundle extras = new PersistableBundle();
            extras.putString(EXTRA_TOKEN, UUID.randomUUID().toString());
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(app, AudioTranscriptionJob.class))
                    .setPersisted(true).setExtras(extras).setMinimumLatency(0)
                    .setOverrideDeadline(PREFERRED_START_WINDOW_MS)
                    .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build();
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                throw new IOException("Android could not schedule transcription.");
            }
            backingOff = false;
        } catch (RuntimeException failure) {
            throw new IOException("Android could not schedule transcription.", failure);
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        synchronized (SCHEDULER) {
            if (active != null) active.work.cancel(true);
            active = new Run(params, generation);
            start(active);
        }
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return stopRun(params.getExtras().getString(EXTRA_TOKEN, ""));
    }

    private static boolean stopRun(String token) {
        synchronized (SCHEDULER) {
            if (active == null) return token.equals(finishingToken) && backingOff;
            if (!active.token.equals(token)) return false;
            active.work.cancel(true);
            active = null;
            backingOff = true;
            return true;
        }
    }

    private void start(Run run) {
        Context app = getApplicationContext();
        run.work = WORKER.submit(() -> {
            boolean retry = process(app);
            MAIN.post(() -> finish(run, retry));
        });
    }

    private void finish(Run run, boolean retry) {
        synchronized (SCHEDULER) {
            if (active != run) return;
            if (generation != run.generation) {
                run.generation = generation;
                start(run);
                return;
            }
            finishingToken = run.token;
            active = null;
            backingOff = retry;
            jobFinished(run.params, retry);
        }
        // JobService posts its finish message to the same looper. A recording may
        // have queued work between that message and the end of the finishing turn.
        MAIN.post(() -> {
            synchronized (SCHEDULER) {
                if (!run.token.equals(finishingToken)) return;
                finishingToken = null;
                if (active != null || generation == run.generation) return;
                try { schedule(getApplicationContext(), true); }
                catch (IOException ignored) { /* The durable request is available for startup recovery. */ }
            }
        });
    }

    private static File transcriptInput(Context app) {
        return new File(app.getCacheDir(), "offline-transcription-input.m4a");
    }

    private static void clearTranscriptInput(File input) {
        try {
            if (Files.isRegularFile(input.toPath(), LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(input.toPath());
        } catch (IOException | SecurityException failure) {
            Log.w("Fieldnote", "Could not remove the temporary transcription input.");
        }
    }

    private static boolean process(Context app) {
        // Recover before reading any queue entry. A different request using the same model
        // might otherwise reach native code before the request that killed the process.
        try { recoverAbandonedModelLoad(app); }
        catch (IOException | RuntimeException unavailable) { return true; }
        ProjectStore store = new ProjectStore(app);
        File original = transcriptInput(app);
        OfflineTranscriber engine = null;
        SpeechModel engineModel = null;
        boolean retry = false;
        try {
            for (File path : records(app)) {
                try {
                    checkInterrupted();
                    Request request = readQueued(app, path);
                    if (request.result == null) {
                        if (SpeechModels.isQuarantined(app, request.model)) {
                            request.result = result("failed", "");
                        } else {
                            if (!store.copyTranscriptInput(request, original)) {
                                remove(path);
                                broadcast(app, request.project);
                                continue;
                            }
                            try {
                                checkInterrupted();
                                if (engine == null || engineModel != request.model) {
                                    closeEngine(engine);
                                    engine = null;
                                    engine = loadEngine(app, request.model);
                                    engineModel = request.model;
                                }
                                String text = engine.transcribe(original, request.resumeAtUs, request.priorText,
                                        (nextTimeUs, recognized) -> checkpoint(path, request, nextTimeUs, recognized)).trim();
                                request.result = result(text.isEmpty() ? "no_speech" : "complete", text);
                            } catch (InterruptedIOException stopped) { return true; }
                            catch (CheckpointWriteFailure | SpeechModels.InsufficientSpace failure) { throw failure; }
                            catch (IOException | RuntimeException | LinkageError | OutOfMemoryError failed) {
                                request.result = result("failed", "");
                            } finally { clearTranscriptInput(original); }
                        }
                        checkInterrupted();
                        synchronized (QUEUE) { write(path, request); }
                    }
                    checkInterrupted();
                    store.saveTranscript(request, request.result);
                    broadcast(app, request.project);
                    remove(path);
                } catch (InterruptedIOException paused) { return true; }
                catch (IOException | JSONException | RuntimeException failure) {
                    // Other recordings can finish while this request waits for storage.
                    clearTranscriptInput(original);
                    retry = true;
                }
            }
            return retry;
        } catch (IOException | SecurityException unavailable) {
            return true;
        } finally {
            clearTranscriptInput(original);
            closeEngine(engine);
        }
    }

    private static void closeEngine(OfflineTranscriber engine) {
        if (engine == null) return;
        try { engine.close(); }
        catch (RuntimeException | LinkageError ignored) { /* The recorded result was already handled. */ }
    }

    private static SharedPreferences modelLoadState(Context app) {
        return app.getSharedPreferences("fieldnote-transcription", Context.MODE_PRIVATE);
    }

    static boolean awaitingRecovery(Context app, SpeechModel model) {
        return model.isLarge() && model.id.equals(modelLoadState(app).getString(LOADING_LARGE_MODEL, null))
                && openingModel != model;
    }

    private static void recoverAbandonedModelLoad(Context app) throws IOException {
        SharedPreferences state = modelLoadState(app);
        String loading = state.getString(LOADING_LARGE_MODEL, null);
        if (loading == null) return;
        SpeechModel model = SpeechModel.fromId(loading);
        if (model != null && model.isLarge()) SpeechModels.quarantine(app, model);
        if (!state.edit().remove(LOADING_LARGE_MODEL).commit()) {
            throw new IOException("The interrupted speech model load could not be cleared.");
        }
    }

    private static OfflineTranscriber loadEngine(Context app, SpeechModel model) throws IOException {
        if (!model.isLarge()) return new OfflineTranscriber(app, model);
        if (awaitingRecovery(app, model) || SpeechModels.isQuarantined(app, model)) {
            throw new IOException("The previous load of this speech model was interrupted.");
        }
        openingModel = model;
        try { return loadLargeEngine(app, model); }
        finally { openingModel = null; }
    }

    private static OfflineTranscriber loadLargeEngine(Context app, SpeechModel model) throws IOException {
        SharedPreferences state = modelLoadState(app);
        // Native allocation can kill the whole process without running Java catch blocks.
        if (!state.edit().putString(LOADING_LARGE_MODEL, model.id).commit()) {
            throw new CheckpointWriteFailure(new IOException("The speech model load could not be recorded."));
        }
        OfflineTranscriber loaded = null;
        try {
            loaded = new OfflineTranscriber(app, model);
            return loaded;
        } finally {
            // Clear durably even when Android requested a cooperative job stop.
            boolean interrupted = Thread.interrupted();
            try {
                if (!state.edit().remove(LOADING_LARGE_MODEL).commit()) {
                    closeEngine(loaded);
                    throw new CheckpointWriteFailure(new IOException("The speech model load could not be cleared."));
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /** One atomic record ties the next unprocessed sample to its exact recognized prefix. */
    private static void checkpoint(File path, Request request, long nextTimeUs, String recognized) throws IOException {
        checkInterrupted();
        if (nextTimeUs <= request.resumeAtUs || recognized.length() > OfflineTranscriber.MAX_TRANSCRIPT_CHARS) {
            throw new IOException("Transcription reported invalid progress.");
        }
        request.resumeAtUs = nextTimeUs;
        request.priorText = recognized;
        try {
            synchronized (QUEUE) { write(path, request); }
        } catch (IOException failure) { throw new CheckpointWriteFailure(failure); }
    }

    private static JSONObject result(String status, String text) throws JSONException {
        JSONObject result = new JSONObject().put("status", status);
        if ("complete".equals(status)) result.put("text", text);
        return result;
    }

    private static void broadcast(Context app, Uri project) {
        CaptureUpdates.broadcast(app, new Intent(ACTION_TRANSCRIPT_UPDATED).putExtra("projectUri", project.toString()));
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Android paused transcription.");
    }

    private static File directory(Context app) { return new File(app.getFilesDir(), "pending-transcripts"); }

    private static File recordPath(Context app, Request request) {
        String key = request.project + "\n" + request.projectId + "\n" + request.mediaId + "\n" + request.sha256;
        UUID id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        return new File(directory(app), id + ".json");
    }

    private static File backup(File path) { return new File(path.getPath() + ".bak"); }

    private static Set<File> records(Context app) throws IOException {
        synchronized (QUEUE) {
            File dir = directory(app);
            File[] paths = dir.listFiles((ignored, name) -> name.endsWith(".json") || name.endsWith(".json.bak"));
            Set<File> records = new LinkedHashSet<>();
            if (paths == null) {
                if (Files.notExists(dir.toPath())) return records;
                throw new IOException("The transcription queue cannot be read.");
            }
            for (File path : paths) {
                String name = path.getName();
                records.add(name.endsWith(".bak") ? new File(dir, name.substring(0, name.length() - 4)) : path);
            }
            return records;
        }
    }

    private static Request readQueued(Context app, File path) throws IOException {
        Request request = read(path);
        if (!path.equals(recordPath(app, request))) throw new IOException("Unexpected transcription record identity.");
        return request;
    }

    private static Request read(File path) throws IOException {
        byte[] bytes;
        synchronized (QUEUE) {
            if (path.length() > MAX_RECORD_BYTES || backup(path).length() > MAX_RECORD_BYTES) {
                throw new IOException("Transcription queue record exceeds its size limit.");
            }
            bytes = new AtomicFile(path).readFully();
        }
        try {
            JSONObject json = ProjectJson.parseObject(bytes);
            // Work queued before the picker used Small, including any saved prefix.
            SpeechModel model = json.has("modelId")
                    ? SpeechModel.fromId(json.getString("modelId")) : SpeechModel.SMALL;
            if (model == null) throw new IOException("Transcription queue model is unknown.");
            Request request = new Request(Uri.parse(json.getString("projectUri")), json.getString("projectId"),
                    json.getString("mediaId"), json.getString("sha256"), model);
            boolean checkpoint = json.has("resumeAtUs") || json.has("priorText");
            if (json.has("result")) {
                if (checkpoint) throw new IOException("Transcription queue record has both a result and a checkpoint.");
                request.result = json.getJSONObject("result");
                EntryAnnotations.validateTranscriptStatus(request.result, false);
            } else if (checkpoint) {
                request.resumeAtUs = json.getLong("resumeAtUs");
                request.priorText = json.getString("priorText");
                if (request.resumeAtUs <= 0 || request.priorText.length() > OfflineTranscriber.MAX_TRANSCRIPT_CHARS) {
                    throw new IOException("Transcription checkpoint is invalid.");
                }
            }
            return request;
        } catch (JSONException invalid) { throw new IOException("Transcription queue record is invalid.", invalid); }
    }

    private static void write(File path, Request request) throws IOException {
        File parent = path.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Transcription queue is unavailable.");
        byte[] encoded;
        try {
            JSONObject record = new JSONObject().put("projectUri", request.project.toString())
                    .put("projectId", request.projectId).put("mediaId", request.mediaId).put("sha256", request.sha256)
                    .put("modelId", request.model.id);
            if (request.result != null) record.put("result", request.result);
            else if (request.resumeAtUs > 0) record.put("resumeAtUs", request.resumeAtUs).put("priorText", request.priorText);
            encoded = ProjectJson.encode(record.toString());
        } catch (JSONException invalid) { throw new IOException("Transcription queue record could not be created.", invalid); }
        if (encoded.length > MAX_RECORD_BYTES) throw new IOException("Transcription queue record exceeds its size limit.");
        AtomicFile atomic = new AtomicFile(path);
        FileOutputStream output = atomic.startWrite();
        try {
            output.write(encoded);
            output.getFD().sync();
        } catch (IOException failure) {
            atomic.failWrite(output);
            throw failure;
        }
        atomic.finishWrite(output);
        if (!Arrays.equals(encoded, atomic.readFully())) throw new IOException("Transcription queue record could not be verified.");
    }

    private static void remove(File path) throws IOException {
        synchronized (QUEUE) {
            new AtomicFile(path).delete();
            if (path.exists() || backup(path).exists()) throw new IOException("Completed transcription record could not be removed.");
        }
    }

    static final class Request {
        final Uri project;
        final String projectId, mediaId, sha256;
        private final SpeechModel model;
        private JSONObject result;
        private long resumeAtUs;
        private String priorText = "";

        private Request(Uri project, String projectId, String mediaId, String sha256, SpeechModel model) {
            this.project = project;
            this.projectId = projectId;
            this.mediaId = mediaId;
            this.sha256 = sha256;
            this.model = model;
        }

        void checkInputSpace(Context app, long bytes) throws IOException {
            if (app.getCacheDir().getUsableSpace() < bytes)
                throw new IOException("The recording needs more temporary space for transcription.");
            if (model == SpeechModel.SMALL) SpeechModels.checkSmallSpace(app, bytes);
        }

        private boolean sameIdentity(Request other) {
            return project.equals(other.project) && projectId.equals(other.projectId)
                    && mediaId.equals(other.mediaId) && sha256.equals(other.sha256);
        }
    }

    private static final class CheckpointWriteFailure extends IOException {
        private CheckpointWriteFailure(IOException cause) { super("Transcription checkpoint could not be saved.", cause); }
    }

    private static final class Run {
        final JobParameters params;
        final String token;
        long generation;
        Future<?> work;

        private Run(JobParameters params, long generation) {
            this.params = params;
            this.generation = generation;
            token = params.getExtras().getString(EXTRA_TOKEN, "");
        }
    }
}

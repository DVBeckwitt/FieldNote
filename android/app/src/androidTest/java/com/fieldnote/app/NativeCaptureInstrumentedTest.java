package com.fieldnote.app;

import static org.junit.Assert.*;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.util.Log;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.VideoView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/** Real emulator encoders/camera/foreground-service evidence; not an acoustic or physical-camera test. */
@RunWith(AndroidJUnit4.class)
public final class NativeCaptureInstrumentedTest {
    private Instrumentation instrumentation;
    private Context context;
    private ProjectStore store;
    private File fixtureRoot;
    private Uri projectUri;
    private SharedPreferences bookmarks;
    private SharedPreferences preferences;
    private Map<String, ?> priorBookmarks;
    private Map<String, ?> priorPreferences;
    private ActivityScenario<MainActivity> notebook;
    private String ownedEntryId;
    private String cameraStatus = "Inline camera not started";
    private TouchPath recordTouch;

    @Before public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        assertFalse("Test must not take over an existing recording", RecordingService.isBusy());
        bookmarks = context.getSharedPreferences("fieldnote-folders", Context.MODE_PRIVATE);
        preferences = context.getSharedPreferences("fieldnote", Context.MODE_PRIVATE);
        RecordingShortcuts.recordIntent(context); // Keep launcher authentication stable across fixture restores.
        priorBookmarks = bookmarks.getAll();
        priorPreferences = preferences.getAll();
        assertTrue(preferences.edit().remove("dark_mode").remove("metadata_enabled").commit());
        CaptureTestPermissions.grant(instrumentation, Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION);
        TestDocumentsProvider.clearFailures();
        File base = TestDocumentsProvider.rootDirectory(context);
        assertTrue(base.isDirectory() || base.mkdirs());
        fixtureRoot = new File(base, "native-capture-" + UUID.randomUUID());
        assertTrue(fixtureRoot.mkdir());
        Uri fixtureTree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName());
        store = new ProjectStore(context);
        projectUri = store.createWorkingProject(fixtureTree, "Native capture integration");
        store.setCurrentProject(projectUri);
    }

    @After public void tearDown() throws Exception {
        // A failed overlap assertion must release its provider latch before waiting for workers.
        TestDocumentsProvider.clearFailures();
        // Stop only this test's recording, while its visible test activity still exists.
        RecordingService.Snapshot owned = RecordingService.snapshot();
        if (projectUri != null && projectUri.equals(owned.projectUri) && RecordingService.isBusy()) {
            if (RecordingService.isRecording())
                instrumentation.runOnMainSync(() -> RecordingService.stop(context));
            await("owned recording finishes during cleanup", 15_000, () -> !RecordingService.isBusy());
        }
        stopInlineCamera();
        await("background publication finishes before owned fixture cleanup", 30_000,
                () -> !ProjectPublisher.snapshot().running);
        try {
            if (notebook != null) notebook.close();
        } finally {
            instrumentation.waitForIdleSync();
            if (projectUri != null) deleteOwnPendingCaptures();
            if (bookmarks != null) restore(bookmarks, priorBookmarks);
            if (preferences != null) restore(preferences, priorPreferences);
            if (fixtureRoot != null) deleteFixture(fixtureRoot);
            TestDocumentsProvider.clearFailures();
        }
        // Runtime grants are deliberately left on this isolated debug installation:
        // revocation can kill its in-process runner before subsequent tests complete.
    }

    @Test public void lockedAudioContinuesThroughPhotoAndProducesLinkedOriginalFiles() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertCapturePageOnly();
        AtomicInteger idleFill = new AtomicInteger();
        onNotebook(activity -> {
            idleFill.set(recordFillPixel(activity.findViewById(R.id.record_button)));
            beginRecordTouch(activity);
            assertTrue("The record control responds visually as soon as it is pressed",
                    activity.findViewById(R.id.record_button).isPressed());
            GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
            assertEquals("Pressing the microphone reveals the activation zones", View.VISIBLE, guide.getVisibility());
            assertTrue(guide.isShown());
            assertTrue(guide.isActive());
            assertEquals(0f, guide.getApproachProgress(), .01f);
            assertFalse("The initial press reserves time for a standalone media gesture", RecordingService.isBusy());
        });
        await("microphone starts", 15_000, () -> recordingState(RecordingService.State.RECORDING));
        await("recording changes the microphone fill color", 5_000, () -> {
            AtomicBoolean changed = new AtomicBoolean();
            onNotebook(activity -> changed.set(
                    recordFillPixel(activity.findViewById(R.id.record_button)) != idleFill.get()));
            return changed.get();
        });
        await("pressed recording control contracts visibly", 2_000, () -> {
            AtomicBoolean contracted = new AtomicBoolean();
            onNotebook(activity -> contracted.set(activity.findViewById(R.id.record_button).getScaleX() < .99f));
            return contracted.get();
        });
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        assertEquals(projectUri, started.projectUri);
        assertNotNull(ownedEntryId);
        assertTrue(started.startedAt > 0);
        saveScreenshot("recording-held-center.png");
        onNotebook(activity -> {
            View control = activity.findViewById(R.id.record_button);
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, -56);
            assertEquals("The microphone follows the vertical approach without horizontal drift", 0f, control.getTranslationX(), 1f);
            assertEquals("The microphone follows the finger from its fixed origin", -56 * recordTouch.density, control.getTranslationY(), 1f);
            assertEquals("The held microphone shrinks for directional gestures", .84f, control.getScaleX(), .02f);
            assertGuideCenter(activity, recordTouch.originX, recordTouch.originY);
            GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
            assertTrue("Activation zones remain visible while approaching a target", guide.isShown());
            assertEquals(RecordingGesture.Direction.UP, guide.getApproachDirection());
            assertEquals("Halfway to the 112 dp activation boundary reports half progress",
                    .5f, guide.getApproachProgress(), .02f);
            assertFalse("Approaching the lock zone must not activate it early", RecordingService.snapshot().locked);
        });
        saveScreenshot("gesture-approach.png");
        onNotebook(activity -> {
            View control = activity.findViewById(R.id.record_button);
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 0);
            assertEquals("Retreating keeps the microphone at its fixed center", 0f, control.getTranslationY(), 1f);
            assertEquals(0f, control.getTranslationX(), 1f);
            assertGuideCenter(activity, recordTouch.originX, recordTouch.originY);
            assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
            assertFalse("Retreating before activation keeps the recording unlocked", RecordingService.snapshot().locked);
            GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
            assertTrue(guide.isShown());
            assertEquals("Retreating to the origin clears approach progress", 0f, guide.getApproachProgress(), .01f);
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, -96);
            assertFalse("Moving past the old target still waits for the farther activation boundary", RecordingService.snapshot().locked);
            assertEquals(RecordingGesture.Direction.NONE, ((RecordingGesture) readField(activity, "gesture")).getDirection());
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, -140);
            assertEquals("Crossing the lock target follows the finger vertically", -140 * recordTouch.density, control.getTranslationY(), 1f);
            assertEquals("Crossing the lock target has no horizontal drift", 0f, control.getTranslationX(), 1f);
            assertGuideCenter(activity, recordTouch.originX, recordTouch.originY);
            assertEquals(RecordingGesture.Direction.UP, guide.getApproachDirection());
            assertEquals("The guide reaches the lock target while its origin stays put", 1f, guide.getApproachProgress(), .01f);
            assertEquals(RecordingGesture.Direction.UP, ((RecordingGesture) readField(activity, "gesture")).getDirection());
            recordTouch.send(MotionEvent.ACTION_UP, 0, -140);
        });
        await("upward gesture locks audio after finger release", 5_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().locked);
        await("released locked control returns to its resting size", 2_000, () -> {
            AtomicBoolean released = new AtomicBoolean();
            onNotebook(activity -> {
                View record = activity.findViewById(R.id.record_button);
                GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
                released.set(!record.isPressed() && Math.abs(record.getScaleX() - 1f) < .01f
                        && Math.abs(record.getTranslationX()) < 1f && Math.abs(record.getTranslationY()) < 1f
                        && guide.getVisibility() == View.GONE && !guide.isActive());
            });
            return released.get();
        });
        assertEquals("Lock must preserve recording start", started.startedAt, RecordingService.snapshot().startedAt);

        openCameraFromCapture(-120);
        assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
        assertEquals(started.startedAt, RecordingService.snapshot().startedAt);
        await("original JPEG commits to the selected project folder", 20_000,
                () -> findMedia(store.readProject(projectUri), "photo") != null);
        RecordingService.Snapshot afterPhoto = RecordingService.snapshot();
        assertEquals("Taking a picture must not stop narration", RecordingService.State.RECORDING, afterPhoto.state);
        assertTrue("A photo gesture preserves an explicit upward lock after release", afterPhoto.locked);
        assertEquals(ownedEntryId, afterPhoto.entryId);
        assertEquals("Taking a picture must not restart narration", started.startedAt, afterPhoto.startedAt);
        saveScreenshot("camera-recording.png");
        JSONObject photoBeforeAudioSave = findMedia(store.readProject(projectUri), "photo");
        String originalPhotoTime = photoBeforeAudioSave.getString("startedAt");
        String originalPhotoPath = photoBeforeAudioSave.getString("path");
        assertTrue("Photo must occur within the ongoing recording",
                Instant.parse(originalPhotoTime).toEpochMilli() >= started.startedAt);

        awaitNotebookReady();
        quickRecordGesture(0, 0);
        await("audio finalizes and commits", 20_000, () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 1, 0);
        await("saved audio returns the microphone to its idle fill", 5_000, () -> {
            AtomicBoolean restored = new AtomicBoolean();
            onNotebook(activity -> restored.set(
                    recordFillPixel(activity.findViewById(R.id.record_button)) == idleFill.get()));
            return restored.get();
        });
        JSONObject index = store.readProject(projectUri);
        JSONArray entries = index.getJSONArray("entries");
        assertEquals("The photograph and narration belong to one entry", 1, entries.length());
        JSONObject entry = entries.getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(2, entry.getJSONArray("media").length());
        JSONObject photo = findMedia(index, "photo");
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(photo);
        assertNotNull(audio);
        assertEquals("Audio finalization cannot alter photo capture time", originalPhotoTime, photo.getString("startedAt"));
        assertEquals(originalPhotoPath, photo.getString("path"));
        assertNotEquals(photo.getString("path"), audio.getString("path"));
        assertNotEquals("Each original retains its actual capture start", photo.getString("startedAt"), audio.getString("startedAt"));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") > 0);
        assertTrue(Instant.parse(audio.getString("endedAt")).isAfter(Instant.parse(audio.getString("startedAt"))));
        assertRealJpeg(store.mediaUri(projectUri, photo.getString("path")));
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        awaitNotebookReady();
        assertCapturePageOnly();
        awaitNotebookResumed();
        saveScreenshot("native-dark.png");
        openAllNotesFromRecent();
        await("all notes displays the saved linked entry", 10_000, () -> {
            AtomicBoolean rendered = new AtomicBoolean();
            onNotebook(activity -> {
                View entriesView = activity.findViewById(R.id.entry_list);
                rendered.set(entriesView != null && entriesView.isShown()
                        && containsText(entriesView, "Audio ") && containsText(entriesView, " + Photo"));
            });
            return rendered.get();
        });
        saveScreenshot("native-all-notes.png");
        openEntryFromAllNotes(" + Photo");
        assertLinkedPhotoAndAudioViewer(photo);
    }

    @Test public void standaloneVideoProducesDecodableVideoAndEmbeddedAudio() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertCapturePageOnly();
        openCameraFromCapture(120);
        awaitInlineVideoRecording();
        assertFalse("Standalone video must not start a competing narration recorder", RecordingService.isRecording());
        List<String> updates = new ArrayList<>();
        onNotebook(activity -> {
            TextView status = activity.findViewById(InlineCamera.STATUS_ID);
            updates.add(status.getText().toString());
            status.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updates.add(s.toString()); }
                @Override public void afterTextChanged(Editable editable) {}
            });
        });
        SystemClock.sleep(3200); // A bounded real clip, long enough to verify inline playback and pause.
        saveScreenshot("video-recording.png");
        onNotebook(activity -> assertTrue(activity.findViewById(InlineCamera.STOP_VIDEO_ID).performClick()));
        await("original MP4 commits to the project", 20_000,
                () -> findMedia(store.readProject(projectUri), "video") != null);
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        assertEquals(1, index.getJSONArray("entries").getJSONObject(0).getJSONArray("media").length());
        JSONObject video = findMedia(index, "video");
        assertNotNull(video);
        assertTrue(video.getString("path").endsWith(".mp4"));
        assertTrue(video.getLong("durationMs") > 0);
        assertTrue(Instant.parse(video.getString("endedAt")).isAfter(Instant.parse(video.getString("startedAt"))));
        Uri original = store.mediaUri(projectUri, video.getString("path"));
        assertEncodedVideo(original);
        assertEncodedAudio(original);
        assertTrue("The elapsed time should advance while filming " + updates, updates.size() >= 3);
        for (int i = 1; i < updates.size(); i++)
            assertNotEquals("Video timer rewrote the same status " + updates, updates.get(i - 1), updates.get(i));
        assertTrue("The camera keeps the microphone status visible",
                updates.stream().filter(text -> text.contains("mic audio")).distinct().count() >= 2);
        awaitNotebookReady();
        assertCapturePageOnly();
        openAllNotesFromRecent();
        openEntryFromAllNotes("Video");
        assertInlineVideoViewer();
        verifyVideoRecovery(original);
    }

    private void verifyVideoRecovery(Uri source) throws Exception {
        File video = store.newPendingFile("video");
        File journal = new File(video.getPath() + ".json");
        String owner = store.knownProjectId(projectUri);
        try {
            store.beginCapture(projectUri, "recovered-video", "video", video, System.currentTimeMillis(),
                    new JSONObject().put("timeSource", "capture_request_wall_clock"));
            try (InputStream input = context.getContentResolver().openInputStream(source)) {
                Files.copy(input, video.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            assertTrue(store.reviewUnsavedCaptures(projectUri, owner).cameras().isEmpty());
            store.releaseStoppedCapture(video);
            InterruptedCamera reviewed = store.reviewUnsavedCaptures(projectUri, owner).cameras().get(0);
            assertTrue(reviewed.durationMs() > 0);
            Files.write(video.toPath(), new byte[]{0}, java.nio.file.StandardOpenOption.APPEND);
            assertThrows(IOException.class, () -> store.recoverInterruptedCamera(reviewed));
            try (java.io.RandomAccessFile changed = new java.io.RandomAccessFile(video, "rw")) {
                changed.setLength(reviewed.original().bytes);
            }
            store.recoverInterruptedCamera(reviewed);
            await("recovered video reaches its original project", 20_000,
                    () -> !video.exists() && !journal.exists() && !ProjectPublisher.snapshot().running);
            JSONObject saved = readEntry("recovered-video").getJSONArray("media").getJSONObject(0);
            assertEquals("interrupted", saved.getString("status"));
            assertEquals(reviewed.durationMs(), saved.getLong("durationMs"));
            assertEquals(reviewed.original().hex, mediaDigest(saved));
        } finally {
            store.releaseStoppedCapture(video);
            Files.deleteIfExists(video.toPath());
            Files.deleteIfExists(journal.toPath());
        }
    }

    @Test public void photoMetadataReadsStayOffTheGestureThread() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        AtomicReference<InlineCamera> camera = new AtomicReference<>();
        CountDownLatch queried = new CountDownLatch(1);
        AtomicReference<Thread> collector = new AtomicReference<>();
        try {
            onNotebook(activity -> {
                Context observed = new ContextWrapper(activity) {
                    @Override public Context getApplicationContext() { return this; }
                    @Override public Intent registerReceiver(BroadcastReceiver receiver, android.content.IntentFilter filter) {
                        if (receiver == null && filter.hasAction(Intent.ACTION_BATTERY_CHANGED)) {
                            collector.set(Thread.currentThread());
                            queried.countDown();
                        }
                        return super.registerReceiver(receiver, filter);
                    }
                };
                camera.set(new InlineCamera(observed, new android.widget.FrameLayout(observed), new InlineCamera.Listener() {
                    @Override public void onStateChanged(boolean busy, boolean recording) {}
                    @Override public void onSaved() {}
                    @Override public void onError(String message) {}
                }));
                camera.get().takePhoto(projectUri, UUID.randomUUID().toString());
            });
            assertTrue("Photo preparation must collect enabled metadata", queried.await(5, TimeUnit.SECONDS));
            assertNotSame("System metadata queries must stay off the gesture thread",
                    android.os.Looper.getMainLooper().getThread(), collector.get());
        } finally {
            InlineCamera isolated = camera.get();
            if (isolated != null) {
                onNotebook(activity -> isolated.close());
                assertTrue("Camera staging worker must close",
                        ((ExecutorService) readField(isolated, "io")).awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void queuedLeftPhotosRemainLinkedWhenFingerIsReleasedImmediately() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held microphone starts before taking a photo", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1600);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        assertFalse(started.locked);
        final long[] elapsedAtRelease = new long[1];
        AtomicReference<Object> firstJob = new AtomicReference<>();
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, -120, 0);
            InlineCamera camera = (InlineCamera) readField(activity, "inlineCamera");
            assertTrue("First shutter request starts a real inline camera job", camera.isBusy());
            firstJob.set(readField(camera, "current"));
            assertNotNull(firstJob.get());
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 0);
            GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
            assertEquals("Returning to center clears capture approach progress", 0f, guide.getApproachProgress(), .01f);
            preferences.edit().putBoolean("metadata_enabled", false).apply();
            recordTouch.send(MotionEvent.ACTION_MOVE, -120, 0);
            preferences.edit().putBoolean("metadata_enabled", true).apply();
            assertHeldNarration(started);
            elapsedAtRelease[0] = RecordingService.snapshot().elapsedMs();
            // Release immediately after the second accepted shutter request, while the first job is still busy.
            recordTouch.send(MotionEvent.ACTION_UP, -120, 0);
        });
        await("release ends narration but both accepted photos still commit", 30_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "photo").length() == 2 && inlineCameraIdle());
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(3, entry.getJSONArray("media").length());
        JSONArray photos = mediaOfKind(index, "photo");
        assertEquals(2, photos.length());
        assertEquals(1, mediaOfKind(index, "audio").length());
        JSONObject firstPhoto = photos.getJSONObject(0);
        JSONObject secondPhoto = photos.getJSONObject(1);
        assertNotEquals("Each accepted shutter creates a distinct JPEG original",
                firstPhoto.getString("path"), secondPhoto.getString("path"));
        assertTrue(Instant.parse(secondPhoto.getString("startedAt")).isAfter(Instant.parse(firstPhoto.getString("startedAt"))));
        assertRealJpeg(store.mediaUri(projectUri, firstPhoto.getString("path")));
        assertRealJpeg(store.mediaUri(projectUri, secondPhoto.getString("path")));
        assertEquals("A queued photo cannot gain optional metadata after a later opt-in", "disabled",
                secondPhoto.getJSONObject("metadata").getJSONObject("optionalMetadata").getString("status"));
        byte[] retained = (byte[]) readField(firstJob.get(), "jpeg");
        assertEquals("A completed job must release the full JPEG even while delayed callbacks still reference it",
                0, retained == null ? 0 : retained.length);
        assertNull("The finished camera job must release its preview", readField(firstJob.get(), "surfaceTexture"));
        assertNull(readField(firstJob.get(), "characteristics"));
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(audio);
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        long captureDuration = audio.getLong("durationMs");
        assertTrue("All audio up to finger release is retained", captureDuration >= elapsedAtRelease[0]);
        assertTrue("Audio ends at release without waiting for queued camera work",
                captureDuration <= elapsedAtRelease[0] + 500);
        assertTrue("The accepted second photo completes after the released audio has ended",
                Instant.parse(secondPhoto.getString("startedAt")).isAfter(Instant.parse(audio.getString("endedAt"))));
        Uri narration = store.mediaUri(projectUri, audio.getString("path"));
        assertEncodedAudio(narration);
        long encoded = encodedDuration(narration);
        String durations = "; encoded=" + encoded + "ms, held=" + elapsedAtRelease[0] + "ms, capture=" + captureDuration + "ms";
        assertTrue("Encoded audio retains the held span, allowing encoder startup tolerance" + durations, encoded >= elapsedAtRelease[0] - 500);
        assertTrue("Encoded audio excludes the later photo queue wait, allowing frame padding" + durations, encoded <= elapsedAtRelease[0] + 500);
        ProjectStore reopened = new ProjectStore(context);
        assertEquals(projectUri, reopened.currentProject());
        JSONObject preserved = reopened.readProject(projectUri).getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, preserved.getString("id"));
        assertEquals(3, preserved.getJSONArray("media").length());
        JSONArray reopenedPhotos = mediaOfKind(reopened.readProject(projectUri), "photo");
        assertEquals(firstPhoto.getString("path"), reopenedPhotos.getJSONObject(0).getString("path"));
        assertEquals(secondPhoto.getString("path"), reopenedPhotos.getJSONObject(1).getString("path"));
        assertFalse(RecordingService.isBusy());
    }

    @Test public void unfinishedProjectNameSurvivesRecreationUntilCancelled() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String draft = "Transect 4 – west approach";
        onNotebook(activity -> {
            assertTrue(activity.findViewById(R.id.new_project_button).performClick());
            AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
            EditText name = dialog.findViewById(R.id.project_name_input);
            name.setText(draft);
            name.setSelection(9, 10);
        });
        notebook.recreate();
        awaitNotebookReady();
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
            assertNotNull("An unfinished project name must remain available after rotation", dialog);
            assertTrue(dialog.isShowing());
            EditText name = dialog.findViewById(R.id.project_name_input);
            assertEquals(draft, name.getText().toString());
            assertEquals(9, name.getSelectionStart());
            assertEquals(10, name.getSelectionEnd());
            activity.onNewIntent(RecordingShortcuts.recordIntent(context));
            assertEquals(0, readField(activity, "quickMode"));
            dialog.cancel();
        });
        notebook.recreate();
        awaitNotebookReady();
        onNotebook(activity -> assertNull("Cancel discards the name", readField(activity, "projectNameDialog")));
        assertEquals(projectUri, store.currentProject());
        assertFalse(RecordingService.isBusy());
    }

    @Test public void choosingAFolderDuringRefreshKeepsTheProjectName() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String draft = "Winter transect";
        onNotebook(activity -> {
            activity.findViewById(R.id.new_project_button).performClick();
            AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
            ((EditText) dialog.findViewById(R.id.project_name_input)).setText(draft);
        });
        recreateWithPendingCapture(null, () -> onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            assertTrue("An unavailable folder picker must keep the name editable", dialog.isShowing());
            assertEquals(draft, ((EditText) dialog.findViewById(R.id.project_name_input)).getText().toString());
        }));
        onNotebook(activity -> ((AlertDialog) readField(activity, "projectNameDialog")).cancel());
    }

    @Test public void cancellingTheFolderPickerReturnsToTheProjectName() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String draft = "Dune 7 – east";
        Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_OPEN_DOCUMENT_TREE.equals(intent.getAction())) return null;
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        instrumentation.addMonitor(monitor);
        try {
            onNotebook(activity -> activity.findViewById(R.id.new_project_button).performClick());
            instrumentation.waitForIdleSync();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
                EditText name = dialog.findViewById(R.id.project_name_input);
                name.setText(draft);
                name.setSelection(3, 6);
                assertTrue(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick());
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            });
            instrumentation.waitForIdleSync();
            assertEquals(1, monitor.getHits());
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "projectNameDialog");
                assertNotNull("A cancelled folder choice keeps the unsaved name", dialog);
                assertTrue(dialog.isShowing());
                EditText name = dialog.findViewById(R.id.project_name_input);
                assertEquals(draft, name.getText().toString());
                assertEquals(3, name.getSelectionStart());
                assertEquals(6, name.getSelectionEnd());
                dialog.cancel();
            });
        } finally { instrumentation.removeMonitor(monitor); }
        assertEquals(projectUri, store.currentProject());
    }

    @Test public void headerCreatesAndSelectsProjectUsingDefaultFolder() throws Exception {
        Uri folder = DocumentsContract.buildTreeDocumentUri(projectUri.getAuthority(),
                DocumentsContract.getTreeDocumentId(projectUri));
        store.setDefaultFolder(folder);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> {
            View action = activity.findViewById(R.id.new_project_button);
            View selector = activity.findViewById(R.id.project_title);
            assertTrue(action.isShown());
            assertSame("Creation is reachable in the project header", selector.getParent(), action.getParent());
            assertTrue(action.performClick());
        });

        String name = "Quick project";
        Bundle input = new Bundle();
        input.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name);
        AccessibilityServiceInfo info = instrumentation.getUiAutomation().getServiceInfo();
        int previousFlags = info.flags;
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        instrumentation.getUiAutomation().setServiceInfo(info);
        try {
            await("the create dialog accepts a name directly", 5_000, () -> performDialogAction(
                    context.getPackageName() + ":id/project_name_input", AccessibilityNodeInfo.ACTION_SET_TEXT, input));
            onNotebook(activity -> {
                activity.onNewIntent(RecordingShortcuts.recordIntent(context));
                assertEquals("Naming a new project cannot arm a delayed recording", 0, readField(activity, "quickMode"));
            });
            await("the create button uses the default folder", 5_000, () -> performDialogAction(
                    "android:id/button1", AccessibilityNodeInfo.ACTION_CLICK, null));
        } finally {
            info.flags = previousFlags;
            instrumentation.getUiAutomation().setServiceInfo(info);
        }
        await("the new project is selected in the header", 10_000, () -> {
            AtomicBoolean selected = new AtomicBoolean();
            onNotebook(activity -> {
                TextView title = activity.findViewById(R.id.project_title);
                selected.set(title.getText().toString().startsWith(name));
            });
            return selected.get();
        });
        Uri created = store.currentProject();
        assertNotNull(created);
        assertNotEquals(projectUri, created);
        assertEquals(DocumentsContract.getTreeDocumentId(folder), DocumentsContract.getTreeDocumentId(created));
        assertTrue(store.isWorkingProject(created));
        assertFalse(store.isArchive(created));
        assertEquals(0, projectArchives().length);
        assertEquals(name, store.readProject(created).getString("name"));
        assertCapturePageOnly();
    }

    @Test public void finishPromptCannotCloseOrRepairAReplacementNotebook() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject original = store.readProject(projectUri);
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.finish_project_button).performClick()));
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json");
        File pending = new File(directory, "index.pending.json");
        JSONObject replacement = original.put("id", UUID.randomUUID().toString()).put("name", "Other notebook");
        byte[] base = replacement.toString().getBytes(StandardCharsets.UTF_8);
        byte[] newer = replacement.put("revision", replacement.getLong("revision") + 1).put("name", "Keep my changes")
                .toString().getBytes(StandardCharsets.UTF_8);
        Files.write(index.toPath(), base);
        Files.write(pending.toPath(), newer);
        onNotebook(activity -> {
            List<?> prompts = (List<?>) readField(activity, "prompts");
            assertEquals(1, prompts.size());
            AlertDialog prompt = (AlertDialog) prompts.get(0);
            assertTrue(prompt.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
        });
        await("finish reports that the project changed", 10_000, () -> {
            AtomicBoolean finished = new AtomicBoolean();
            onNotebook(activity -> {
                List<?> prompts = (List<?>) readField(activity, "prompts");
                finished.set(!((Boolean) readField(activity, "projectOperation")) && prompts.size() == 1);
            });
            return finished.get();
        });
        assertEquals(projectUri, store.currentProject());
        assertArrayEquals(base, Files.readAllBytes(index.toPath()));
        assertArrayEquals(newer, Files.readAllBytes(pending.toPath()));
        onNotebook(activity -> {
            AlertDialog prompt = (AlertDialog) ((List<?>) readField(activity, "prompts")).get(0);
            assertTrue(containsText(prompt.getWindow().getDecorView(), "different project"));
        });
    }

    @Test public void headerFinishClosesAndReopensTheSameFolderWithoutCreatingAnArchive() throws Exception {
        String text = "Keep this note in its project folder";
        store.saveText(projectUri, UUID.randomUUID().toString(), text, new JSONObject(), new JSONArray());
        Uri parent = DocumentsContract.buildTreeDocumentUri(projectUri.getAuthority(),
                DocumentsContract.getTreeDocumentId(projectUri));
        store.setDefaultFolder(parent);
        Uri sibling = store.createWorkingProject(parent, "Native capture integration");
        assertNotEquals(projectUri, sibling);
        store.setCurrentProject(projectUri);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertEquals(0, projectArchives().length);
        onNotebook(activity -> {
            View action = activity.findViewById(R.id.finish_project_button);
            assertTrue(action.isShown());
            assertTrue(action.performClick());
        });
        assertEquals("Opening the confirmation keeps the project open", projectUri, store.currentProject());
        assertEquals(0, projectArchives().length);

        AccessibilityServiceInfo info = instrumentation.getUiAutomation().getServiceInfo();
        int previousFlags = info.flags;
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        instrumentation.getUiAutomation().setServiceInfo(info);
        try {
            await("the finish dialog accepts confirmation", 5_000, () -> performDialogAction(
                    "android:id/button1", AccessibilityNodeInfo.ACTION_CLICK, null));
            await("the project closes and its Finish action disappears", 15_000, () -> {
                AtomicBoolean closed = new AtomicBoolean();
                onNotebook(activity -> {
                    TextView title = activity.findViewById(R.id.project_title);
                    closed.set(title.getText().toString().startsWith("Choose project")
                            && !activity.findViewById(R.id.finish_project_button).isShown());
                });
                return closed.get();
            });
            assertNull(store.currentProject());
            assertTrue(store.isWorkingProject(projectUri));
            assertTrue(store.projects().contains(projectUri));
            assertEquals(0, projectArchives().length);
            await("the project finished dialog can be dismissed", 5_000, () -> performDialogAction(
                    "android:id/button1", AccessibilityNodeInfo.ACTION_CLICK, null));
            onNotebook(activity -> assertTrue(activity.findViewById(R.id.project_title).performClick()));
            await("the finished folder can be reopened from Projects", 5_000,
                    () -> chooseFinishedProject("Native capture integration\n"
                            + DocumentsContract.getDocumentId(projectUri).replace(':', '/')));
        } finally {
            info.flags = previousFlags;
            instrumentation.getUiAutomation().setServiceInfo(info);
        }
        awaitNotebookReady();
        Uri reopened = store.currentProject();
        assertTrue(store.isWorkingProject(reopened));
        assertEquals(projectUri, reopened);
        awaitRecentTitle(text);
        longPressRecent();
        String changed = "Edit after reopening";
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText(changed);
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        await("the reopened folder accepts a note edit", 15_000,
                () -> changed.equals(store.readProject(reopened).getJSONArray("entries").getJSONObject(0).optString("text")));
        assertEquals(0, projectArchives().length);
    }

    private boolean chooseFinishedProject(String name) {
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        try {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(name);
            try {
                for (AccessibilityNodeInfo node : nodes) {
                    if (node.isVisibleToUser() && name.equals(String.valueOf(node.getText()))
                            && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                return false;
            } finally { for (AccessibilityNodeInfo node : nodes) node.recycle(); }
        } finally { root.recycle(); }
    }

    private File[] projectArchives() {
        File[] archives = fixtureRoot.listFiles((directory, name) -> name.endsWith(".zip"));
        assertNotNull(archives);
        return archives;
    }

    private boolean performDialogAction(String viewId, int action, Bundle arguments) {
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        try {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(viewId);
            try {
                for (AccessibilityNodeInfo node : nodes) {
                    if (node.isVisibleToUser() && node.performAction(action, arguments)) return true;
                }
                return false;
            } finally { for (AccessibilityNodeInfo node : nodes) node.recycle(); }
        } finally { root.recycle(); }
    }

    @Test public void projectPickerSurvivesTheFocusHandoffAfterAConfirmation() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        try {
            onNotebook(activity -> {
                io.set((ExecutorService) readField(activity, "io"));
                activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
            });
            awaitRecordWindowFocus(false);
            onNotebook(activity -> assertTrue(activity.findViewById(R.id.project_title).performClick()));
            io.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
            instrumentation.waitForIdleSync();
            onNotebook(activity -> assertTrue("Do not place a dialog behind another window",
                    ((List<?>) readField(activity, "prompts")).isEmpty()));
        } finally {
            onNotebook(activity -> activity.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE));
        }
        await("the requested project picker opens once the window is ready", 5_000, () -> {
            AtomicBoolean open = new AtomicBoolean();
            onNotebook(activity -> {
                List<?> prompts = (List<?>) readField(activity, "prompts");
                open.set(prompts.size() == 1 && ((AlertDialog) prompts.get(0)).getListView() != null);
            });
            return open.get();
        });
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        awaitRecordWindowFocus(true);
        assertEquals(projectUri, store.currentProject());
    }

    @Test public void delayedProjectPickerCannotReappearAfterOpeningSettings() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        onNotebook(activity -> io.set((ExecutorService) readField(activity, "io")));
        var blocked = io.get().submit(() -> release.await(10, TimeUnit.SECONDS));
        try {
            onNotebook(activity -> {
                assertTrue(activity.findViewById(R.id.project_title).performClick());
                assertTrue(activity.findViewById(R.id.settings_button).performClick());
            });
            awaitRecordWindowFocus(false);
        } finally { release.countDown(); }
        assertTrue(blocked.get(5, TimeUnit.SECONDS));
        io.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
        onSettingsDialog(AlertDialog::dismiss);
        awaitRecordWindowFocus(true);
        instrumentation.waitForIdleSync();
        onNotebook(activity -> assertTrue("Changing screens supersedes a pending picker",
                ((List<?>) readField(activity, "prompts")).isEmpty()));
        openAndClosePicker(io.get(), false);
    }

    @Test public void delayedProjectPickerCannotCoverAStandaloneVideo() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        onNotebook(activity -> io.set((ExecutorService) readField(activity, "io")));
        CountDownLatch release = new CountDownLatch(1);
        var barrier = io.get().submit(() -> release.await(20, TimeUnit.SECONDS));
        try {
            onNotebook(activity -> {
                assertTrue(activity.findViewById(R.id.project_title).performClick());
                assertTrue(activity.findViewById(R.id.record_button).performAccessibilityAction(R.id.mic_video_action, null));
            });
            awaitInlineVideoRecording();
        } finally { release.countDown(); }
        assertTrue(barrier.get(5, TimeUnit.SECONDS));
        io.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
        AtomicBoolean covered = new AtomicBoolean();
        onNotebook(activity -> {
            covered.set(!((List<?>) readField(activity, "prompts")).isEmpty());
            assertTrue(activity.findViewById(InlineCamera.STOP_VIDEO_ID).performClick());
        });
        await("standalone video capture closes", 20_000, this::inlineCameraIdle);
        assertFalse("The picker would obscure the video stop button", covered.get());
    }

    @Test public void unreadableBookmarksDoNotStrandTheProjectPicker() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        String initial = bookmarks.getString("projects", null);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        try {
            assertTrue(bookmarks.edit().putInt("projects", 42).commit());
            onNotebook(activity -> {
                io.set((ExecutorService) readField(activity, "io"));
                assertTrue(activity.findViewById(R.id.project_title).performClick());
            });
            io.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
            onNotebook(activity -> assertNull("Picker must finish even after a failed load", readField(activity, "projectListLoad")));
            assertEquals(42, bookmarks.getInt("projects", 0));
        } finally { assertTrue(bookmarks.edit().putString("projects", initial).commit()); }
        openAndClosePicker(io.get(), false);
    }

    @Test public void repeatedProjectPickerTapsOpenOneListAndBackReturnsToTheNotebook() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        if (benchmark) {
            Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "root:" + fixtureRoot.getName());
            for (int i = 0; i < 8; i++) {
                Uri project = store.createWorkingProject(tree, "Large notebook " + i);
                seedNotes(project, 1000, true);
                store.readProject(project);
            }
            store.setCurrentProject(projectUri);
        }
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        onNotebook(activity -> io.set((ExecutorService) readField(activity, "io")));
        io.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
        if (benchmark) {
            JSONArray samples = new JSONArray();
            for (int i = 0; i < 7; i++) samples.put(openAndClosePicker(io.get(), false));
            reportTiming("projectListNs", samples);
        }
        openAndClosePicker(io.get(), true);
        assertEquals(projectUri, store.currentProject());
    }

    private long openAndClosePicker(ExecutorService io, boolean repeat) throws Exception {
        AtomicReference<Long> start = new AtomicReference<>();
        onNotebook(activity -> {
            View selector = activity.findViewById(R.id.project_title);
            start.set(System.nanoTime());
            assertTrue(selector.performClick());
            if (repeat) assertTrue(selector.performClick());
        });
        long elapsed = io.submit(System::nanoTime).get(15, TimeUnit.SECONDS) - start.get();
        instrumentation.waitForIdleSync();
        await("the picker holds focus", 5_000, () -> !notebookFocused());
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        await("one Back returns to the notebook", 5_000, this::notebookFocused);
        return elapsed;
    }

    private boolean notebookFocused() {
        AtomicBoolean focused = new AtomicBoolean();
        onNotebook(activity -> focused.set(activity.hasWindowFocus()));
        return focused.get();
    }

    @Test public void headerFilesButtonOffersWorkingFolderWithoutReplacingRecord() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertCapturePageOnly();
        AtomicReference<Intent> launched = new AtomicReference<>();
        Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                launched.set(new Intent(intent));
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        instrumentation.addMonitor(monitor);
        try {
            openFilesDialog();
            onFilesDialog(dialog -> assertTrue(dialog.findViewById(R.id.open_project_folder).isEnabled()));
            saveScreenshot("project-file-choices.png");
            onFilesDialog(dialog -> assertTrue(dialog.findViewById(R.id.open_project_folder).performClick()));
            Intent folder = externalViewIntent(launched.get());
            Uri tree = DocumentsContract.buildTreeDocumentUri(projectUri.getAuthority(), DocumentsContract.getTreeDocumentId(projectUri));
            Uri directory = DocumentsContract.buildDocumentUriUsingTree(projectUri, DocumentsContract.getTreeDocumentId(projectUri));
            assertEquals(Intent.ACTION_VIEW, folder.getAction());
            assertEquals(DocumentsContract.Document.MIME_TYPE_DIR, folder.getType());
            assertEquals("The chosen storage folder opens, not a new folder picker", directory, folder.getData());
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                    folder.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            assertNotNull(folder.getClipData());
            assertEquals(tree, folder.getClipData().getItemAt(0).getUri());
            awaitRecordWindowFocus(true);
            assertCapturePageOnly();
            assertEquals("File choices do not create another in-app page", Stage.RESUMED, notebookStage());
            assertFalse(RecordingService.isBusy());
            assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
            assertEquals(0, projectArchives().length);
        } finally { instrumentation.removeMonitor(monitor); }
    }

    private static Intent externalViewIntent(Intent launched) {
        assertNotNull("The file choice dispatches an external application intent", launched);
        if (!Intent.ACTION_CHOOSER.equals(launched.getAction())) return launched;
        Intent target = launched.getParcelableExtra(Intent.EXTRA_INTENT);
        assertNotNull(target);
        return target;
    }

    @Test public void horizontalSwipesOutsideMicrophoneStayOnRecordWithoutStartingCapture() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertCapturePageOnly();
        openAllNotesFromRecent();
        assertEquals("An empty recent card still opens the complete empty list", 0,
                store.readProject(projectUri).getJSONArray("entries").length());
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.close_notes).performClick()));
        awaitNotebookReady();
        assertCapturePageOnly();
        swipePage(-1);
        assertCapturePageOnly();
        swipePage(1);
        awaitNotebookReady();
        assertCapturePageOnly();
        assertFalse("Horizontal swipes cannot navigate to a hidden Files page or start capture", RecordingService.isBusy());
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void recentCardSwipeFindsOlderNotesAndRestoresNavigationAfterRecreation() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String olderText = "Older apparatus note\nCalibration completed before the experiment.";
        quickRecordGesture(0, 120);
        awaitNoteDialog();
        saveNote(null, olderText);
        String olderId = awaitTextEntry(olderText).getString("id");
        awaitRecentTitle("Older apparatus note");
        String newerText = "Newer apparatus note\nThe second observation is ready for review.";
        quickRecordGesture(0, 120);
        awaitNoteDialog();
        saveNote(null, newerText);
        awaitRecentTitle("Newer apparatus note");
        assertEquals(2, store.readProject(projectUri).getJSONArray("entries").length());
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertEquals("A normal tap continues to open only the latest note", newerText,
                    ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
        swipeRecentCard(24, MotionEvent.ACTION_UP);
        instrumentation.waitForIdleSync();
        assertRecentGestureStayedOnRecord();
        swipeRecentCard(-80, MotionEvent.ACTION_CANCEL);
        instrumentation.waitForIdleSync();
        assertRecentGestureStayedOnRecord();
        openAllNotesFromRecent();
        onNotebook(activity -> {
            View entries = activity.findViewById(R.id.entry_list);
            assertTrue("The full list includes notes older than the recent card", containsText(entries, "Older apparatus note"));
            assertTrue(containsText(entries, "Newer apparatus note"));
        });
        openEntryFromAllNotes("Older apparatus note");
        onEntryViewer(viewer -> {
            assertEquals(olderText, ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertEquals(olderId, ((JSONObject) readField(viewer, "entry")).optString("id"));
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
        notebook.recreate();
        awaitAllNotesVisible();
        onNotebook(activity -> {
            assertTrue(containsText(activity.findViewById(R.id.entry_list), "Older apparatus note"));
            assertTrue(containsText(activity.findViewById(R.id.entry_list), "Newer apparatus note"));
        });
        saveScreenshot("all-notes.png");
        onNotebook(activity -> {
            TextView back = activity.findViewById(R.id.close_notes);
            assertTrue(back.getText().toString().contains("Back to Record"));
            assertTrue(back.performClick());
        });
        awaitNotebookReady();
        assertCapturePageOnly();
        awaitRecentTitle("Newer apparatus note");
        openAllNotesFromRecent();
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        awaitNotebookReady();
        assertCapturePageOnly();
        assertEquals("System Back closes the list without leaving the app", Stage.RESUMED, notebookStage());
        assertFalse(RecordingService.isBusy());
        assertEquals(2, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void openingNotesDuringHeldNarrationCannotStealItsRelease() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held narration records before another control attempts to open notes", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            View recent = activity.findViewById(R.id.recent_note_card);
            View record = activity.findViewById(R.id.record_button);
            View sheet = activity.findViewById(R.id.notes_sheet);
            assertTrue("The accessibility action is handled while its opening is guarded",
                    recent.performAccessibilityAction(R.id.show_all_notes, null));
            assertEquals("An accessibility action cannot cover the held microphone", View.GONE, sheet.getVisibility());
            assertTrue(record.isEnabled());
            assertHeldNarration(started);
            // Dispatch the independent card stream directly, as split touch does, without
            // replacing the original page/record touch stream or its pending finger release.
            TouchPath independentCardTouch = new TouchPath(recent);
            independentCardTouch.send(MotionEvent.ACTION_DOWN, 0, 0);
            independentCardTouch.send(MotionEvent.ACTION_MOVE, 0, -80);
            assertEquals("A second finger cannot start a notes-panel drag during a microphone hold",
                    View.GONE, sheet.getVisibility());
            assertTrue("The original microphone must remain able to receive its release", record.isEnabled());
            independentCardTouch.send(MotionEvent.ACTION_UP, 0, -80);
            assertHeldNarration(started);
        });
        long afterAttempts = RecordingService.snapshot().elapsedMs();
        await("narration advances after both rejected notes-opening attempts", 3_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= afterAttempts + 250);
        onNotebook(activity -> {
            assertEquals(View.GONE, activity.findViewById(R.id.notes_sheet).getVisibility());
            assertTrue(activity.findViewById(R.id.record_button).isEnabled());
            assertHeldNarration(started);
            recordTouch.send(MotionEvent.ACTION_UP, 0, 0);
        });
        await("the original finger release saves narration normally", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals("Both rejected attempts preserve one original recording", 1, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(audio);
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= afterAttempts + 250);
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        awaitNotebookReady();
        assertCapturePageOnly();
    }

    @Test public void filesButtonTapDuringHeldNarrationCannotStealItsRelease() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> {
            View root = (View) readField(activity, "root");
            View mic = activity.findViewById(R.id.record_button);
            int[] origin = new int[2], button = new int[2];
            root.getLocationOnScreen(origin);
            mic.getLocationOnScreen(button);
            recordTouch = new TouchPath(root, button[0] - origin[0] + mic.getWidth() / 2f,
                    button[1] - origin[1] + mic.getHeight() / 2f);
            recordTouch.send(MotionEvent.ACTION_DOWN, 0, 0);
        });
        await("held narration starts before the second-finger Files tap", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 900);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.tapSecondPointer(activity.findViewById(R.id.files_button)));
        // A separate main-thread turn lets the native Button dispatch its posted click.
        onNotebook(activity -> {
            assertTrue("A second finger cannot hide the microphone holding the active touch",
                    activity.findViewById(R.id.record_button).isShown());
            assertTrue(activity.findViewById(R.id.record_button).isEnabled());
            assertNull("A second finger cannot open a dialog over the held microphone", readField(activity, "filesDialog"));
            assertHeldNarration(started);
            recordTouch.send(MotionEvent.ACTION_UP, 0, 0);
        });
        await("the original release still finalizes exactly one audio file", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject audio = findMedia(store.readProject(projectUri), "audio");
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
    }

    @Test public void originalMicFingerReleaseEndsRecordingWhileSecondFingerRemains() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> {
            beginRootRecordTouch(activity);
            recordTouch.sendPointers(MotionEvent.ACTION_DOWN, new int[]{7}, new float[]{0}, new float[]{0});
        });
        await("original microphone finger starts narration", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 900);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            // Both pointers belong to the same mic View, unlike a split header-button tap.
            recordTouch.sendPointers(MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    new int[]{7, 9}, new float[]{0, 24}, new float[]{0, 0});
            assertHeldNarration(started);
            // Pointer indices are not identity: keep the owner at home while the
            // other finger becomes index zero and crosses both camera regions.
            for (float secondaryX : new float[]{-160, 160}) {
                recordTouch.sendPointers(MotionEvent.ACTION_MOVE,
                        new int[]{9, 7}, new float[]{secondaryX, 0}, new float[]{0, 0});
                assertEquals("Only the original finger can select a media gesture", RecordingGesture.Direction.NONE,
                        ((RecordingGesture) readField(activity, "gesture")).getDirection());
                assertHeldNarration(started);
            }
            recordTouch.sendPointers(MotionEvent.ACTION_POINTER_UP,
                    new int[]{9, 7}, new float[]{160, 0}, new float[]{0, 0});
            assertTrue("Lifting the non-owner finger leaves the original hold active",
                    (Boolean) readField(activity, "touching"));
            assertHeldNarration(started);
            recordTouch.sendPointers(MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                    new int[]{7, 9}, new float[]{0, 24}, new float[]{0, 0});
            recordTouch.sendPointers(MotionEvent.ACTION_POINTER_UP,
                    new int[]{7, 9}, new float[]{0, 24}, new float[]{0, 0});
            assertFalse("Lifting the original microphone finger ends its hold even while another finger stays down",
                    (Boolean) readField(activity, "touching"));
            recordTouch.sendPointers(MotionEvent.ACTION_MOVE, new int[]{9}, new float[]{-160}, new float[]{0});
            recordTouch.sendPointers(MotionEvent.ACTION_UP, new int[]{9}, new float[]{-160}, new float[]{0});
        });
        await("original release publishes narration without a second-finger camera action", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject index = store.readProject(projectUri);
        assertEquals(0, mediaOfKind(index, "photo").length());
        assertEquals(0, mediaOfKind(index, "video").length());
        JSONObject audio = findMedia(index, "audio");
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
    }

    @Test public void settingsButtonTapDuringHeldNarrationCannotStealItsRelease() throws Exception {
        File older = olderRecording();
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitOlderSaveStatus();
        onNotebook(activity -> {
            beginRootRecordTouch(activity);
            recordTouch.send(MotionEvent.ACTION_DOWN, 0, 0);
        });
        await("held narration starts before a second-finger Settings tap", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 900);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.tapSecondPointer(activity.findViewById(R.id.settings_button)));
        onNotebook(activity -> recordTouch.tapSecondPointer(activity.findViewById(R.id.record_status)));
        onNotebook(activity -> {
            assertNull("Settings cannot take window focus from a microphone hold", readField(activity, "settingsDialog"));
            assertTrue(older.isFile());
            assertHeldNarration(started);
            recordTouch.send(MotionEvent.ACTION_UP, 0, 0);
        });
        await("the held finger still ends its original audio file", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject audio = findMedia(store.readProject(projectUri), "audio");
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
    }

    private void beginRootRecordTouch(MainActivity activity) {
        View root = (View) readField(activity, "root");
        View mic = activity.findViewById(R.id.record_button);
        int[] origin = new int[2], button = new int[2];
        root.getLocationOnScreen(origin);
        mic.getLocationOnScreen(button);
        recordTouch = new TouchPath(root, button[0] - origin[0] + mic.getWidth() / 2f,
                button[1] - origin[1] + mic.getHeight() / 2f);
    }

    @Test public void viewerResolvesClipsTogetherAndIsolatesAMissingOriginal() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        File directory = new File(fixtureRoot, "Native capture integration/media");
        File source = new File(fixtureRoot, "speech.m4a");
        try (InputStream input = instrumentation.getContext().getAssets().open("spoken-aac-stereo.m4a")) {
            Files.copy(input, source.toPath());
        }
        ProjectStore.Digest digest = ProjectStore.digest(Files.newInputStream(source.toPath()));
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var previous = files.readCopy(projectUri);
        JSONObject index = ProjectJson.copyObject(previous.index);
        JSONArray media = new JSONArray();
        int missing = 5;
        for (int i = 0; i < 16; i++) {
            String name = "clip-" + i + ".m4a";
            if (i != missing) Files.copy(source.toPath(), new File(directory, name).toPath());
            Instant start = Instant.ofEpochSecond(1_700_000_000L + i * 6);
            media.put(new JSONObject().put("id", "clip-" + i).put("kind", "audio").put("filename", name)
                    .put("path", "media/" + name).put("bytes", digest.bytes).put("sha256", digest.hex)
                    .put("startedAt", start.toString()).put("endedAt", start.plusSeconds(6).toString()).put("durationMs", 6000)
                    .put("status", "complete").put("metadata", new JSONObject()));
        }
        media.getJSONObject(0).getJSONObject("metadata").put("encodedDurationMs", 5000);
        media.getJSONObject(1).getJSONObject("metadata").put("encodedDurationMs", "999999");
        media.getJSONObject(2).getJSONObject("metadata").put("encodedDurationMs", 6218);
        if (benchmark) for (int i = 0; i < 240; i++)
            assertTrue(new File(directory, "other-" + i + ".bin").createNewFile());
        index.getJSONArray("entries").put(new JSONObject().put("id", "clips").put("title", "Observations")
                .put("createdAt", media.getJSONObject(0).getString("startedAt")).put("media", media));
        index.put("revision", index.getLong("revision") + 1);
        files.writeIndex(projectUri, previous, files.prepare(index));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        AtomicInteger listings = TestDocumentsProvider.monitorMediaListings(projectUri, 0);
        long start = SystemClock.elapsedRealtime();
        openRecentEntry();
        awaitViewerLoads();
        if (benchmark) {
            Bundle result = new Bundle();
            result.putLong("clipOpenMs", SystemClock.elapsedRealtime() - start);
            result.putInt("mediaListings", listings.get());
            instrumentation.sendStatus(0, result);
        }
        onEntryViewer(viewer -> {
            for (int i = 0; i < 3; i++) {
                SeekBar seek = mediaCard(viewer, "clip-" + i).findViewById(EntryViewer.AUDIO_SEEK_ID);
                assertEquals("The timeline covers all valid markers and ignores malformed durations",
                        i == 2 ? 6218 : 6000, seek.getMax());
            }
            for (int i = 0; i < media.length(); i++) {
                View card = mediaCard(viewer, "clip-" + i);
                assertEquals(i != missing, card.findViewById(EntryViewer.AUDIO_PLAY_ID).isEnabled());
                if (i == missing) assertTrue(containsText(card, "Unable to open this original"));
            }
            viewer.dismiss();
        });
        assertEquals("All 16 clips share a directory listing", 1, listings.get());
        Files.copy(source.toPath(), new File(directory, "clip-" + missing + ".m4a").toPath());
        AtomicInteger interrupted = TestDocumentsProvider.monitorMediaListings(projectUri, 1);
        openRecentEntry();
        awaitViewerLoads();
        onEntryViewer(viewer -> {
            assertTrue(containsText(mediaCard(viewer, "clip-0"), "Unable to open this original"));
            assertTrue(containsText(mediaCard(viewer, "clip-15"), "Unable to open this original"));
            viewer.dismiss();
        });
        assertEquals("An offline provider does not trigger a walk per clip", 1, interrupted.get());
        openRecentEntry();
        awaitViewerLoads();
        onEntryViewer(viewer -> assertTrue(mediaCard(viewer, "clip-" + missing)
                .findViewById(EntryViewer.AUDIO_PLAY_ID).isEnabled()));
        assertEquals("Reopening the entry checks the folder again", 2, interrupted.get());
    }

    private void awaitViewerLoads() throws Exception {
        AtomicReference<ExecutorService> decoder = new AtomicReference<>();
        onEntryViewer(viewer -> decoder.set((ExecutorService) readField(viewer, "io")));
        decoder.get().submit(() -> {}).get(10, TimeUnit.SECONDS);
        instrumentation.waitForIdleSync();
    }

    @Test public void photoHeavyEntryOnlyOpensNearbyOriginalsAndReloadsWhenScrollingBack() throws Exception {
        String[] ids = new String[16];
        String entry = UUID.randomUUID().toString();
        long start = System.currentTimeMillis() - ids.length;
        Bitmap source = Bitmap.createBitmap(720, 480, Bitmap.Config.ARGB_8888);
        String lastPath = null;
        try {
            for (int i = 0; i < ids.length; i++) {
                File photo = store.newPendingFile("photo");
                source.eraseColor(android.graphics.Color.rgb(12 * i, 45, 100));
                try (FileOutputStream output = new FileOutputStream(photo)) {
                    assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 90, output));
                }
                JSONObject media = store.saveCapture(projectUri, entry, "photo", photo,
                        start + i, start + i, new JSONObject(), "complete");
                ids[i] = media.getString("id");
                lastPath = media.getString("path");
            }
        } finally { source.recycle(); }
        AtomicInteger lastReads = TestDocumentsProvider.monitorReads(store.mediaUri(projectUri, lastPath), 0);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openRecentEntry();
        awaitPhotoPreview(ids[0]);
        awaitViewerLoads();
        String last = ids[ids.length - 1];
        onEntryViewer(viewer -> {
            int loaded = 0, bytes = 0;
            for (String id : ids) {
                ImageView image = mediaCard(viewer, id).findViewById(EntryViewer.PHOTO_ID);
                if (image.getDrawable() instanceof BitmapDrawable drawable) {
                    loaded++;
                    bytes += drawable.getBitmap().getAllocationByteCount();
                }
            }
            if ("true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"))) {
                Bundle result = new Bundle();
                result.putInt("photoPreviews", loaded);
                result.putInt("photoBitmapBytes", bytes);
                instrumentation.sendStatus(0, result);
            }
            assertEquals("Opening the note must not fetch its distant last image", 0, lastReads.get());
            assertTrue(loaded > 0 && loaded < ids.length);
            ScrollView scroll = (ScrollView) mediaCard(viewer, last).getParent().getParent();
            scroll.scrollTo(0, scroll.getChildAt(0).getHeight());
        });
        awaitPhotoPreview(last);
        assertTrue(lastReads.get() > 0);
        onEntryViewer(viewer -> {
            View first = mediaCard(viewer, ids[0]);
            assertNull("A distant preview releases its bitmap", ((ImageView) first.findViewById(EntryViewer.PHOTO_ID)).getDrawable());
            ((ScrollView) first.getParent().getParent()).scrollTo(0, 0);
        });
        awaitPhotoPreview(ids[0]);
        onEntryViewer(viewer -> {
            ImageView image = mediaCard(viewer, last).findViewById(EntryViewer.PHOTO_ID);
            assertNull(image.getDrawable());
            viewer.dismiss();
        });
    }

    private void awaitPhotoPreview(String id) throws Exception {
        await("scrolling loads the requested photo preview", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onEntryViewer(viewer -> {
                ImageView image = mediaCard(viewer, id).findViewById(EntryViewer.PHOTO_ID);
                ready.set(image.getDrawable() instanceof BitmapDrawable);
            });
            return ready.get();
        });
    }

    @Test public void notesSearchAndResultsStayVisibleAboveACompactKeyboard() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        setNotesQuery("oldest");
        onNotebook(activity -> {
            ViewGroup root = (ViewGroup) readField(activity, "root");
            EditText search = root.findViewById(R.id.notes_search);
            View results = root.findViewById(R.id.notes_scroll);
            assertTrue(search.requestFocus());
            float density = activity.getResources().getDisplayMetrics().density;
            int width = root.getWidth();
            for (int dp : new int[]{144, 240, 530}) {
                int height = Math.round(dp * density) + root.getPaddingTop() + root.getPaddingBottom();
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                root.layout(0, 0, width, height);
                Rect field = new Rect(0, 0, search.getWidth(), search.getHeight());
                Rect list = new Rect(0, 0, results.getWidth(), results.getHeight());
                root.offsetDescendantRectToMyCoords(search, field);
                root.offsetDescendantRectToMyCoords(results, list);
                assertTrue("Search fits above the keyboard: " + field, field.top >= root.getPaddingTop()
                        && field.height() >= 48 * density && field.bottom <= height - root.getPaddingBottom());
                assertTrue("Search leaves room to scroll through matches: " + list, list.top >= field.bottom
                        && list.height() >= 48 * density && list.bottom <= height - root.getPaddingBottom());
                assertEquals("oldest", search.getText().toString());
                assertTrue(containsText(results, "Trial 0"));
            }
            for (int id : new int[]{R.id.close_notes, R.id.markers_filter, R.id.project_title, R.id.settings_button})
                assertTrue("Closing the keyboard restores all actions", root.findViewById(id).isShown());
            root.requestLayout();
        });
    }

    @Test public void shortCapturePageKeepsTheMicrophoneAndActionsReachable() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> {
            View page = (View) readField(activity, "capturePage");
            float density = activity.getResources().getDisplayMetrics().density;
            int width = Math.round(280 * density);
            for (int dp : new int[]{260, 220, 580}) {
                int height = Math.round(dp * density);
                page.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                page.layout(0, 0, width, height);
                int bottom = 0;
                for (int id : new int[]{R.id.record_status, R.id.record_button, R.id.record_title,
                        R.id.add_marker, R.id.recent_note_card}) {
                    View control = page.findViewById(id);
                    String name = activity.getResources().getResourceEntryName(id);
                    Rect bounds = new Rect(0, 0, control.getWidth(), control.getHeight());
                    ((ViewGroup) page).offsetDescendantRectToMyCoords(control, bounds);
                    assertTrue(name + " is present at " + dp + "dp: " + bounds,
                            control.isShown() && !bounds.isEmpty());
                    assertTrue(name + " fits below the previous control: " + bounds,
                            bounds.top >= bottom && bounds.bottom <= height);
                    if (id == R.id.record_button || id == R.id.add_marker || id == R.id.recent_note_card)
                        assertTrue(name + " is a full touch target: " + bounds,
                                bounds.width() >= 48 * density && bounds.height() >= 48 * density);
                    bottom = bounds.bottom;
                }
            }
            assertTrue("Growing the window restores the preview", page.findViewById(R.id.recent_note_preview).isShown());
            assertTrue("Growing the window restores the hint", ((View) readField(activity, "recordHelp")).isShown());
            page.requestLayout();
        });
    }

    @Test public void unchangedRecorderEventsDoNotRewriteIdleControls() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        await("project publication settles", 10_000, () -> !ProjectPublisher.snapshot().running);
        onNotebook(activity -> {
            BroadcastReceiver receiver = (BroadcastReceiver) readField(activity, "recordingReceiver");
            Intent event = new Intent(RecordingService.ACTION_STATE);
            receiver.onReceive(activity, event);
            AtomicInteger changes = new AtomicInteger();
            TextWatcher watcher = countTextChanges(changes);
            TextView[] controls = {activity.findViewById(R.id.record_status), activity.findViewById(R.id.record_title),
                    activity.findViewById(R.id.add_marker), (TextView) readField(activity, "recordHelp")};
            for (TextView control : controls) control.addTextChangedListener(watcher);
            receiver.onReceive(activity, event);
            for (TextView control : controls) control.removeTextChangedListener(watcher);
            assertEquals(0, changes.get());
            assertRecordingTick(activity, false);
        });
    }

    private static TextWatcher countTextChanges(AtomicInteger changes) {
        return new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { changes.incrementAndGet(); }
            @Override public void afterTextChanged(Editable editable) {}
        };
    }

    private static void assertRecordingTick(MainActivity activity, boolean expected) {
        Handler main = (Handler) readField(activity, "main");
        Runnable tick = (Runnable) readField(activity, "ticker");
        boolean scheduled;
        if (Build.VERSION.SDK_INT >= 29) scheduled = main.hasCallbacks(tick);
        else {
            StringBuilder queue = new StringBuilder();
            main.dump(new android.util.StringBuilderPrinter(queue), "");
            scheduled = queue.indexOf(tick.getClass().getName()) >= 0;
        }
        assertEquals("Only active capture requires periodic recorder updates", expected, scheduled);
    }

    @Test public void recordingControlsFitWithMultiLineRecentNote() throws Exception {
        store.saveText(projectUri, UUID.randomUUID().toString(),
                "Apparatus observation\nA longer saved observation that occupies both preview lines in the latest-note card.",
                MetadataCollector.snapshot(context));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        saveScreenshot("record-with-multiline-preview.png");
        onNotebook(activity -> {
            TextView preview = activity.findViewById(R.id.recent_note_preview);
            assertEquals("Exercise the full two-line recent-note preview", 2, preview.getLineCount());
            ViewGroup panel = (ViewGroup) readField(activity, "capturePanel");
            View status = activity.findViewById(R.id.record_status);
            View marker = activity.findViewById(R.id.add_marker);
            assertTrue("Recording/save status must stay inside the capture viewport", status.getTop() >= 0);
            assertTrue("Marker control must stay above the latest-note card", marker.getBottom() <= panel.getHeight());
            Rect visible = new Rect();
            assertTrue(status.getGlobalVisibleRect(visible));
            assertEquals("No part of recording status may be clipped", status.getHeight(), visible.height());
        });
    }

    @Test public void notesPanelFollowsFingerAndReversesBeforeSettling() throws Exception {
        assertTrue(preferences.edit().putBoolean("shake_recording_enabled", true).commit());
        JSONObject metadata = MetadataCollector.snapshot(context);
        for (int i = 0; i < 3; i++)
            store.saveText(projectUri, UUID.randomUUID().toString(),
                    "Panel motion note " + i + "\nA saved observation for native drag coverage.", metadata);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        final TouchPath[] opening = new TouchPath[1];
        final float[] firstOpeningPosition = new float[1];
        onNotebook(activity -> {
            View sheet = activity.findViewById(R.id.notes_sheet);
            View pages = activity.findViewById(R.id.capture_pages);
            float density = activity.getResources().getDisplayMetrics().density;
            MotionCaptureControls motion = (MotionCaptureControls) readField(activity, "motionControls");
            if (motion.isAvailable()) assertTrue("Shake is active on Record", motion.isRunning());
            opening[0] = recentCardTouch(activity);
            opening[0].send(MotionEvent.ACTION_DOWN, 0, 0);
            opening[0].send(MotionEvent.ACTION_MOVE, 0, -20);
            assertEquals("The sheet appears during the drag, before release", View.VISIBLE, sheet.getVisibility());
            assertFalse("Dragging must discard partial shakes", motion.isRunning());
            firstOpeningPosition[0] = sheet.getTranslationY();
            assertEquals("Opening follows the full distance from the original finger down",
                    pages.getHeight() - 20 * density, firstOpeningPosition[0], 1f);
            opening[0].send(MotionEvent.ACTION_MOVE, 0, -48);
            assertEquals("Another 28 dp of finger movement reveals another 28 dp of notes",
                    28 * density, firstOpeningPosition[0] - sheet.getTranslationY(), 1f);
            assertTrue("The recent card retains the active touch while opening",
                    activity.findViewById(R.id.recent_note_card).isShown());
            assertTrue(activity.findViewById(R.id.recent_note_card).isEnabled());
            assertTrue("Record remains underneath the moving sheet", activity.findViewById(R.id.record_button).isShown());
            assertFalse("The microphone cannot start recording during a panel drag",
                    activity.findViewById(R.id.record_button).isEnabled());
            opening[0].send(MotionEvent.ACTION_MOVE, 0, -160);
            assertEquals(pages.getHeight() - 160 * density, sheet.getTranslationY(), 1f);
            assertTrue(sheet.getTranslationY() > 0);
        });
        saveScreenshot("notes-opening-partial.png");
        onNotebook(activity -> {
            View sheet = activity.findViewById(R.id.notes_sheet);
            opening[0].send(MotionEvent.ACTION_MOVE, 0, -20);
            assertEquals("Reversing the finger retracts the sheet before release",
                    firstOpeningPosition[0], sheet.getTranslationY(), 1f);
            opening[0].send(MotionEvent.ACTION_UP, 0, -20);
            if (readField(activity, "notesAnimator") != null)
                assertFalse("Shake stays paused while the sheet settles",
                        ((MotionCaptureControls) readField(activity, "motionControls")).isRunning());
        });
        assertRecentGestureStayedOnRecord();
        onNotebook(activity -> {
            MotionCaptureControls motion = (MotionCaptureControls) readField(activity, "motionControls");
            if (motion.isAvailable()) assertTrue("Shake resumes on Record", motion.isRunning());
        });
        openAllNotesFromRecent();
        final TouchPath[] closing = new TouchPath[1];
        final float[] firstClosingPosition = new float[1];
        onNotebook(activity -> {
            View sheet = activity.findViewById(R.id.notes_sheet);
            float density = activity.getResources().getDisplayMetrics().density;
            assertFalse(activity.findViewById(R.id.entry_list).canScrollVertically(-1));
            // Keep one path through the stationary pages while its child sheet moves.
            closing[0] = notesRowTouch(activity);
            closing[0].send(MotionEvent.ACTION_DOWN, 0, 0);
            closing[0].send(MotionEvent.ACTION_MOVE, 0, 20);
            firstClosingPosition[0] = sheet.getTranslationY();
            assertEquals("Closing follows the full distance from the original finger down",
                    20 * density, firstClosingPosition[0], 1f);
            assertTrue("Record is revealed underneath while the finger is still held",
                    activity.findViewById(R.id.record_button).isShown());
            closing[0].send(MotionEvent.ACTION_MOVE, 0, 48);
            assertEquals("Moving the sheet does not change the gesture's coordinate origin",
                    28 * density, sheet.getTranslationY() - firstClosingPosition[0], 1f);
            closing[0].send(MotionEvent.ACTION_MOVE, 0, 96);
            assertEquals(96 * density, sheet.getTranslationY(), 1f);
            assertTrue(sheet.getTranslationY() < activity.findViewById(R.id.capture_pages).getHeight());
        });
        saveScreenshot("notes-closing-partial.png");
        onNotebook(activity -> {
            View sheet = activity.findViewById(R.id.notes_sheet);
            closing[0].send(MotionEvent.ACTION_MOVE, 0, 20);
            assertEquals("A reversed downward drag moves the notes back toward their open position",
                    firstClosingPosition[0], sheet.getTranslationY(), 1f);
            closing[0].send(MotionEvent.ACTION_UP, 0, 20);
        });
        awaitAllNotesVisible();
        onNotebook(activity -> {
            assertNull("Dragging a real note row must cancel its click", readField(activity, "entryViewer"));
            assertNull(readField(activity, "noteDialog"));
            TouchPath completed = notesRowTouch(activity);
            completed.send(MotionEvent.ACTION_DOWN, 0, 0);
            completed.send(MotionEvent.ACTION_MOVE, 0, 96);
            completed.send(MotionEvent.ACTION_UP, 0, 96);
        });
        awaitNotebookReady();
        assertCapturePageOnly();
        assertFalse(RecordingService.isBusy());
        assertEquals("Panel movement preserves every saved note", 3,
                store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void launchingRecorderReadsTheProjectIndexOnce() throws Exception {
        AtomicInteger reads = TestDocumentsProvider.monitorReads(store.children(projectUri).get("index.json").uri, 0);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertEquals(1, reads.get());
    }

    @Test public void restoredSearchAndAudioAttachmentBelongToTheirOriginalProject() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID),
                "Attach audio").performClick()));
        openAllNotesFromRecent();
        setNotesQuery("oldest");
        notebook.recreate();
        assertNotesMatch(new String[]{"Trial 0"}, new String[]{"Trial 2"});
        onNotebook(activity -> {
            assertEquals("entry-2", readField(activity, "nextEntryId"));
            assertEquals("oldest", ((EditText) activity.findViewById(R.id.notes_search)).getText().toString());
        });

        Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName());
        Uri second = store.createWorkingProject(tree, "Other notebook");
        store.saveText(second, "entry-2", "Unrelated observation", new JSONObject());
        store.setCurrentProject(second);
        notebook.recreate();
        await("the second notebook loads after recreation", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onNotebook(activity -> ready.set(containsText(activity.findViewById(R.id.project_title), "Other notebook")
                    && !((Boolean) readField(activity, "projectLoading"))));
            return ready.get();
        });
        onNotebook(activity -> {
            assertNull(readField(activity, "nextEntryId"));
            assertEquals("", ((EditText) activity.findViewById(R.id.notes_search)).getText().toString());
            assertTrue(containsText(activity.findViewById(R.id.entry_list), "Unrelated observation"));
        });
    }

    @Test public void replacingANotebookAtTheSameUriClearsItsFiltersAndAttachment() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID),
                "Attach audio").performClick()));
        openAllNotesFromRecent();
        setNotesQuery("oldest");
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        JSONObject replacement = store.readProject(projectUri);
        JSONObject latest = replacement.getJSONArray("entries").getJSONObject(2);
        latest.put("title", "Replacement note");
        replacement.put("id", UUID.randomUUID().toString()).put("revision", 0)
                .put("name", "Replacement notebook").put("entries", new JSONArray().put(latest));
        File directory = new File(fixtureRoot, "Native capture integration");
        for (String name : new String[]{"index.json", "index.pending.json"}) {
            Files.write(new File(directory, name).toPath(), replacement.toString().getBytes(StandardCharsets.UTF_8));
        }
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        await("the external project refresh finishes", 10_000, () -> {
            AtomicBoolean loaded = new AtomicBoolean();
            onNotebook(activity -> loaded.set(!((Boolean) readField(activity, "projectLoading"))));
            return loaded.get();
        });
        onNotebook(activity -> {
            assertTrue(containsText(activity.findViewById(R.id.project_title), "Replacement notebook"));
            assertNull(readField(activity, "nextEntryId"));
            assertEquals("", ((EditText) activity.findViewById(R.id.notes_search)).getText().toString());
            assertTrue(containsText(activity.findViewById(R.id.entry_list), "Replacement note"));
            assertFalse(containsText(activity.findViewById(R.id.entry_list), "Trial 0"));
        });
    }

    @Test public void restoringAnEarlierCopyOfTheSameNotebookReplacesCachedRowsAndAttachment() throws Exception {
        seedNotes(2);
        JSONObject earlier = store.readProject(projectUri);
        store.saveText(projectUri, "extra", "Later recording target", new JSONObject());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Later recording target");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID),
                "Attach audio").performClick()));
        onNotebook(activity -> assertEquals("extra", readField(activity, "nextEntryId")));
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        writeBothIndexes(earlier);
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        awaitNotebookReady();
        onNotebook(activity -> {
            assertEquals(earlier.optLong("revision"), ((JSONObject) readField(activity, "project")).optLong("revision"));
            assertTrue(containsText(activity.findViewById(R.id.recent_note_title), "Trial 1"));
            assertNull(readField(activity, "nextEntryId"));
        });
        openAllNotesFromRecent();
        assertNotesMatch(new String[]{"Trial 0", "Trial 1"}, new String[]{"Later recording target"});
        assertEquals(earlier.toString(), store.readCachedProject(projectUri).toString());
    }

    @Test public void aRemovedNoteCannotRemainAnAudioAttachmentTargetAfterResume() throws Exception {
        seedNotes(2);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 1");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID),
                "Attach audio").performClick()));
        onNotebook(activity -> assertEquals("entry-1", readField(activity, "nextEntryId")));
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        JSONObject index = store.readProject(projectUri);
        index.getJSONArray("entries").remove(1);
        index.put("revision", index.getLong("revision") + 1);
        writeBothIndexes(index);
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        awaitNotebookReady();
        awaitRecentTitle("Trial 0");
        onNotebook(activity -> assertNull("The linked entry no longer exists", readField(activity, "nextEntryId")));
    }

    private void openUnsavedEdit() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        longPressRecent();
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_title_input)).setText("Revised trial");
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText("Unsaved observation");
            ((EditText) dialog.findViewById(R.id.note_tags_input)).setText("bench, repeat");
        });
    }

    private void assertUnsavedEdit(AlertDialog dialog) {
        TextView title = dialog.findViewById(R.id.note_title_input);
        assertNotNull("An edit stays an edit even when the entry disappears", title);
        assertEquals("Revised trial", title.getText().toString());
        assertEquals("Unsaved observation", ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
        assertEquals("bench, repeat", ((EditText) dialog.findViewById(R.id.note_tags_input)).getText().toString());
    }

    @Test public void anOversizeAccessibilityReplacementCannotClearAnExistingDraft() throws Exception {
        openUnsavedEdit();
        onNoteDialog(dialog -> {
            EditText body = dialog.findViewById(R.id.note_text_input);
            body.setSelection(2, 6);
            Bundle action = new Bundle();
            action.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    new String(new char[EntryAnnotations.TEXT_LENGTH + 1]).replace('\0', 'a'));
            body.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, action);
            assertUnsavedEdit(dialog);
            assertEquals(2, body.getSelectionStart());
            assertEquals(6, body.getSelectionEnd());
            action.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Revised");
            assertTrue(body.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SET_TEXT, action));
            assertEquals("Revised", body.getText().toString());
        });
    }

    @Test public void oversizedPasteLeavesTheEditedNoteAndSavedStateIntact() throws Exception {
        openUnsavedEdit();
        String paste = new String(new char[550_000]).replace('\0', 'p');
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "noteDialog");
            EditText body = dialog.findViewById(R.id.note_text_input);
            body.getText().replace(0, body.length(), paste);
            Bundle state = new Bundle();
            android.os.Parcel parcel = android.os.Parcel.obtain();
            try {
                activity.onSaveInstanceState(state);
                parcel.writeBundle(state);
                assertTrue("An oversized paste expanded the saved task to " + parcel.dataSize() + " bytes",
                        parcel.dataSize() < 1024 * 1024);
                assertUnsavedEdit(dialog);
                assertEquals("Unsaved observation", state.getBundle("noteDraft").getString("text"));
            } finally {
                parcel.recycle();
                if (body.length() > 100_000) body.setText("Unsaved observation");
            }
        });
        instrumentation.waitForIdleSync();
        onNoteDialog(dialog -> assertNotNull(((EditText) dialog.findViewById(R.id.note_text_input)).getError()));
        notebook.recreate();
        awaitNotebookReady();
        onNoteDialog(this::assertUnsavedEdit);
    }

    @Test public void fullLengthNoteCanBeReopenedAndSavedWithoutTruncation() throws Exception {
        openUnsavedEdit();
        String line = "Trial 3\tCounting 17 samples from the north bank.\n";
        StringBuilder builder = new StringBuilder(100_000);
        while (builder.length() < 99_998) builder.append(line);
        String text = builder.substring(0, 99_998) + "🧪";
        onNoteDialog(dialog -> {
            EditText body = dialog.findViewById(R.id.note_text_input);
            body.getText().replace(0, body.length(), text);
            body.getText().append('x');
            assertEquals(100_000, body.length());
            assertTrue(text.contentEquals(body.getText()));
        });
        notebook.recreate();
        awaitNotebookReady();
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            EditText body = dialog.findViewById(R.id.note_text_input);
            assertTrue(text.contentEquals(body.getText()));
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        awaitNoteSaved();
        assertTrue(text.equals(readEntry("entry-2").getString("text")));
    }

    @Test public void restoredNoteKeepsTheActiveFieldSelectionAndOtherCarets() throws Exception {
        openUnsavedEdit();
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_title_input)).setSelection(3);
            EditText body = dialog.findViewById(R.id.note_text_input);
            assertTrue(body.requestFocus());
            body.setSelection(2, 7);
            ((EditText) dialog.findViewById(R.id.note_tags_input)).setSelection(5);
        });
        notebook.recreate();
        awaitNotebookReady();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            EditText body = dialog.findViewById(R.id.note_text_input);
            assertTrue("The active editor keeps focus", body.hasFocus());
            assertEquals(2, body.getSelectionStart());
            assertEquals(7, body.getSelectionEnd());
            assertEquals(3, ((EditText) dialog.findViewById(R.id.note_title_input)).getSelectionStart());
            assertEquals(5, ((EditText) dialog.findViewById(R.id.note_tags_input)).getSelectionStart());
        });
    }

    @Test public void olderNoteDraftRequiresConfirmationAndOnlyCreatesACopy() throws Exception {
        openUnsavedEdit();
        replaceOpenNotebook();
        JSONObject replacement = store.readProject(projectUri);
        try (var observer = new MainActivityStateObserver(context, state -> {
            Bundle draft = state.getBundle("noteDraft");
            for (String key : new String[]{"projectId", "projectName", "editing", "hasMedia"}) draft.remove(key);
        }, null)) {
            notebook.recreate();
        }
        awaitNotebookReady();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            dialog.findViewById(R.id.note_save).performClick();
        });
        PausedEdits.awaitCompletion();
        assertEquals("A legacy draft cannot edit a replacement", replacement.toString(), store.readProject(projectUri).toString());
        notebook.recreate();
        awaitNotebookReady();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            android.widget.CheckBox choice = dialog.findViewById(R.id.confirm_draft_copy);
            assertNotNull(choice);
            assertFalse(choice.isChecked());
            assertTrue(choice.getText().toString().contains("Native capture integration"));
            View save = dialog.findViewById(R.id.note_save);
            assertFalse(save.isEnabled());
            assertTrue(choice.isShown() && choice.isClickable() && choice.isEnabled());
            choice.performClick();
            assertTrue(choice.isChecked());
            assertTrue(save.isEnabled());
            assertTrue(save.performClick());
        });
        await("an explicit new note is added", 10_000, () -> store.readProject(projectUri).getJSONArray("entries").length() == 4);
        assertEquals("Trial 2", readEntry("entry-2").getString("title"));
        JSONObject copy = store.readProject(projectUri).getJSONArray("entries").getJSONObject(3);
        assertNotEquals("entry-2", copy.getString("id"));
        assertEquals("Revised trial", copy.getString("title"));
        assertEquals("Unsaved observation", copy.getString("text"));
        assertTagSet(copy, "bench", "repeat");
    }

    @Test public void anOpenEditPreservesANewerVersionOfTheSameNoteAfterRecreation() throws Exception {
        openUnsavedEdit();
        JSONObject changed = store.readProject(projectUri);
        JSONObject note = changed.getJSONArray("entries").getJSONObject(2);
        note.put("text", "Newer field observation");
        changed.put("revision", changed.getLong("revision") + 1);
        writeBothIndexes(changed);
        notebook.recreate();
        awaitNoteDialog();
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        await("the conflict is checked against the current project", 10_000, () -> {
            AtomicBoolean settled = new AtomicBoolean();
            onNotebook(activity -> settled.set(!(Boolean) readField(activity, "projectOperation")));
            return settled.get();
        });
        assertEquals("The saved text, title and tags must all survive a conflicting edit",
                changed.toString(), store.readProject(projectUri).toString());
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertNoteEditorEnabled(dialog, true);
            assertNotNull(((EditText) dialog.findViewById(R.id.note_text_input)).getError());
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText("Newer field observation");
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        awaitNoteSaved();
        JSONObject merged = readEntry("entry-2");
        assertEquals("Newer field observation", merged.getString("text"));
        assertEquals("Revised trial", merged.getString("title"));
        assertTagSet(merged, "bench", "repeat");
    }

    @Test public void editingTheBodyKeepsANewerTitleAndTagsFromAnotherEditor() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        longPressRecent();
        store.editEntry(projectUri, "entry-2", "Edited elsewhere", null, null,
                new JSONArray().put("outside"), false, null);
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText("Local observation");
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        awaitNoteSaved();
        JSONObject merged = readEntry("entry-2");
        assertEquals("Local observation", merged.getString("text"));
        assertEquals("Edited elsewhere", merged.getString("title"));
        assertTagSet(merged, "outside");
    }

    @Test public void aCorrectedEditCanFollowItsOwnInFlightSaveAfterRotation() throws Exception {
        openUnsavedEdit();
        try (var blocked = new PausedEdits()) {
            onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
            notebook.recreate();
            awaitNotebookReady();
            awaitNoteDialog();
            onNoteDialog(dialog -> {
                assertUnsavedEdit(dialog);
                ((EditText) dialog.findViewById(R.id.note_text_input)).setText("Final correction");
                assertTrue(dialog.findViewById(R.id.note_save).performClick());
            });
        }
        awaitNoteSaved();
        JSONObject saved = readEntry("entry-2");
        assertEquals("Final correction", saved.getString("text"));
        assertEquals("Revised trial", saved.getString("title"));
        assertTagSet(saved, "bench", "repeat");
    }

    @Test public void aRotatedCorrectionCanUndoSubmittedTextWhileKeepingOtherEdits() throws Exception {
        seedNotes(3);
        String original = readEntry("entry-2").getString("text");
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        longPressRecent();
        store.editEntry(projectUri, "entry-2", "Edited elsewhere", null, null,
                new JSONArray().put("outside"), false, null);
        try (var blocked = new PausedEdits()) {
            onNoteDialog(dialog -> {
                ((EditText) dialog.findViewById(R.id.note_text_input)).setText("Discard this change");
                assertTrue(dialog.findViewById(R.id.note_save).performClick());
            });
            notebook.recreate();
            awaitNotebookReady();
            awaitNoteDialog();
            onNoteDialog(dialog -> {
                ((EditText) dialog.findViewById(R.id.note_text_input)).setText(original);
                assertTrue(dialog.findViewById(R.id.note_save).performClick());
            });
        }
        awaitNoteSaved();
        JSONObject saved = readEntry("entry-2");
        assertEquals(original, saved.getString("text"));
        assertEquals("Edited elsewhere", saved.getString("title"));
        assertTagSet(saved, "outside");
    }

    @Test public void anOpenEditCannotOverwriteAnEarlierRevisionAfterRecreation() throws Exception {
        assertEditKeptOnReplacement(true);
    }

    @Test public void anOpenEditCannotOverwriteAReusedEntryIdInTheSameNotebook() throws Exception {
        assertEditKeptOnReplacement(false);
    }

    private void assertEditKeptOnReplacement(boolean restoreEarlier) throws Exception {
        openUnsavedEdit();
        JSONObject original = store.readProject(projectUri);
        JSONObject changed = new JSONObject(original.toString());
        JSONObject note = changed.getJSONArray("entries").getJSONObject(2);
        note.put("text", "Do not overwrite this entry");
        if (!restoreEarlier) note.put("createdAt", "2024-01-01T12:00:00Z");
        changed.put("revision", original.getLong("revision") + (restoreEarlier ? -1 : 1));
        writeBothIndexes(changed);
        notebook.recreate();
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        await("the edit attempt finishes", 10_000, () -> {
            AtomicBoolean settled = new AtomicBoolean();
            onNotebook(activity -> settled.set(!(Boolean) readField(activity, "projectOperation")));
            return settled.get();
        });
        assertEquals("No stale edit should commit", changed.toString(), store.readProject(projectUri).toString());
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertNotNull(((EditText) dialog.findViewById(R.id.note_text_input)).getError());
        });
        writeBothIndexes(original);
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        awaitNoteSaved();
        assertEquals("Unsaved observation", readEntry("entry-2").getString("text"));
    }

    @Test public void restoredEditKeepsItsTitleAndCannotRecreateAMissingEntry() throws Exception {
        openUnsavedEdit();
        JSONObject current = store.readProject(projectUri);
        byte[] initial = current.toString().getBytes(StandardCharsets.UTF_8);
        current.getJSONArray("entries").remove(2);
        current.put("revision", current.getLong("revision") + 1);
        byte[] changed = current.toString().getBytes(StandardCharsets.UTF_8);
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json"), mirror = new File(directory, "index.pending.json");
        Files.write(index.toPath(), changed);
        Files.write(mirror.toPath(), changed);
        notebook.recreate();
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertNotNull(((EditText) dialog.findViewById(R.id.note_text_input)).getError());
        });
        assertArrayEquals(changed, Files.readAllBytes(index.toPath()));
        assertArrayEquals(changed, Files.readAllBytes(mirror.toPath()));
        Files.write(index.toPath(), initial);
        Files.write(mirror.toPath(), initial);
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        await("retry updates the original entry", 10_000,
                () -> "Revised trial".equals(readEntry("entry-2").optString("title")));
        assertTagSet(readEntry("entry-2"), "bench", "repeat");
    }

    private void recreateAfterPermission(String mode) throws Exception {
        recreateWithPendingCapture(mode, null);
    }

    private interface DuringRefresh { void run() throws Exception; }

    private void recreateWithPendingCapture(String mode, DuringRefresh action) throws Exception {
        AtomicReference<String> recentTitle = new AtomicReference<>();
        if (action != null) onNotebook(activity -> recentTitle.set(
                ((TextView) activity.findViewById(R.id.recent_note_title)).getText().toString()));
        CountDownLatch resumeIo = new CountDownLatch(1);
        AtomicReference<java.util.concurrent.Future<Boolean>> barrier = new AtomicReference<>();
        try {
            try (var observer = new MainActivityStateObserver(context, saved -> {
                if (mode == null) return;
                if ("text".equals(mode)) {
                    saved.putString("pendingTextProject", projectUri.toString());
                    saved.putString("pendingTextEntry", "entry-2");
                } else {
                    saved.putString("pendingCameraProject", projectUri.toString());
                    saved.putString("pendingCameraMode", mode);
                    saved.putBoolean("resumeCameraPermission", true);
                }
            }, activity -> {
                if (action != null) {
                    ExecutorService io = (ExecutorService) readField(activity, "io");
                    barrier.set(io.submit(() -> resumeIo.await(20, TimeUnit.SECONDS)));
                }
            })) {
                notebook.recreate();
            }
            if (action != null) {
                awaitRecentTitle(recentTitle.get());
                onNotebook(activity -> assertTrue((Boolean) readField(activity, "projectLoading")));
                action.run();
            }
        } finally { resumeIo.countDown(); }
        if (action != null) assertTrue(barrier.get().get(5, TimeUnit.SECONDS));
        awaitNotebookReady();
    }

    private void replaceOpenNotebook() throws Exception {
        JSONObject replacement = store.readProject(projectUri);
        replacement.put("id", UUID.randomUUID().toString());
        writeBothIndexes(replacement);
    }

    private void writeBothIndexes(JSONObject index) throws Exception {
        byte[] changed = index.toString().getBytes(StandardCharsets.UTF_8);
        File directory = new File(fixtureRoot, "Native capture integration");
        Files.write(new File(directory, "index.json").toPath(), changed);
        Files.write(new File(directory, "index.pending.json").toPath(), changed);
    }

    @Test public void replacingTheProjectDuringAMicPressCancelsOnlyTheUnstartedHold() throws Exception {
        seedNotes(1);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 0");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID),
                "Attach audio").performClick()));
        awaitNotebookReady();
        JSONObject replacement = store.readProject(projectUri).put("id", UUID.randomUUID().toString())
                .put("name", "Replacement during hold").put("entries", new JSONArray());
        writeBothIndexes(replacement);
        java.lang.reflect.Method update = MainActivity.class.getDeclaredMethod("updateProjectIndex", JSONObject.class);
        java.lang.reflect.Method render = MainActivity.class.getDeclaredMethod("renderEntries");
        update.setAccessible(true);
        render.setAccessible(true);
        onNotebook(activity -> {
            assertEquals("entry-0", readField(activity, "nextEntryId"));
            View mic = activity.findViewById(R.id.record_button);
            TouchPath touch = new TouchPath(mic, mic.getWidth() / 2f, mic.getHeight() / 2f);
            touch.send(MotionEvent.ACTION_DOWN, 0, 0);
            try {
                assertTrue((Boolean) readField(activity, "touching"));
                update.invoke(activity, store.readProject(projectUri));
                render.invoke(activity);
                assertFalse("A pending hold may not follow the replacement project", (Boolean) readField(activity, "touching"));
                assertNull(readField(activity, "nextEntryId"));
                assertTrue(containsText(activity.findViewById(R.id.project_title), "Replacement during hold"));
                ((Runnable) readField(activity, "beginHeldRecording")).run();
                assertFalse(RecordingService.isBusy());
            } catch (ReflectiveOperationException | IOException failure) {
                throw new AssertionError(failure);
            } finally {
                touch.send(MotionEvent.ACTION_CANCEL, 0, 0);
            }
        });
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void staleDisplayedNotebookCannotStartAudioInAReplacementFolder() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String shown = store.knownProjectId(projectUri);
        replaceOpenNotebook();
        String replacement = store.readProject(projectUri).getString("id");
        assertNotEquals(shown, replacement);
        AtomicBoolean started = new AtomicBoolean();
        onNotebook(activity -> {
            assertEquals(shown, ((JSONObject) readField(activity, "project")).optString("id"));
            assertTrue(activity.findViewById(R.id.record_button).performClick());
            started.set(RecordingService.isBusy());
        });
        if (started.get()) {
            await("the test recording starts", 15_000,
                    () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1200);
            onNotebook(activity -> RecordingService.stop(activity));
            await("the unexpected recording finishes", 15_000, () -> !RecordingService.isBusy());
        }
        assertFalse("A replaced notebook must be displayed before accepting a new capture", started.get());
        awaitNotebookReady();
        onNotebook(activity -> assertEquals(replacement, ((JSONObject) readField(activity, "project")).optString("id")));
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void recorderKeepsTheProjectAtDispatchWhenTheFolderChangesDuringStartup() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject original = store.readProject(projectUri);
        AtomicReference<Intent> request = new AtomicReference<>();
        Context held = new android.content.ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public android.content.ComponentName startForegroundService(Intent intent) {
                request.set(intent);
                return intent.getComponent();
            }
        };
        onNotebook(activity -> RecordingService.start(held, projectUri, "delayed-audio"));
        assertNotNull(request.get());
        try {
            replaceOpenNotebook();
            assertNotEquals(original.getString("id"), store.readProject(projectUri).getString("id"));
            onNotebook(activity -> assertNotNull(activity.startForegroundService(request.get())));
            await("the delayed recorder starts", 15_000,
                    () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1200);
            JSONObject journal = new JSONObject(new String(Files.readAllBytes(ownedAudioJournal().toPath()), StandardCharsets.UTF_8));
            assertEquals(original.getString("id"), journal.getString("projectId"));
        } finally {
            writeBothIndexes(original);
            store.readProject(projectUri);
            onNotebook(activity -> RecordingService.stop(activity));
        }
        await("the audio publishes to its original project", 20_000, () ->
                recordingState(RecordingService.State.IDLE) && findMedia(store.readProject(projectUri), "audio") != null);
        assertEquals(1, readEntry("delayed-audio").getJSONArray("media").length());
    }

    @Test public void cameraReservesItsRequestedProjectBeforeStoragePreparation() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject original = store.readProject(projectUri);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicReference<InlineCamera> camera = new AtomicReference<>();
        onNotebook(activity -> camera.set((InlineCamera) readField(activity, "inlineCamera")));
        ExecutorService cameraIo = (ExecutorService) readField(camera.get(), "io");
        var barrier = cameraIo.submit(() -> gate.await(10, TimeUnit.SECONDS));
        try {
            try {
                onNotebook(activity -> {
                    camera.get().takePhoto(projectUri, "delayed-camera");
                    assertTrue(camera.get().isBusy());
                });
                replaceOpenNotebook();
                assertNotEquals(original.getString("id"), store.readProject(projectUri).getString("id"));
            } finally { gate.countDown(); }
            assertTrue(barrier.get(5, TimeUnit.SECONDS));
            await("camera finishes and the publisher checks its destination", 20_000, () ->
                    inlineCameraIdle() && !ProjectPublisher.snapshot().running);
            assertTrue("The replacement must not receive a photo from the original project",
                    findMedia(store.readProject(projectUri), "photo") == null);
        } finally {
            writeBothIndexes(original);
            store.readProject(projectUri);
            ProjectPublisher.retry(context);
        }
        await("the pending photo publishes to the restored project", 20_000, () ->
                findMedia(store.readProject(projectUri), "photo") != null && !ProjectPublisher.snapshot().running);
        assertEquals(1, readEntry("delayed-camera").getJSONArray("media").length());
    }

    @Test public void resumesDeferredTextOnlyInTheOriginalNotebook() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        recreateAfterPermission("text");
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertEquals("Trial 2", ((EditText) dialog.findViewById(R.id.note_title_input)).getText().toString());
            dialog.cancel();
        });
        replaceOpenNotebook();
        recreateAfterPermission("text");
        onNotebook(activity -> assertNull("A different notebook now owns the same entry ID",
                readField(activity, "noteDialog")));
    }

    @Test public void deferredCameraCannotStartInAReplacementNotebook() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        replaceOpenNotebook();
        recreateAfterPermission("photo");
        onNotebook(activity -> assertFalse("Camera started after its original destination changed",
                ((InlineCamera) readField(activity, "inlineCamera")).isBusy()));
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
        recreateAfterPermission("photo");
        await("a permission result for the selected project takes a photo", 20_000,
                () -> findMedia(store.readProject(projectUri), "photo") != null && inlineCameraIdle());
        assertEquals(1, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void delayedCameraCannotStartBehindANewNoteEditor() throws Exception {
        delayedCameraCannotStartBehindEditor(false);
    }

    @Test public void writingFromTheMicCancelsAnEarlierCameraRequest() throws Exception {
        delayedCameraCannotStartBehindEditor(true);
    }

    private void delayedCameraCannotStartBehindEditor(boolean fromMic) throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        recreateWithPendingCapture("video", () -> {
            onNotebook(activity -> assertTrue(fromMic
                    ? activity.findViewById(R.id.record_button).performAccessibilityAction(R.id.mic_text_action, null)
                    : activity.findViewById(R.id.recent_note_card).performLongClick()));
            awaitNoteDialog();
            onNoteDialog(dialog -> ((EditText) dialog.findViewById(R.id.note_text_input)).setText("A new decision"));
        });
        assertTrue("A deferred video cannot start behind the editor", inlineCameraIdle());
        onNoteDialog(dialog -> {
            assertEquals("A new decision", ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
            dialog.cancel();
        });
        assertTrue(inlineCameraIdle());
        assertNull(findMedia(store.readProject(projectUri), "video"));
    }

    @Test public void backgroundingCancelsACameraRequestWaitingForTheNotebook() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        recreateWithPendingCapture("video", () -> {
            AtomicReference<Bundle> saved = new AtomicReference<>();
            try (var observer = new MainActivityStateObserver(context, saved::set, null)) {
                notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
                await("the system saves the background activity", 5_000, () -> saved.get() != null);
            } finally { notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); }
            assertNull("The saved task must not replay a canceled camera request", saved.get().getString("pendingCameraMode"));
        });
        assertTrue("Returning to the app must not start a delayed video", inlineCameraIdle());
        assertNull(findMedia(store.readProject(projectUri), "video"));
    }

    @Test public void delayedStandaloneCameraCannotAttachToANewerRecording() throws Exception {
        cameraSupersededByRecording(false);
    }

    @Test public void delayedCameraCannotStartAfterANewerRecordingEnds() throws Exception {
        cameraSupersededByRecording(true);
    }

    private void cameraSupersededByRecording(boolean finishBeforeRefresh) throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        recreateWithPendingCapture("photo", () -> {
            onNotebook(activity -> assertTrue(activity.findViewById(R.id.record_button).performClick()));
            await("an unrelated recording starts before camera permission replay", 15_000,
                    () -> RecordingService.snapshot().state == RecordingService.State.RECORDING
                            && RecordingService.snapshot().elapsedMs() >= 1200);
            if (finishBeforeRefresh) {
                onNotebook(RecordingService::stop);
                await("new recording stops before refresh returns", 10_000, () -> recordingState(RecordingService.State.IDLE));
            }
        });
        assertTrue("The delayed camera must not capture into a different entry", inlineCameraIdle());
        if (!finishBeforeRefresh) onNotebook(RecordingService::stop);
        await("the new recording saves without an unintended photo", 20_000, () ->
                recordingState(RecordingService.State.IDLE) && findMedia(store.readProject(projectUri), "audio") != null);
        assertNull(findMedia(store.readProject(projectUri), "photo"));
    }

    @Test public void cachedEntryCannotReplaceADraftDuringASecondRecreation() throws Exception {
        openUnsavedEdit();
        recreateWithPendingCapture(null, () -> {
            onNotebook(activity -> {
                if (readField(activity, "noteDialog") == null)
                    assertTrue(activity.findViewById(R.id.recent_note_card).performLongClick());
            });
            notebook.recreate();
        });
        awaitNoteDialog();
        onNoteDialog(this::assertUnsavedEdit);
    }

    @Test public void cachedEntryCannotReplaceAnOlderDraftAwaitingVerification() throws Exception {
        openUnsavedEdit();
        try (var legacy = new MainActivityStateObserver(context, saved -> {
            Bundle draft = saved.getBundle("noteDraft");
            if (draft != null) draft.remove("projectId");
        }, null)) {
            recreateWithPendingCapture(null, () -> {
                onNotebook(activity -> assertTrue(activity.findViewById(R.id.recent_note_card).performLongClick()));
                notebook.recreate();
            });
        }
        onNoteDialog(this::assertUnsavedEdit);
    }

    @Test public void aCompletedNoteSaveRefreshesTheRecreatedNotebookAfterCancel() throws Exception {
        openUnsavedEdit();
        try (var blocked = new PausedEdits()) {
            onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
            notebook.recreate();
            awaitNotebookReady();
            awaitNoteDialog();
            onNoteDialog(AlertDialog::cancel);
            awaitRecentTitle("Trial 2");
        }
        assertEquals("Revised trial", readEntry("entry-2").getString("title"));
        awaitRecentTitle("Revised trial");
        longPressRecent();
        onNoteDialog(this::assertUnsavedEdit);
    }

    @Test public void aDelayedNoteSaveCannotOverwriteANewerEditAfterRotation() throws Exception {
        openUnsavedEdit();
        long initial = store.readProject(projectUri).getLong("revision");
        try (var blocked = new PausedEdits()) {
            onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
            notebook.recreate();
            awaitNotebookReady();
            awaitNoteDialog();
            onNoteDialog(this::assertUnsavedEdit);
            submitNote("Final title", "Corrected after rotation");
            assertEquals(initial, store.readProject(projectUri).getLong("revision"));
        }
        awaitNoteSaved();
        assertEquals(initial + 2, store.readProject(projectUri).getLong("revision"));
        assertEquals("Corrected after rotation", readEntry("entry-2").getString("text"));
        assertEquals("Final title", readEntry("entry-2").getString("title"));
        assertTagSet(readEntry("entry-2"), "bench", "repeat");
    }

    @Test public void failedNoteSaveDuringRefreshDoesNotLeaveProjectLoading() throws Exception {
        openUnsavedEdit();
        assertEquals("Trial 2", readEntry("entry-2").getString("title"));
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json"), mirror = new File(directory, "index.pending.json");
        byte[] initial = Files.readAllBytes(index.toPath());
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        CountDownLatch resumeIo = new CountDownLatch(1);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        onNotebook(activity -> io.set((ExecutorService) readField(activity, "io")));
        var barrier = io.get().submit(() -> resumeIo.await(10, TimeUnit.SECONDS));
        try {
            notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
            onNotebook(activity -> assertTrue((Boolean) readField(activity, "projectLoading")));
            TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(projectUri);
            onNoteDialog(dialog -> {
                assertTrue(dialog.findViewById(R.id.note_save).performClick());
                assertFalse(dialog.findViewById(R.id.note_save).isEnabled());
            });
        } finally { resumeIo.countDown(); }
        assertTrue(barrier.get(5, TimeUnit.SECONDS));
        awaitNoteDialog();
        awaitNotebookReady();
        assertArrayEquals(initial, Files.readAllBytes(index.toPath()));
        assertEquals("incomplete provider write", new String(Files.readAllBytes(mirror.toPath()), StandardCharsets.UTF_8));
        assertEquals("Trial 2", readEntry("entry-2").getString("title"));
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            CharSequence error = ((EditText) dialog.findViewById(R.id.note_text_input)).getError();
            assertNotNull(error);
            assertTrue(error.toString(), error.toString().contains("may still save automatically"));
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        await("the retained edit retries successfully", 10_000,
                () -> "Revised trial".equals(readEntry("entry-2").optString("title")));
        awaitNotebookReady();
        assertTagSet(readEntry("entry-2"), "bench", "repeat");
    }

    @Test public void restoredDraftKeepsItsOriginalDestinationWhenAnotherProjectIsSelected() throws Exception {
        verifyDraftAfterProjectSwitch(true, false);
    }

    @Test public void resumedDraftNamesTheOriginalProjectBeforeSaving() throws Exception {
        verifyDraftAfterProjectSwitch(false, false);
    }

    @Test public void resumedDraftDisambiguatesProjectsWithTheSameNameAndEntryId() throws Exception {
        verifyDraftAfterProjectSwitch(false, true);
    }

    private void verifyDraftAfterProjectSwitch(boolean recreate, boolean sameName) throws Exception {
        openUnsavedEdit();
        if (!recreate) notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        if (sameName) assertTrue(new File(fixtureRoot, "other").mkdir());
        Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName() + (sameName ? "/other" : ""));
        String name = sameName ? "Native capture integration" : "Other notebook";
        Uri other = store.createWorkingProject(tree, name);
        store.saveText(other, "entry-2", "Unrelated observation", new JSONObject());
        store.setCurrentProject(other);
        if (recreate) notebook.recreate();
        else notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        await("the new destination is selected behind the draft", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onNotebook(activity -> ready.set(other.equals(readField(activity, "projectUri"))
                    && containsText(activity.findViewById(R.id.project_title), name)
                    && !((Boolean) readField(activity, "projectLoading"))));
            return ready.get();
        });
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertUnsavedEdit(dialog);
            assertTrue(containsText(dialog.getWindow().getDecorView(), "Native capture integration"));
            String folder = DocumentsContract.getDocumentId(projectUri).replace(':', '/');
            assertTrue("Identically named notebooks need a visible location", containsText(dialog.getWindow().getDecorView(), folder));
            assertEquals("Save to original", dialog.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertTrue(dialog.findViewById(R.id.note_save).performClick());
        });
        await("only the explicitly named original project receives the draft", 10_000,
                () -> "Unsaved observation".equals(readEntry("entry-2").optString("text")));
        assertEquals("Revised trial", readEntry("entry-2").getString("title"));
        assertEquals(other, store.currentProject());
        assertEquals("Unrelated observation", store.readProject(other).getJSONArray("entries").getJSONObject(0).getString("text"));
    }

    @Test public void recreatedDraftCannotOverwriteAnEntryInAReplacementNotebook() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        longPressRecent();
        String draft = "Original laboratory observation";
        onNoteDialog(dialog -> ((EditText) dialog.findViewById(R.id.note_text_input)).setText(draft));
        JSONObject replacement = store.readProject(projectUri);
        byte[] original = replacement.toString().getBytes(StandardCharsets.UTF_8);
        replacement.put("id", UUID.randomUUID().toString()).put("name", "A new notebook");
        byte[] changed = replacement.toString().getBytes(StandardCharsets.UTF_8);
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json");
        File mirror = new File(directory, "index.pending.json");
        Files.write(index.toPath(), changed);
        Files.write(mirror.toPath(), changed);
        notebook.recreate();
        awaitNoteDialog();
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        await("the note save finishes", 10_000, () -> {
            AtomicBoolean settled = new AtomicBoolean();
            onNotebook(activity -> settled.set(!((Boolean) readField(activity, "projectOperation"))));
            return settled.get();
        });
        assertArrayEquals(changed, Files.readAllBytes(index.toPath()));
        assertArrayEquals(changed, Files.readAllBytes(mirror.toPath()));
        onNoteDialog(dialog -> {
            EditText text = dialog.findViewById(R.id.note_text_input);
            assertEquals(draft, text.getText().toString());
            assertNotNull(text.getError());
        });
        Files.write(index.toPath(), original);
        Files.write(mirror.toPath(), original);
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        await("only the restored entry receives the draft", 10_000,
                () -> draft.equals(readEntry("entry-2").getString("text")));
        assertEquals(3, store.readProject(projectUri).getJSONArray("entries").length());
        assertEquals("only oldest", readEntry("entry-0").getString("text"));
        assertEquals("Apparatus observation", readEntry("entry-1").getString("text"));
    }

    @Test public void switchingProjectsRebindsRecentNoteBeforePendingRefresh() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        openAllNotesFromRecent();
        setNotesQuery("oldest");
        Uri tree = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName());
        Uri second = store.createWorkingProject(tree, "Second notebook");
        store.saveText(second, "second-note", "Second project text", new JSONObject());
        JSONObject loaded = store.readProject(second);
        onNotebook(activity -> {
            try {
                java.lang.reflect.Method select = MainActivity.class.getDeclaredMethod("selectProject",
                        Uri.class, JSONObject.class, String.class);
                select.setAccessible(true);
                select.invoke(activity, second, loaded, null);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
            assertTrue(containsText(activity.findViewById(R.id.project_title), "Second notebook"));
            assertTrue(containsText(activity.findViewById(R.id.recent_note_title), "Second project text"));
            assertEquals("", ((EditText) activity.findViewById(R.id.notes_search)).getText().toString());
            assertFalse(containsText(activity.findViewById(R.id.entry_list), "Trial 0"));
        });
        openRecentEntry();
        onEntryViewer(viewer -> assertEquals("second-note", ((JSONObject) readField(viewer, "entry")).optString("id")));
    }

    @Test public void oldestFirstSurvivesRecreationWithoutChangingRecentNote() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        openAllNotesFromRecent();
        onNotebook(activity -> {
            View sort = clickableEntry(activity.findViewById(R.id.notes_sheet), "Newest first");
            assertNotNull(sort);
            assertTrue(sort.performClick());
        });
        instrumentation.waitForIdleSync();
        onNotebook(activity -> assertTrue(containsText(((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0), "Trial 0")));
        notebook.recreate();
        awaitAllNotesVisible();
        onNotebook(activity -> {
            assertTrue(containsText(activity.findViewById(R.id.notes_sheet), "Oldest first"));
            assertTrue(containsText(((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0), "Trial 0"));
            assertTrue(activity.findViewById(R.id.close_notes).performClick());
        });
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
    }

    @Test public void localRefreshSkipsUnchangedNotesAndReceivesANewerPublication() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        AtomicReference<Object> displayed = new AtomicReference<>();
        onNotebook(activity -> displayed.set(readField(activity, "project")));
        refreshLocalIndex();
        onNotebook(activity -> assertSame(displayed.get(), readField(activity, "project")));
        new ProjectStore(context).updateEntry(projectUri, "entry-2", "Published elsewhere", null);
        refreshLocalIndex();
        awaitRecentTitle("Published elsewhere");
        onNotebook(activity -> assertNotSame(displayed.get(), readField(activity, "project")));
    }

    @Test public void localRefreshVerifiesTheProviderAfterAFailedCacheWrite() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        File unavailableCache = new File(fixtureRoot, "unavailable-cache");
        assertTrue(unavailableCache.createNewFile());
        ProjectStore writer = new ProjectStore(new ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getCacheDir() { return unavailableCache; }
        });
        writer.updateEntry(projectUri, "entry-2", "Verified after cache failure", null);
        assertTrue(store.cacheNeedsRefresh(projectUri));
        refreshLocalIndex();
        awaitRecentTitle("Verified after cache failure");
        assertFalse(store.cacheNeedsRefresh(projectUri));
        assertEquals("Verified after cache failure", store.readCachedProject(projectUri)
                .getJSONArray("entries").getJSONObject(2).getString("title"));
    }

    @Test public void coldOpenCannotAttachQueuedAudioToAReplacementNotebookInTheSameFolder() throws Exception {
        String originalId = store.knownProjectId(projectUri);
        String replacementId = UUID.randomUUID().toString();
        byte[] replacement = store.readProject(projectUri).put("id", replacementId)
                .toString().getBytes(StandardCharsets.UTF_8);
        File directory = new File(fixtureRoot, "Native capture integration");
        Files.write(new File(directory, "index.json").toPath(), replacement);
        Files.write(new File(directory, "index.pending.json").toPath(), replacement);
        String key = ProjectArchive.hex(ProjectArchive.sha256().digest(projectUri.toString().getBytes(StandardCharsets.UTF_8)));
        Files.delete(new File(context.getCacheDir(), "project-index/" + key + ".json").toPath());
        CountDownLatch resumeIo = new CountDownLatch(1);
        AtomicReference<java.util.concurrent.Future<Boolean>> barrier = new AtomicReference<>();
        File clip;
        try (var observer = new MainActivityStateObserver(context, saved -> {}, activity -> {
            ExecutorService io = (ExecutorService) readField(activity, "io");
            barrier.set(io.submit(() -> resumeIo.await(20, TimeUnit.SECONDS)));
        })) {
            notebook = ActivityScenario.launch(MainActivity.class);
            await("the initial publication check settles", 10_000, () -> !ProjectPublisher.snapshot().running);
            clip = interruptedPhoneClip("older-notebook", false);
            File journal = new File(clip.getPath() + ".json");
            JSONObject queued = new JSONObject(new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8));
            assertEquals(originalId, queued.getString("projectId"));
            queued.put("finalized", true).put("status", "complete").put("endedAtMs", INTERRUPTED_START + 6218);
            Files.write(journal.toPath(), queued.toString().getBytes(StandardCharsets.UTF_8));
            assertEquals(1, store.pendingEntries(projectUri).length());
            refreshLocalIndex();
            onNotebook(activity -> {
                assertNull(readField(activity, "project"));
                assertTrue((Boolean) readField(activity, "projectLoading"));
            });
        } finally { resumeIo.countDown(); }
        assertTrue(barrier.get().get(5, TimeUnit.SECONDS));
        awaitNotebookReady();
        onNotebook(activity -> {
            assertEquals(replacementId, ((JSONObject) readField(activity, "project")).optString("id"));
            assertTrue("No queued media from the earlier notebook belongs here",
                    ((List<?>) readField(activity, "allNotes")).isEmpty());
        });
        assertTrue(clip.isFile());
        assertEquals(0, store.pendingEntries(projectUri).length());
    }

    @Test public void resumedRowsAndRecentPreviewReflectANewTimeZoneWithoutChangingTheFile() throws Exception {
        java.util.TimeZone original = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
            seedNotes(3);
            notebook = ActivityScenario.launch(MainActivity.class);
            awaitNotebookReady();
            awaitRecentTitle("Trial 2");
            openAllNotesFromRecent();
            onNotebook(activity -> assertTrue(containsText(activity.findViewById(R.id.entry_list), "22:13:22")));
            notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT+04:00"));
            notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
            refreshVerifiedIndex();
            instrumentation.waitForIdleSync();
            onNotebook(activity -> {
                assertTrue("The visible row uses the new time zone",
                        containsText(activity.findViewById(R.id.entry_list), "02:13:22"));
                assertTrue(containsText(activity.findViewById(R.id.recent_note_preview), "02:13:22"));
                assertFalse(containsText(activity.findViewById(R.id.entry_list), "22:13:22"));
            });
        } finally { java.util.TimeZone.setDefault(original); }
    }

    @Test public void verifiedRefreshKeepsVisibleRowsButReadsSameRevisionProviderEdits() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 2");
        openAllNotesFromRecent();
        setNotesQuery("apparatus");
        assertNotesMatch(new String[]{"Trial 2", "Trial 1"}, new String[]{"Trial 0"});
        AtomicReference<View> first = new AtomicReference<>();
        onNotebook(activity -> first.set(((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0)));
        refreshVerifiedIndex();
        onNotebook(activity -> assertSame("An unchanged refresh must preserve the visible row",
                first.get(), ((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0)));
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json");
        JSONObject edited = new JSONObject(new String(Files.readAllBytes(index.toPath()), StandardCharsets.UTF_8));
        edited.getJSONArray("entries").getJSONObject(2).put("title", "Trial 3");
        byte[] updated = edited.toString().getBytes(StandardCharsets.UTF_8);
        assertEquals(index.length(), updated.length);
        Files.write(index.toPath(), updated);
        Files.write(new File(directory, "index.pending.json").toPath(), updated);
        refreshVerifiedIndex();
        assertNotesMatch(new String[]{"Trial 3", "Trial 1"}, new String[]{"Trial 2", "Trial 0"});
    }

    private long refreshVerifiedIndex() throws Exception {
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        long start = SystemClock.elapsedRealtimeNanos();
        onNotebook(activity -> {
            io.set((ExecutorService) readField(activity, "io"));
            BroadcastReceiver receiver = (BroadcastReceiver) readField(activity, "recordingReceiver");
            receiver.onReceive(activity, new Intent(ProjectPublisher.ACTION_MEDIA_SAVED));
            assertTrue((Boolean) readField(activity, "projectLoading"));
        });
        io.get().submit(() -> {}).get(15, TimeUnit.SECONDS);
        onNotebook(activity -> assertFalse((Boolean) readField(activity, "projectLoading")));
        return SystemClock.elapsedRealtimeNanos() - start;
    }

    private long refreshLocalIndex() throws Exception {
        AtomicReference<java.util.concurrent.Future<Long>> complete = new AtomicReference<>();
        onNotebook(activity -> {
            BroadcastReceiver receiver = (BroadcastReceiver) readField(activity, "recordingReceiver");
            ExecutorService local = (ExecutorService) readField(activity, "localIo");
            Intent update = new Intent(AudioTranscriptionJob.ACTION_TRANSCRIPT_UPDATED)
                    .putExtra("projectUri", projectUri.toString());
            long start = SystemClock.elapsedRealtimeNanos();
            receiver.onReceive(activity, update);
            complete.set(local.submit(() -> SystemClock.elapsedRealtimeNanos() - start));
        });
        return complete.get().get(15, TimeUnit.SECONDS);
    }

    @Test public void longNoteBodiesStaySearchableThroughEditsAndFiltering() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        int count = benchmark ? 160 : 12;
        StringBuilder text = new StringBuilder();
        while (text.length() < (benchmark ? 24_000 : 2_000))
            text.append("Bank profile measurement ΔT = 3 °C. Duplicate observations on file.\n");
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var previous = files.readCopy(projectUri);
        JSONObject index = ProjectJson.copyObject(previous.index);
        for (int i = 0; i < count; i++) {
            String time = Instant.ofEpochSecond(1_700_000_000L + i).toString();
            index.getJSONArray("entries").put(new JSONObject().put("createdAt", time).put("id", "log-" + i)
                    .put("text", "Station [" + i + "]\n" + text + "End of transect " + (i == 0 ? "upstream" : "downstream"))
                    .put("textCreatedAt", time).put("textUpdatedAt", time).put("textMetadata", new JSONObject())
                    .put("tags", new JSONArray().put("Bank")).put("media", new JSONArray()));
        }
        index.put("revision", index.getLong("revision") + 1);
        files.writeIndex(projectUri, previous, files.prepare(index));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String newest = "Station [" + (count - 1) + "]";
        awaitRecentTitle(newest);
        if (benchmark) {
            JSONArray refreshed = new JSONArray();
            for (int i = -2; i < 7; i++) {
                long elapsed = refreshLocalIndex();
                if (i >= 0) refreshed.put(elapsed);
            }
            reportTiming("localRefreshNs", refreshed);
            JSONArray verified = new JSONArray(), allocations = new JSONArray();
            for (int i = -1; i < 5; i++) {
                long before = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
                long elapsed = refreshVerifiedIndex();
                long after = Long.parseLong(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated"));
                if (i >= 0) {
                    verified.put(elapsed);
                    allocations.put(after - before);
                }
            }
            reportTiming("verifiedRefreshNs", verified);
            reportTiming("refreshAllocatedBytes", allocations);
        }
        openAllNotesFromRecent();
        if (benchmark) {
            JSONArray samples = new JSONArray();
            for (String query : new String[]{"t", "tr", "tra", "tran", "trans", "transe", "transec", "transect", "TRANSECT ΔT"}) {
                onNotebook(activity -> {
                    EditText search = activity.findViewById(R.id.notes_search);
                    long start = SystemClock.elapsedRealtimeNanos();
                    search.setText(query);
                    samples.put(SystemClock.elapsedRealtimeNanos() - start);
                    assertTrue(containsText(activity.findViewById(R.id.notes_sheet), count + " of " + count));
                });
            }
            reportTiming("startLongSearchNs", new JSONArray().put(samples.remove(0)));
            reportTiming("firstBodySearchNs", new JSONArray().put(samples.remove(0)));
            reportTiming("longSearchNs", samples);
            JSONArray misses = new JSONArray();
            for (String query : new String[]{"xx", "xxy", "xxyy", "xxyyz", "xxyyzz", "🏔", "ΔTX", "bank missing", "#bank upstreamz"}) {
                onNotebook(activity -> {
                    EditText search = activity.findViewById(R.id.notes_search);
                    long start = SystemClock.elapsedRealtimeNanos();
                    search.setText(query);
                    misses.put(SystemClock.elapsedRealtimeNanos() - start);
                });
                assertNotesMatch(new String[]{"No matching notes"}, new String[]{newest});
            }
            reportTiming("startLongMissNs", new JSONArray().put(misses.remove(0)));
            misses.remove(0);
            reportTiming("longMissNs", misses);
        }
        setNotesQuery("tran");
        assertNotesMatch(new String[]{newest}, new String[]{"No matching notes"});
        AtomicReference<View> card = new AtomicReference<>(), empty = new AtomicReference<>();
        onNotebook(activity -> card.set(clickableEntry(activity.findViewById(R.id.entry_list), newest)));
        assertNotNull(card.get());
        setNotesQuery("transect");
        instrumentation.waitForIdleSync();
        onNotebook(activity -> assertSame("Typing through a stable page must keep its live cards", card.get(),
                clickableEntry(activity.findViewById(R.id.entry_list), newest)));
        setNotesQuery("transect ups");
        assertNotesMatch(new String[]{"Station [0]"}, new String[]{newest});
        setNotesQuery("transect upss");
        assertNotesMatch(new String[]{"No matching notes"}, new String[]{"Station [0]"});
        onNotebook(activity -> empty.set(((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0)));
        setNotesQuery("transect upsss");
        instrumentation.waitForIdleSync();
        onNotebook(activity -> assertSame("A longer miss should keep the same message", empty.get(),
                ((ViewGroup) activity.findViewById(R.id.entry_list)).getChildAt(0)));
        setNotesQuery("transect");
        assertNotesMatch(new String[]{newest}, new String[]{"No matching notes"});
        setNotesQuery("  #BANK\tUPSTREAM δT  ");
        assertNotesMatch(new String[]{"Station [0]"}, new String[]{newest});
        store.saveText(projectUri, "log-0", "Updated station\nCalibrated", new JSONObject());
        CaptureUpdates.entrySaved(context, projectUri, "log-0");
        assertNotesMatch(new String[]{"No matching notes"}, new String[]{"Station [0]", newest});
        setNotesQuery("calibrated #bank");
        assertNotesMatch(new String[]{"Updated station"}, new String[]{newest});
        setNotesQuery("");
        assertNotesMatch(new String[]{newest}, new String[]{"Station [0]"});
        onNotebook(activity -> {
            TextView preview = activity.findViewById(R.id.recent_note_preview);
            assertTrue(preview.getText().toString().contains(newest));
            assertTrue("A two-line preview should not copy the full log", preview.length() < text.length());
        });
    }

    @Test public void twoIndexUpdatesBeforeLayoutKeepTheRequestedReadingPosition() throws Exception {
        seedNotes(60);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        onNotebook(activity -> ((ListView) activity.findViewById(R.id.entry_list)).setSelectionFromTop(32, -9));
        assertNotesMatch(new String[]{"Trial 27"}, new String[]{"Trial 59"});
        int[] before = new int[2];
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            clickableEntry(list, "Trial 27").getLocationOnScreen(before);
            try {
                java.lang.reflect.Method discard = MainActivity.class.getDeclaredMethod("discardNoteRows");
                java.lang.reflect.Method render = MainActivity.class.getDeclaredMethod("renderEntries");
                discard.setAccessible(true);
                render.setAccessible(true);
                discard.invoke(activity);
                render.invoke(activity);
                render.invoke(activity);
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        });
        instrumentation.waitForIdleSync();
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            View reading = clickableEntry(list, "Trial 27");
            assertNotNull("The verified load must keep the cached load's requested position", reading);
            int[] after = new int[2];
            reading.getLocationOnScreen(after);
            assertEquals(before[1], after[1], 1);
            list.setSelection(0);
        });
        assertNotesMatch(new String[]{"Trial 59"}, new String[]{"Trial 27"});
        seedNotes(1);
        refreshVerifiedIndex();
        assertNotesMatch(new String[]{"Trial 60"}, new String[]{"Trial 27"});
    }

    @Test public void aQueryResetStillStartsAtTheTopWhenTheIndexRefreshesInTheSameFrame() throws Exception {
        seedNotes(60);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        onNotebook(activity -> ((ListView) activity.findViewById(R.id.entry_list)).setSelectionFromTop(32, -9));
        assertNotesMatch(new String[]{"Trial 27"}, new String[]{"Trial 59"});
        JSONObject refreshed = store.readProject(projectUri);
        onNotebook(activity -> {
            ((EditText) activity.findViewById(R.id.notes_search)).setText("Trial");
            renderUpdatedIndex(activity, refreshed);
        });
        instrumentation.waitForIdleSync();
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            assertEquals(60, list.getCount());
            assertFalse("Changing the query resets the list even if every row matches", list.canScrollVertically(-1));
            assertNotNull(clickableEntry(list, "Trial 59"));
        });
    }

    @Test public void aReplacedVisibleNoteCannotBeOpenedOrEditedBeforeLayout() throws Exception {
        seedNotes(3);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        JSONObject replacement = store.readProject(projectUri);
        replacement.put("revision", replacement.getLong("revision") + 1);
        replacement.getJSONArray("entries").getJSONObject(2)
                .put("createdAt", Instant.ofEpochSecond(1_700_000_300L).toString())
                .put("title", "Replacement observation").put("text", "New measurement");
        onNotebook(activity -> {
            View card = clickableEntry(activity.findViewById(R.id.entry_list), "Trial 2");
            assertNotNull(card);
            renderUpdatedIndex(activity, replacement);
            card.performClick();
            assertNull("An old click must not show the removed note", readField(activity, "entryViewer"));
            card.performLongClick();
            assertNull("An old hold must not edit the replacement", readField(activity, "noteDialog"));
        });
        assertNotesMatch(new String[]{"Replacement observation"}, new String[]{"Trial 2"});
        openEntryFromAllNotes("Replacement observation");
        onEntryViewer(viewer -> {
            assertEquals("New measurement", ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
    }

    private void renderUpdatedIndex(MainActivity activity, JSONObject updated) {
        try {
            java.lang.reflect.Method update = MainActivity.class.getDeclaredMethod("updateProjectIndex", JSONObject.class);
            java.lang.reflect.Method render = MainActivity.class.getDeclaredMethod("renderEntries");
            update.setAccessible(true);
            render.setAccessible(true);
            update.invoke(activity, updated);
            render.invoke(activity);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    @Test public void arrivingNotesCannotRedirectARecentTapButAllowTheSwipe() throws Exception {
        seedNotes(24);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 23");
        for (int i = 24; i <= 26; i++) {
            seedNotes(1);
            JSONObject updated = store.readProject(projectUri);
            boolean queuedClick = i == 25, swipe = i == 26;
            onNotebook(activity -> {
                TouchPath press = recentCardTouch(activity);
                press.send(MotionEvent.ACTION_DOWN, 0, 0);
                if (queuedClick) press.send(MotionEvent.ACTION_UP, 0, 0);
                renderUpdatedIndex(activity, updated);
                if (swipe) press.send(MotionEvent.ACTION_MOVE, 0, -80);
                if (!queuedClick) press.send(MotionEvent.ACTION_UP, 0, swipe ? -80 : 0);
            });
            if (!swipe) {
                instrumentation.waitForIdleSync();
                assertRecentGestureStayedOnRecord();
                awaitRecentTitle("Trial " + i);
            }
        }
        awaitAllNotesVisible();
        assertNotesMatch(new String[]{"Trial 26"}, new String[]{"Trial 0"});
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.close_notes).performClick()));
        awaitNotebookReady();
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertEquals("entry-26", ((JSONObject) readField(viewer, "entry")).optString("id"));
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
    }

    @Test public void aNewNoteOnTheSameDayKeepsThePartlyScrolledCardInPlace() throws Exception {
        seedNotes(24, true);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        int[] before = new int[2];
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            list.scrollListBy(Math.round(12 * activity.getResources().getDisplayMetrics().density));
            assertTrue(list.canScrollVertically(-1));
            assertEquals(0, list.getFirstVisiblePosition());
            View reading = clickableEntry(list, "Trial 23");
            assertNotNull(reading);
            reading.getLocationOnScreen(before);
        });
        seedNotes(1, true);
        refreshVerifiedIndex();
        instrumentation.waitForIdleSync();
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            assertEquals("The new note has loaded", 25, list.getCount());
            View reading = clickableEntry(list, "Trial 23");
            assertNotNull(reading);
            int[] after = new int[2];
            reading.getLocationOnScreen(after);
            assertEquals("Moving the day heading to the new note must not shift the card", before[1], after[1], 1);
            list.setSelection(0);
        });
        assertNotesMatch(new String[]{"Trial 24"}, new String[]{"Trial 0"});
        seedNotes(1, true);
        refreshVerifiedIndex();
        assertNotesMatch(new String[]{"Trial 25"}, new String[]{"Trial 0"});
        onNotebook(activity -> assertFalse("Readers at the top see arrivals immediately",
                activity.findViewById(R.id.entry_list).canScrollVertically(-1)));
    }

    @Test public void recycledCardsOpenAndEditOnlyTheVisibleNote() throws Exception {
        seedNotes(72, true);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            Set<View> initialRows = new java.util.HashSet<>();
            for (int i = 0; i < list.getChildCount(); i++) initialRows.add(list.getChildAt(i));
            boolean recycled = false;
            for (int step = 0; step < 72 && list.canScrollVertically(1); step++) {
                list.scrollListBy(list.getHeight());
                if (list.getFirstVisiblePosition() <= initialRows.size()) continue;
                for (int i = 0; i < list.getChildCount(); i++)
                    if (initialRows.contains(list.getChildAt(i))) recycled = true;
            }
            assertTrue("Scrolling must actually reuse the initial views", recycled);
            assertFalse(list.canScrollVertically(1));
            View oldest = clickableEntry(list, "Trial 0");
            assertNotNull(oldest);
            assertTrue(containsText(oldest, "#bench-0"));
            assertFalse(containsText(list, "#bench-71"));
            assertTrue(oldest.getContentDescription().toString().startsWith("Trial 0, "));
            assertTrue(oldest.getContentDescription().toString().contains("#bench-0"));
            assertTrue(oldest.performLongClick());
        });
        awaitNoteDialog();
        onNoteDialog(dialog -> {
            assertEquals("Trial 0", ((EditText) dialog.findViewById(R.id.note_title_input)).getText().toString());
            assertEquals("only oldest", ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
            dialog.cancel();
        });
        awaitAllNotesVisible();
        instrumentation.waitForIdleSync();
        onNotebook(activity -> {
            View page = activity.findViewById(R.id.capture_pages);
            View card = clickableEntry(activity.findViewById(R.id.entry_list), "Trial 0");
            assertNotNull(card);
            Rect bounds = new Rect();
            assertTrue(card.getGlobalVisibleRect(bounds));
            int[] origin = new int[2];
            page.getLocationOnScreen(origin);
            TouchPath tap = new TouchPath(page, bounds.centerX() - origin[0], bounds.centerY() - origin[1]);
            tap.send(MotionEvent.ACTION_DOWN, 0, 0);
            tap.send(MotionEvent.ACTION_UP, 0, 0);
        });
        awaitEntryViewer();
        onEntryViewer(viewer -> {
            assertEquals("entry-0", ((JSONObject) readField(viewer, "entry")).optString("id"));
            assertEquals("only oldest", ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
    }

    @Test public void longNotebookKeepsItsReadingPositionAndOnlyHoldsNearbyCards() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        int count = benchmark ? 1000 : 160;
        seedNotes(count);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial " + (count - 1));
        openAllNotesFromRecent();
        long start = SystemClock.elapsedRealtimeNanos();
        await("the oldest observation is fully visible", 45_000, () -> {
            AtomicBoolean reached = new AtomicBoolean();
            onNotebook(activity -> {
                ListView scroll = activity.findViewById(R.id.entry_list);
                if (scroll.canScrollVertically(1)) scroll.setSelectionFromTop(scroll.getCount() - 1, 0);
                View oldest = clickableEntry(scroll, "Trial 0");
                Rect card = new Rect();
                reached.set(oldest != null && oldest.getGlobalVisibleRect(card) && card.height() == oldest.getHeight());
            });
            return reached.get();
        });
        long traversal = SystemClock.elapsedRealtimeNanos() - start;
        instrumentation.waitForIdleSync();
        int[] initial = new int[2];
        AtomicInteger rows = new AtomicInteger(), views = new AtomicInteger();
        onNotebook(activity -> {
            ViewGroup list = activity.findViewById(R.id.entry_list);
            rows.set(list.getChildCount());
            views.set(viewCount(list));
            View oldest = clickableEntry(list, "Trial 0");
            assertNotNull(oldest);
            oldest.getLocationOnScreen(initial);
        });
        JSONArray refresh = new JSONArray();
        for (int i = 0; i < (benchmark ? 5 : 1); i++) {
            store.saveText(projectUri, "new-" + i, "New arrival " + i, new JSONObject(), new JSONArray());
            refresh.put(refreshVerifiedIndex());
            instrumentation.waitForIdleSync();
        }
        int[] after = new int[2];
        onNotebook(activity -> {
            ViewGroup list = activity.findViewById(R.id.entry_list);
            View oldest = clickableEntry(list, "Trial 0");
            if (oldest != null) oldest.getLocationOnScreen(after);
        });
        if (benchmark) {
            reportTiming("deepTraversalNs", new JSONArray().put(traversal));
            reportTiming("deepRefreshNs", refresh);
            reportTiming("deepRowsBenchmark", new JSONArray().put(rows.get()).put(views.get()).put(initial[1]).put(after[1]));
        }
        assertEquals("An arriving note must not move the note being read", initial[1], after[1], 1);
        assertTrue("Only rows near the viewport should retain views, found " + rows.get(), rows.get() < count / 2);
        notebook.recreate();
        awaitAllNotesVisible();
        assertNotesMatch(new String[]{"Trial 0"}, new String[]{"New arrival 0"});
        onNotebook(activity -> {
            View oldest = clickableEntry(activity.findViewById(R.id.entry_list), "Trial 0");
            assertNotNull(oldest);
            oldest.getLocationOnScreen(after);
            assertEquals("Recreating the activity keeps the reading position", initial[1], after[1], 1);
        });
        openEntryFromAllNotes("Trial 0");
        onEntryViewer(viewer -> {
            assertEquals("only oldest", ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
        setNotesQuery("New arrival 0");
        assertNotesMatch(new String[]{"New arrival 0"}, new String[]{"Trial 0"});
        assertOnlyNote("new-0");
    }

    private int viewCount(View node) {
        int count = 1;
        if (node instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) count += viewCount(group.getChildAt(i));
        return count;
    }

    @Test public void longNotebookRendersOnDemandAndSearchesEveryNote() throws Exception {
        boolean benchmark = "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteBenchmark"));
        int count = benchmark ? 1000 : 80;
        seedNotes(count);
        if (benchmark) {
            WorkingProjectFiles folder = new WorkingProjectFiles(store);
            JSONArray samples = new JSONArray();
            for (int i = -2; i < 7; i++) {
                long start = SystemClock.elapsedRealtimeNanos();
                JSONObject index = folder.read(projectUri);
                long elapsed = SystemClock.elapsedRealtimeNanos() - start;
                assertEquals(count, index.getJSONArray("entries").length());
                if (i >= 0) samples.put(elapsed);
            }
            reportTiming("readFolderNs", samples);
            JSONArray cachedReads = new JSONArray();
            for (int i = -2; i < 7; i++) {
                long start = SystemClock.elapsedRealtimeNanos();
                JSONObject index = store.readProject(projectUri);
                long elapsed = SystemClock.elapsedRealtimeNanos() - start;
                assertEquals(count, index.getJSONArray("entries").length());
                if (i >= 0) cachedReads.put(elapsed);
            }
            reportTiming("readProjectNs", cachedReads);
            assertEquals(count, store.readCachedProject(projectUri).getJSONArray("entries").length());
        }
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial " + (count - 1));
        AtomicInteger hiddenChildren = new AtomicInteger();
        onNotebook(activity -> hiddenChildren.set(((ViewGroup) activity.findViewById(R.id.entry_list)).getChildCount()));
        openAllNotesFromRecent();
        if (benchmark) {
            JSONArray samples = new JSONArray();
            for (int i = -2; i < 7; i++) {
                String query = i % 2 == 0 ? "trial" : "tria";
                onNotebook(activity -> {
                    EditText search = activity.findViewById(R.id.notes_search);
                    long start = SystemClock.elapsedRealtimeNanos();
                    search.setText(query);
                    samples.put(SystemClock.elapsedRealtimeNanos() - start);
                    assertTrue(containsText(activity.findViewById(R.id.notes_sheet), count + " of " + count));
                });
            }
            samples.remove(0);
            samples.remove(0);
            reportTiming("setSearchNs", samples);
            setNotesQuery("");
            if ("true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteUniqueTags"))) {
                JSONArray taps = new JSONArray();
                for (int i = -2; i < 7; i++) {
                    onNotebook(activity -> {
                        View chip = describedView(activity.findViewById(R.id.notes_sheet), "Filter tag bench-0");
                        assertNotNull(chip);
                        long start = SystemClock.elapsedRealtimeNanos();
                        assertTrue(chip.performClick());
                        taps.put(SystemClock.elapsedRealtimeNanos() - start);
                    });
                }
                taps.remove(0);
                taps.remove(0);
                reportTiming("tagTapNs", taps);
                assertNotesMatch(new String[]{"Trial 0"}, new String[]{"Trial 1"});
                onNotebook(activity -> assertTrue(activity.findViewById(R.id.clear_note_filters).performClick()));
            }
        }
        assertEquals("Record should not eagerly inflate hidden history", 0, hiddenChildren.get());
        instrumentation.waitForIdleSync();
        onNotebook(activity -> {
            ViewGroup list = activity.findViewById(R.id.entry_list);
            assertTrue(list.getChildCount() < count);
            assertTrue(containsText(list, "Trial " + (count - 1)));
            assertFalse(containsText(list, "Trial 0"));
        });
        setNotesQuery("only oldest");
        assertNotesMatch(new String[]{"Trial 0"}, new String[]{"Trial 1"});
        assertOnlyNote("entry-0");
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.clear_note_filters).performClick()));
        assertNotesMatch(new String[]{"Trial " + (count - 1)}, new String[]{"Trial 0"});
        CountDownLatch atEnd = new CountDownLatch(1);
        AtomicInteger visited = new AtomicInteger();
        onNotebook(activity -> {
            ListView scroll = activity.findViewById(R.id.entry_list);
            scroll.postOnAnimation(new Runnable() {
                @Override public void run() {
                    if (!scroll.isShown() || scroll.getFirstVisiblePosition() > visited.get()) {
                        atEnd.countDown();
                        return;
                    }
                    visited.set(scroll.getLastVisiblePosition() + 1);
                    if (!scroll.canScrollVertically(1)) {
                        atEnd.countDown();
                        return;
                    }
                    scroll.scrollListBy(scroll.getHeight());
                    scroll.postOnAnimation(this);
                }
            });
        });
        assertTrue("The oldest card becomes reachable through normal scrolling", atEnd.await(15, TimeUnit.SECONDS));
        assertEquals("No entries skipped during traversal", count, visited.get());
        onNotebook(activity -> {
            ListView scroll = activity.findViewById(R.id.entry_list);
            View oldest = clickableEntry(scroll, "Trial 0");
            Rect viewport = new Rect(), card = new Rect();
            assertTrue(oldest != null && scroll.getGlobalVisibleRect(viewport)
                    && oldest.getGlobalVisibleRect(card) && card.intersect(viewport));
        });
        openEntryFromAllNotes("Trial 0");
        onEntryViewer(viewer -> {
            assertEquals("only oldest", ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
        onNotebook(activity -> {
            ((ListView) activity.findViewById(R.id.entry_list)).setSelection(0);
            assertTrue(activity.findViewById(R.id.close_notes).performClick());
        });
        awaitNotebookReady();
        openAllNotesFromRecent();
        onNotebook(activity -> {
            ViewGroup list = activity.findViewById(R.id.entry_list);
            assertTrue(containsText(list, "Trial " + (count - 1)));
            assertFalse("Reopening at the top must not rebuild the full history", containsText(list, "Trial 0"));
        });
    }

    @Test public void largeTagCollectionsLoadOnScrollAndKeepTheSelectedFilterReachable() throws Exception {
        seedNotes(100, true);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Trial 99");
        openAllNotesFromRecent();
        onNotebook(activity -> {
            ViewGroup tags = (ViewGroup) readField(activity, "tagFilters");
            assertTrue("Do not create a button for every tag on open", tags.getChildCount() < 100);
            assertNotNull(describedView(tags, "Filter tag bench-0"));
        });
        scrollToLastTag();
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.close_notes).performClick()));
        awaitNotebookReady();
        onNotebook(activity -> {
            ViewGroup tags = (ViewGroup) readField(activity, "tagFilters");
            assertTrue("Leaving All notes must release offscreen tag buttons", tags.getChildCount() < 100);
        });
        seedNotes(1, true);
        refreshVerifiedIndex();
        onNotebook(activity -> {
            ViewGroup tags = (ViewGroup) readField(activity, "tagFilters");
            assertEquals("A hidden dirty tag row should not retain stale controls", 0, tags.getChildCount());
        });
        openAllNotesFromRecent();
        scrollToLastTag();
        onNotebook(activity -> assertTrue(describedView(activity.findViewById(R.id.notes_sheet),
                "Filter tag bench-99").performClick()));
        assertNotesMatch(new String[]{"Trial 99"}, new String[]{"Trial 98"});
        assertOnlyNote("entry-99");
        notebook.recreate();
        assertNotesMatch(new String[]{"Trial 99"}, new String[]{"Trial 98"});
        assertOnlyNote("entry-99");
        onNotebook(activity -> {
            View tag = describedView(activity.findViewById(R.id.notes_sheet), "Filter tag bench-99");
            assertNotNull(tag);
            assertTrue(tag.isSelected());
            assertTrue(tag.getGlobalVisibleRect(new Rect()));
            assertTrue(activity.findViewById(R.id.clear_note_filters).performClick());
        });
        assertNotesMatch(new String[]{"Trial 100", "Trial 99", "Trial 98"}, new String[]{});
    }

    private void scrollToLastTag() throws Exception {
        await("scroll to the last tag", 10_000, () -> {
            AtomicBoolean reached = new AtomicBoolean();
            onNotebook(activity -> {
                ViewGroup tags = (ViewGroup) readField(activity, "tagFilters");
                View scroll = (View) tags.getParent();
                scroll.scrollTo(tags.getWidth(), 0);
                View tag = describedView(tags, "Filter tag bench-99");
                Rect viewport = new Rect(), visible = new Rect();
                reached.set(tag != null && scroll.getGlobalVisibleRect(viewport)
                        && tag.getGlobalVisibleRect(visible) && visible.intersect(viewport));
            });
            return reached.get();
        });
    }

    private void seedNotes(int count) throws Exception {
        seedNotes(count, "true".equals(InstrumentationRegistry.getArguments().getString("fieldnoteUniqueTags")));
    }

    private void seedNotes(int count, boolean uniqueTags) throws Exception {
        seedNotes(projectUri, count, uniqueTags);
    }

    private void seedNotes(Uri project, int count, boolean uniqueTags) throws Exception {
        WorkingProjectFiles files = new WorkingProjectFiles(store);
        var previous = files.readCopy(project);
        JSONObject index = ProjectJson.copyObject(previous.index);
        JSONArray entries = index.getJSONArray("entries");
        int start = entries.length();
        for (int i = start; i < start + count; i++) {
            String time = Instant.ofEpochSecond(1_700_000_000L + i).toString();
            entries.put(new JSONObject().put("id", "entry-" + i).put("createdAt", time)
                    .put("title", "Trial " + i).put("text", i == 0 ? "only oldest" : "Apparatus observation")
                    .put("textCreatedAt", time).put("textUpdatedAt", time).put("textMetadata", new JSONObject())
                    .put("tags", new JSONArray().put(uniqueTags ? "bench-" + i : "bench")).put("media", new JSONArray()));
        }
        index.put("revision", index.getLong("revision") + 1);
        files.writeIndex(project, previous, files.prepare(index));
    }

    private void reportTiming(String name, JSONArray samples) {
        Bundle result = new Bundle();
        result.putString(name, samples.toString());
        instrumentation.sendStatus(0, result);
    }

    @Test public void notesPullDownDismissesOnlyWhenStartedAtTopAndReleased() throws Exception {
        JSONObject metadata = MetadataCollector.snapshot(context);
        for (int i = 0; i < 16; i++)
            store.saveText(projectUri, UUID.randomUUID().toString(),
                    "Scroll fixture note " + i + "\nA saved observation for native scrolling coverage.", metadata);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openAllNotesFromRecent();
        await("the seeded list has a measured scrollable native viewport", 5_000, () -> {
            AtomicBoolean measured = new AtomicBoolean();
            onNotebook(activity -> {
                ListView scroll = activity.findViewById(R.id.entry_list);
                measured.set(scroll != null && scroll.getHeight() > 0 && scroll.getChildCount() > 0
                        && scroll.canScrollVertically(1));
            });
            return measured.get();
        });
        onNotebook(activity -> {
            ListView scroll = activity.findViewById(R.id.entry_list);
            assertNotNull(scroll);
            assertTrue("The fixture contains enough real rows to scroll", scroll.canScrollVertically(1));
            assertFalse(scroll.canScrollVertically(-1));
            TouchPath gesture = notesRowTouch(activity);
            gesture.send(MotionEvent.ACTION_DOWN, 0, 0);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 20);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 96);
            assertTrue("Pulling down does not dismiss before release", activity.findViewById(R.id.close_notes).isShown());
            gesture.send(MotionEvent.ACTION_CANCEL, 0, 96);
        });
        instrumentation.waitForIdleSync();
        awaitAllNotesVisible();
        onNotebook(activity -> {
            assertNull("A cancelled pull must cancel the row's click", readField(activity, "entryViewer"));
            assertNull(readField(activity, "noteDialog"));
            ListView scroll = activity.findViewById(R.id.entry_list);
            scroll.scrollListBy(Math.round(48 * activity.getResources().getDisplayMetrics().density));
            int initialScroll = -scroll.getChildAt(0).getTop();
            assertTrue("The normal-scroll gesture begins below the top", initialScroll > 0);
            TouchPath gesture = notesRowTouch(activity);
            gesture.send(MotionEvent.ACTION_DOWN, 0, 0);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 20);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 96);
            gesture.send(MotionEvent.ACTION_UP, 0, 96);
            assertTrue("A downward drag begun below the top scrolls the actual list", -scroll.getChildAt(0).getTop() < initialScroll);
            assertTrue("Reaching the top during a normal drag must not dismiss the list",
                    activity.findViewById(R.id.close_notes).isShown());
        });
        instrumentation.waitForIdleSync();
        awaitAllNotesVisible();
        onNotebook(activity -> {
            assertNull("Normal scrolling must not open an entry", readField(activity, "entryViewer"));
            ListView scroll = activity.findViewById(R.id.entry_list);
            assertFalse(scroll.canScrollVertically(-1));
            TouchPath gesture = notesRowTouch(activity);
            gesture.send(MotionEvent.ACTION_DOWN, 0, 0);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 20);
            gesture.send(MotionEvent.ACTION_MOVE, 0, 96);
            assertTrue(activity.findViewById(R.id.close_notes).isShown());
            gesture.send(MotionEvent.ACTION_UP, 0, 96);
        });
        awaitNotebookReady();
        assertCapturePageOnly();
        assertEquals(Stage.RESUMED, notebookStage());
        assertFalse(RecordingService.isBusy());
        assertEquals("Scrolling and dismissal do not alter saved notes", 16,
                store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void heldRightVideoAndNarrationBothFinishOnFingerRelease() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("narration starts before the video gesture", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0));
        awaitInlineVideoRecording();
        assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
        assertEquals(started.startedAt, RecordingService.snapshot().startedAt);
        assertEquals(ownedEntryId, RecordingService.snapshot().entryId);
        assertFalse("Starting linked video must not implicitly lock held narration", RecordingService.snapshot().locked);
        SystemClock.sleep(1600); // Real native encoder samples, independent of the narration file.
        assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
        assertEquals(started.startedAt, RecordingService.snapshot().startedAt);
        onNotebook(activity -> assertTrue("Video continues until the held finger is released",
                ((InlineCamera) readField(activity, "inlineCamera")).isRecording()));
        long elapsedBeforeRelease = RecordingService.snapshot().elapsedMs();
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 120, 0));
        await("finger release stops both native recording owners", 20_000,
                () -> recordingState(RecordingService.State.IDLE) && inlineCameraIdle());
        awaitPublishedMedia(1, 0, 1);
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(2, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio");
        JSONObject video = findMedia(index, "video");
        assertNotNull(audio);
        assertNotNull(video);
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedBeforeRelease);
        assertTrue("Video must include the span captured while held", video.getLong("durationMs") >= 1500);
        assertTrue(Instant.parse(video.getString("startedAt")).toEpochMilli() > started.startedAt);
        Uri videoUri = store.mediaUri(projectUri, video.getString("path"));
        assertEncodedVideo(videoUri);
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(context, videoUri);
            assertNotEquals("Separate narration owns the microphone; linked video must not contend for it", "yes",
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
        } finally { reader.release(); }
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertEquals(projectUri, new ProjectStore(context).currentProject());
    }

    @Test public void releasingLockedVideoGestureSavesOnlyVideoUntilNarrationIsTapped() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("narration starts before the explicit upward lock", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, -140);
            recordTouch.send(MotionEvent.ACTION_UP, 0, -140);
        });
        await("explicit upward gesture keeps narration locked after release", 5_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().locked);
        awaitMicrophoneAtHome();
        // Exit an initial right gesture during preparation; this must not stop locked narration or open an error dialog.
        onNotebook(activity -> {
            beginRecordTouch(activity);
            recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0);
            assertTrue(((InlineCamera) readField(activity, "inlineCamera")).isBusy());
            recordTouch.send(MotionEvent.ACTION_MOVE, 40, 0);
            recordTouch.send(MotionEvent.ACTION_UP, 40, 0);
        });
        await("leaving a preparing video releases its camera job", 20_000, this::inlineCameraIdle);
        assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
        assertTrue(RecordingService.snapshot().locked);
        assertEquals(started.startedAt, RecordingService.snapshot().startedAt);
        assertEquals(ownedEntryId, RecordingService.snapshot().entryId);
        assertEquals("Cancelled preparation creates no fabricated video entry", 0,
                mediaOfKind(store.readProject(projectUri), "video").length());
        await("silent preparation cancellation leaves the notebook window focused", 5_000, () -> {
            AtomicBoolean focused = new AtomicBoolean();
            onNotebook(activity -> focused.set(activity.hasWindowFocus()));
            return focused.get();
        });
        awaitNotebookReady();
        awaitMicrophoneAtHome();
        onNotebook(activity -> {
            beginRecordTouch(activity);
            recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0);
        });
        awaitInlineVideoRecording();
        SystemClock.sleep(1600);
        assertEquals(RecordingService.State.RECORDING, RecordingService.snapshot().state);
        assertTrue(RecordingService.snapshot().locked);
        onNotebook(activity -> assertTrue(((InlineCamera) readField(activity, "inlineCamera")).isRecording()));
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 120, 0));
        await("rightward finger release saves video without ending locked narration", 20_000,
                () -> inlineCameraIdle() && mediaOfKind(store.readProject(projectUri), "video").length() == 1);
        RecordingService.Snapshot afterRelease = RecordingService.snapshot();
        assertEquals(RecordingService.State.RECORDING, afterRelease.state);
        assertTrue(afterRelease.locked);
        assertEquals(ownedEntryId, afterRelease.entryId);
        assertEquals(started.startedAt, afterRelease.startedAt);
        long elapsedAfterRelease = afterRelease.elapsedMs();
        await("locked narration continues after the released video finishes", 5_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= elapsedAfterRelease + 400);
        JSONObject beforeStop = store.readProject(projectUri);
        assertEquals(0, mediaOfKind(beforeStop, "audio").length());
        JSONObject originalVideo = findMedia(beforeStop, "video");
        assertEncodedVideo(store.mediaUri(projectUri, originalVideo.getString("path")));
        awaitNotebookReady();
        quickRecordGesture(0, 0);
        await("a separate tap finishes the locked narration", 20_000,
                () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 0, 1);
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(2, entry.getJSONArray("media").length());
        JSONObject video = findMedia(index, "video");
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(audio);
        assertEquals(originalVideo.getString("path"), video.getString("path"));
        assertEquals(originalVideo.getString("startedAt"), video.getString("startedAt"));
        assertEquals(originalVideo.getString("endedAt"), video.getString("endedAt"));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedAfterRelease + 400);
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertEquals(projectUri, new ProjectStore(context).currentProject());
    }

    @Test public void leavingAndReenteringVideoZoneCreatesTwoClipsWithinOneNarration() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held narration starts before entering the video zone", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0));
        awaitInlineVideoRecording();
        SystemClock.sleep(1600);
        assertHeldNarration(started);
        long firstExitElapsed = RecordingService.snapshot().elapsedMs();
        // 40 dp has left the 112 dp video zone but has not reached the fixed 28 dp rearm center.
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 40, 0));
        await("leaving the right zone saves clip one while narration stays active", 20_000,
                () -> mediaOfKind(store.readProject(projectUri), "video").length() == 1 && inlineCameraIdle());
        assertHeldNarration(started);
        await("narration advances after video-zone exit", 5_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= firstExitElapsed + 400);
        JSONObject firstClip = mediaOfKind(store.readProject(projectUri), "video").getJSONObject(0);
        assertEncodedVideo(store.mediaUri(projectUri, firstClip.getString("path")));
        awaitNotebookReady();
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0);
            assertFalse("Leaving the zone alone does not rearm another video activation",
                    ((InlineCamera) readField(activity, "inlineCamera")).isBusy());
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 0);
            assertEquals(0f, ((GestureGuideView) readField(activity, "gestureGuide")).getApproachProgress(), .01f);
            recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0);
        });
        awaitInlineVideoRecording();
        assertHeldNarration(started);
        SystemClock.sleep(1600);
        onNotebook(activity -> assertTrue("Re-entering after center starts a second actual video recorder",
                ((InlineCamera) readField(activity, "inlineCamera")).isRecording()));
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 40, 0));
        await("second zone exit commits a second independent clip", 20_000,
                () -> mediaOfKind(store.readProject(projectUri), "video").length() == 2 && inlineCameraIdle());
        assertHeldNarration(started);
        JSONObject beforeRelease = store.readProject(projectUri);
        assertEquals("Both clips remain linked to the still-active narration entry", 1,
                beforeRelease.getJSONArray("entries").length());
        assertEquals(ownedEntryId, beforeRelease.getJSONArray("entries").getJSONObject(0).getString("id"));
        assertEquals("Narration is still open rather than split into an intermediate audio file", 0,
                mediaOfKind(beforeRelease, "audio").length());
        JSONArray captured = mediaOfKind(beforeRelease, "video");
        JSONObject secondClip = captured.getJSONObject(1);
        assertEquals(firstClip.getString("path"), captured.getJSONObject(0).getString("path"));
        assertEquals(firstClip.getString("startedAt"), captured.getJSONObject(0).getString("startedAt"));
        assertEquals(firstClip.getString("endedAt"), captured.getJSONObject(0).getString("endedAt"));
        assertNotEquals(firstClip.getString("path"), secondClip.getString("path"));
        assertTrue(Instant.parse(secondClip.getString("startedAt")).isAfter(Instant.parse(firstClip.getString("endedAt"))));
        assertEncodedVideo(store.mediaUri(projectUri, secondClip.getString("path")));
        long elapsedBeforeRelease = RecordingService.snapshot().elapsedMs();
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 40, 0));
        await("final finger release saves the one continuous narration original", 20_000,
                () -> recordingState(RecordingService.State.IDLE) && inlineCameraIdle());
        awaitPublishedMedia(1, 0, 2);
        ProjectStore reopened = new ProjectStore(context);
        assertEquals(projectUri, reopened.currentProject());
        JSONObject index = reopened.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(3, entry.getJSONArray("media").length());
        JSONArray clips = mediaOfKind(index, "video");
        assertEquals(2, clips.length());
        assertEquals(firstClip.getString("path"), clips.getJSONObject(0).getString("path"));
        assertEquals(firstClip.getString("endedAt"), clips.getJSONObject(0).getString("endedAt"));
        assertEquals(secondClip.getString("path"), clips.getJSONObject(1).getString("path"));
        assertEquals(secondClip.getString("endedAt"), clips.getJSONObject(1).getString("endedAt"));
        assertEquals(1, mediaOfKind(index, "audio").length());
        JSONObject audio = findMedia(index, "audio");
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedBeforeRelease);
        Uri narration = reopened.mediaUri(projectUri, audio.getString("path"));
        assertEncodedAudio(narration);
        assertTrue("One encoded audio original spans both video clips and the gap between them",
                lastAudioSampleTimeMs(narration) >= elapsedBeforeRelease - 500);
    }

    @Test public void batchedVideoToPhotoDuringFinalizationKeepsOneContinuousNarration() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("narration starts before the video-to-photo sequence", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0));
        awaitInlineVideoRecording();
        SystemClock.sleep(1600);
        assertHeldNarration(started);
        onNotebook(activity -> {
            recordTouch.sendBatchedMove(0, 0, -120, 0);
            assertTrue("The regression requests a photo while video finalization is still pending",
                    ((InlineCamera) readField(activity, "inlineCamera")).isBusy());
        });
        await("the immediate left activation saves a JPEG after the MP4", 30_000, () -> {
            assertHeldNarration(started);
            JSONObject index = store.readProject(projectUri);
            return mediaOfKind(index, "video").length() == 1
                    && mediaOfKind(index, "photo").length() == 1 && inlineCameraIdle();
        });
        long elapsedAfterCaptures = RecordingService.snapshot().elapsedMs();
        await("narration continues after both linked captures finish", 5_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= elapsedAfterCaptures + 400);
        assertHeldNarration(started);
        JSONObject beforeRelease = store.readProject(projectUri);
        assertEquals(1, beforeRelease.getJSONArray("entries").length());
        assertEquals(ownedEntryId, beforeRelease.getJSONArray("entries").getJSONObject(0).getString("id"));
        assertEquals("The narration stays open through the media transition", 0, mediaOfKind(beforeRelease, "audio").length());
        JSONObject originalVideo = findMedia(beforeRelease, "video");
        JSONObject originalPhoto = findMedia(beforeRelease, "photo");
        assertEncodedVideo(store.mediaUri(projectUri, originalVideo.getString("path")));
        assertRealJpeg(store.mediaUri(projectUri, originalPhoto.getString("path")));
        long elapsedBeforeRelease = RecordingService.snapshot().elapsedMs();
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, -120, 0));
        await("release saves the original narration after video and photo", 20_000,
                () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 1, 1);
        ProjectStore reopened = new ProjectStore(context);
        assertEquals(projectUri, reopened.currentProject());
        JSONObject index = reopened.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(3, entry.getJSONArray("media").length());
        assertEquals(1, mediaOfKind(index, "audio").length());
        assertEquals(1, mediaOfKind(index, "video").length());
        assertEquals(1, mediaOfKind(index, "photo").length());
        JSONObject video = findMedia(index, "video");
        JSONObject photo = findMedia(index, "photo");
        assertEquals(originalVideo.getString("path"), video.getString("path"));
        assertEquals(originalVideo.getString("startedAt"), video.getString("startedAt"));
        assertEquals(originalVideo.getString("endedAt"), video.getString("endedAt"));
        assertEquals(originalPhoto.getString("path"), photo.getString("path"));
        assertEquals(originalPhoto.getString("startedAt"), photo.getString("startedAt"));
        JSONObject audio = findMedia(index, "audio");
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedBeforeRelease);
        Uri narration = reopened.mediaUri(projectUri, audio.getString("path"));
        assertEncodedAudio(narration);
        assertTrue("The encoded original spans the video-to-photo transition",
                lastAudioSampleTimeMs(narration) >= elapsedBeforeRelease - 500);
    }

    @Test public void batchedVideoToTextDuringFinalizationKeepsTheLinkedCapture() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("narration starts before the video-to-text sequence", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0));
        awaitInlineVideoRecording();
        SystemClock.sleep(1600);
        assertHeldNarration(started);
        onNotebook(activity -> {
            recordTouch.sendBatchedMove(0, 0, 0, 120);
            assertTrue("Text is requested before the video job finishes saving",
                    ((InlineCamera) readField(activity, "inlineCamera")).isBusy());
            recordTouch.send(MotionEvent.ACTION_UP, 0, 120);
        });
        awaitNoteDialog();
        RecordingService.Snapshot writing = RecordingService.snapshot();
        assertEquals(RecordingService.State.RECORDING, writing.state);
        assertEquals(started.startedAt, writing.startedAt);
        assertEquals(ownedEntryId, writing.entryId);
        String text = "Video transition note\nThe next observation is linked while narration continues.";
        onNoteDialog(dialog -> ((EditText) dialog.findViewById(R.id.note_text_input)).setText(text));
        long elapsedAtEditor = writing.elapsedMs();
        await("narration continues while writing after video-zone exit", 5_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= elapsedAtEditor + 500);
        long elapsedAtSubmit = RecordingService.snapshot().elapsedMs();
        saveNote(null, text);
        await("text submission completes linked audio and video originals", 30_000,
                () -> recordingState(RecordingService.State.IDLE) && inlineCameraIdle());
        awaitPublishedMedia(1, 0, 1);
        ProjectStore reopened = new ProjectStore(context);
        assertEquals(projectUri, reopened.currentProject());
        JSONObject index = reopened.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(text, entry.getString("text"));
        assertEquals(2, entry.getJSONArray("media").length());
        assertEquals(1, mediaOfKind(index, "video").length());
        assertEquals(1, mediaOfKind(index, "audio").length());
        JSONObject video = findMedia(index, "video");
        JSONObject audio = findMedia(index, "audio");
        assertEncodedVideo(reopened.mediaUri(projectUri, video.getString("path")));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedAtSubmit);
        Uri narration = reopened.mediaUri(projectUri, audio.getString("path"));
        assertEncodedAudio(narration);
        assertTrue(lastAudioSampleTimeMs(narration) >= elapsedAtSubmit - 500);
        assertFalse(audio.getJSONObject("metadata").has("pauseReason"));
    }

    @Test public void standaloneTextUsesDefaultMetadataAndRecentLongPressEditsPersist() throws Exception {
        assertFalse("The default must be exercised without an explicit opt-in", preferences.contains("metadata_enabled"));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        String originalText = "Apparatus alignment\nReference mark is level with the sensor.";
        quickRecordGesture(0, 120);
        awaitNoteDialog();
        onNoteDialog(dialog -> assertNull("New text can be saved without a naming step",
                dialog.findViewById(R.id.note_title_input)));
        assertNoRecordingFor(300);
        saveNote(null, originalText);
        JSONObject original = awaitTextEntry(originalText);
        assertEquals("A standalone text entry has no fabricated media", 0, original.getJSONArray("media").length());
        assertDefaultMetadata(original.getJSONObject("textMetadata"));
        String entryId = original.getString("id");
        String createdAt = original.getString("createdAt");
        String textCreatedAt = original.getString("textCreatedAt");
        String metadata = original.getJSONObject("textMetadata").toString();
        awaitRecentTitle("Apparatus alignment");
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertEquals(originalText, ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertNull("Valid text has no empty-media placeholder", viewer.findViewById(EntryViewer.PHOTO_ID));
            assertFalse(containsText(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID), "No saved media"));
            assertNull(readField(viewer, "metadataDialog"));
            assertTrue(viewer.findViewById(EntryViewer.TEXT_METADATA_BUTTON_ID).performClick());
        });
        awaitMetadataDialog();
        onEntryViewer(viewer -> {
            AlertDialog details = (AlertDialog) readField(viewer, "metadataDialog");
            TextView text = details.findViewById(EntryViewer.METADATA_CONTENT_ID);
            assertEquals("Text metadata details", text.getContentDescription().toString());
            try {
                JSONObject displayed = new JSONObject(text.getText().toString());
                assertEquals(textCreatedAt, displayed.getString("textCreatedAt"));
                assertEquals(metadata, displayed.getJSONObject("textMetadata").toString());
            } catch (org.json.JSONException error) { throw new AssertionError(error); }
            details.dismiss();
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
        longPressRecent();
        onNoteDialog(dialog -> {
            assertNotNull("Editing a saved note exposes its optional title", dialog.findViewById(R.id.note_title_input));
            assertEquals(originalText, ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
        });
        String editedTitle = "Alignment check — repeat 2";
        String editedText = "Apparatus alignment\nReference mark shifted 2 mm; recalibrate before the next run.";
        saveNote(editedTitle, editedText);
        JSONObject edited = awaitTextEntry(editedText);
        assertEquals(entryId, edited.getString("id"));
        assertEquals(editedTitle, edited.getString("title"));
        assertEquals(createdAt, edited.getString("createdAt"));
        assertEquals(textCreatedAt, edited.getString("textCreatedAt"));
        assertEquals("Editing preserves original observation metadata", metadata, edited.getJSONObject("textMetadata").toString());
        assertTrue(Instant.parse(edited.getString("textUpdatedAt")).isAfter(Instant.parse(textCreatedAt)));
        assertEquals(0, edited.getJSONArray("media").length());
        awaitRecentTitle(editedTitle);
        notebook.close();
        notebook = null;
        store = new ProjectStore(context);
        JSONObject reopened = store.readProject(projectUri).getJSONArray("entries").getJSONObject(0);
        assertEquals(editedTitle, reopened.getString("title"));
        assertEquals(editedText, reopened.getString("text"));
        assertEquals(metadata, reopened.getJSONObject("textMetadata").toString());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle(editedTitle);
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertEquals(editedTitle, ((TextView) viewer.findViewById(EntryViewer.ENTRY_TITLE_ID)).getText().toString());
            assertEquals(editedText, ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
        });
        saveScreenshot("entry-text-edited.png");
        onEntryViewer(viewer -> assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick()));
        assertFalse(RecordingService.isBusy());
    }

    @Test public void downwardGestureRecordsThroughTypingAndTextSaveFinalizesTheSameOriginal() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held microphone starts before attaching text", 15_000,
                () -> recordingState(RecordingService.State.RECORDING));
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        await("audio contains a playable span before opening text", 5_000,
                () -> RecordingService.snapshot().elapsedMs() >= 1600);
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 120);
            View mic = activity.findViewById(R.id.record_button);
            assertEquals("The text swipe follows the finger without horizontal drift", 0f, mic.getTranslationX(), 1f);
            assertEquals("The text swipe moves the microphone toward its target", 120 * recordTouch.density, mic.getTranslationY(), 1f);
            assertGuideCenter(activity, recordTouch.originX, recordTouch.originY);
            GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
            assertEquals(RecordingGesture.Direction.DOWN, guide.getApproachDirection());
            assertEquals("The guide activates text at the downward target", 1f, guide.getApproachProgress(), .01f);
            assertEquals(RecordingGesture.Direction.DOWN, ((RecordingGesture) readField(activity, "gesture")).getDirection());
            recordTouch.send(MotionEvent.ACTION_UP, 0, 120);
        });
        awaitNoteDialog();
        RecordingService.Snapshot editing = RecordingService.snapshot();
        assertEquals("Downward release keeps narration recording while the editor is open", RecordingService.State.RECORDING, editing.state);
        assertTrue(RecordingService.isRecording());
        assertEquals(started.startedAt, editing.startedAt);
        assertEquals(ownedEntryId, editing.entryId);
        assertEquals(projectUri, editing.projectUri);
        long elapsedAtEditor = editing.elapsedMs();
        String text = "Narration note\nPressure increased during this recording; narration continues while typing.";
        onNoteDialog(dialog -> ((EditText) dialog.findViewById(R.id.note_text_input)).setText(text));
        long typingUntil = SystemClock.elapsedRealtime() + 1600;
        long lastElapsed = elapsedAtEditor;
        do {
            RecordingService.Snapshot typing = RecordingService.snapshot();
            assertEquals(RecordingService.State.RECORDING, typing.state);
            long elapsed = typing.elapsedMs();
            assertTrue("The original audio timer keeps advancing during text entry", elapsed >= lastElapsed);
            lastElapsed = elapsed;
            assertEquals("Typing cannot create a second recording session", ownedEntryId, typing.entryId);
            assertEquals(started.startedAt, typing.startedAt);
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < typingUntil);
        long elapsedAtSubmit = RecordingService.snapshot().elapsedMs();
        assertTrue("The entire typing interval remains part of the active recording",
                elapsedAtSubmit >= elapsedAtEditor + 1600);
        saveNote(null, text);
        await("saving the text finalizes the continuous audio automatically", 20_000,
                () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 0, 0);
        JSONObject index = store.readProject(projectUri);
        assertEquals("Text and narration must remain one entry", 1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertEquals(text, entry.getString("text"));
        assertDefaultMetadata(entry.getJSONObject("textMetadata"));
        assertEquals(1, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(audio);
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        long captureDuration = audio.getLong("durationMs");
        assertTrue("Audio retains everything recorded before text submission", captureDuration >= elapsedAtSubmit);
        assertEquals(started.startedAt + captureDuration, Instant.parse(audio.getString("endedAt")).toEpochMilli());
        JSONObject metadata = audio.getJSONObject("metadata");
        assertEquals(captureDuration, metadata.getLong("monotonicDurationMs"));
        assertFalse("Continuous text entry must not create a paused span", metadata.has("pauseReason"));
        assertFalse(metadata.has("capturePausedAt"));
        assertFalse(metadata.has("pausedBeforeFinalizationMs"));
        long endObservation = Instant.parse(metadata.getJSONObject("endSnapshot").getString("observedAt")).toEpochMilli();
        assertTrue("Audio-end metadata is collected after the typing interval",
                endObservation >= started.startedAt + elapsedAtSubmit - 100);
        assertTrue(metadata.has("finalizationSnapshot"));
        Uri original = store.mediaUri(projectUri, audio.getString("path"));
        assertEncodedAudio(original);
        long encodedDuration = encodedDuration(original);
        assertEquals(encodedDuration, metadata.getLong("encodedDurationMs"));
        assertTrue("The actual encoded audio includes typing, allowing startup and encoder frame tolerance",
                encodedDuration >= elapsedAtSubmit - 500);
        assertTrue("Real encoded sample timestamps extend through the typing interval",
                lastAudioSampleTimeMs(original) >= elapsedAtSubmit - 500);
        ProjectStore reopenedStore = new ProjectStore(context);
        assertEquals("Text and audio remain in the original project folder", projectUri, reopenedStore.currentProject());
        JSONObject reopened = reopenedStore.readProject(projectUri).getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, reopened.getString("id"));
        assertEquals(text, reopened.getString("text"));
        assertEquals(audio.getString("path"), reopened.getJSONArray("media").getJSONObject(0).getString("path"));
        awaitRecentTitle("Narration note");
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertEquals(text, ((TextView) viewer.findViewById(EntryViewer.ENTRY_TEXT_ID)).getText().toString());
            assertNotNull("Linked text and original audio share the inline viewer", viewer.findViewById(EntryViewer.AUDIO_PLAY_ID));
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
        });
    }

    @Test public void skippingTextFinalizesContinuousAudioWithoutAddingText() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held microphone produces audio before skip", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1600);
        ownedEntryId = RecordingService.snapshot().entryId;
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 120);
            recordTouch.send(MotionEvent.ACTION_UP, 0, 120);
        });
        awaitNoteDialog();
        RecordingService.Snapshot editing = RecordingService.snapshot();
        assertEquals(RecordingService.State.RECORDING, editing.state);
        long elapsedAtEditor = editing.elapsedMs();
        await("narration continues while the user considers the text note", 5_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= elapsedAtEditor + 500);
        long elapsedAtSkip = RecordingService.snapshot().elapsedMs();
        onNoteDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()));
        await("skipping text saves and releases the continuous recording", 20_000,
                () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 0, 0);
        JSONObject index = store.readProject(projectUri);
        assertEquals(1, index.getJSONArray("entries").length());
        JSONObject entry = index.getJSONArray("entries").getJSONObject(0);
        assertEquals(ownedEntryId, entry.getString("id"));
        assertTrue(entry.optString("text").isEmpty());
        assertEquals(1, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio");
        assertNotNull(audio);
        assertEquals(editing.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedAtSkip);
        assertFalse(audio.getJSONObject("metadata").has("pauseReason"));
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertFalse(RecordingService.isBusy());
    }

    /** Recognized shake callbacks plus actual recording/touch/camera; not physical sensor validation. */
    @Test public void recognizedShakeTogglesLockedNarrationAndKeepsTouchPhotosAndMarkersLinked() throws Exception {
        assertTrue(preferences.edit().putBoolean("shake_recording_enabled", true).commit());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openFilesDialog();
        onNotebook(activity -> invokeShakeCallback(activity));
        assertNoRecordingFor(250);
        onFilesDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()));
        awaitRecordWindowFocus(true);
        openAllNotesFromRecent();
        onNotebook(activity -> {
            invokeShakeCallback(activity);
        });
        assertNoRecordingFor(250);
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.close_notes).performClick()));
        awaitNotebookReady();
        await("Record has focus for recognized shake callbacks", 5_000, () -> {
            AtomicBoolean focused = new AtomicBoolean();
            onNotebook(activity -> focused.set(activity.hasWindowFocus()));
            return focused.get();
        });
        onNotebook(activity -> invokeShakeCallback(activity));
        await("recognized shake starts hands-free narration", 15_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().locked && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            assertRecordingTick(activity, true);
            beginRecordTouch(activity);
            recordTouch.send(MotionEvent.ACTION_MOVE, 90, -90);
            recordTouch.send(MotionEvent.ACTION_UP, 90, -90);
        });
        await("a real northeast touch gesture still marks shake-started narration", 10_000,
                () -> RecordingService.snapshot().markerCount == 1);
        RecordingService.Snapshot afterTouch = RecordingService.snapshot();
        long elapsedAfterTouch = afterTouch.elapsedMs();
        assertEquals("Releasing a marker swipe preserves the hands-free recording", RecordingService.State.RECORDING, afterTouch.state);
        assertTrue(afterTouch.locked);
        assertEquals(started.entryId, afterTouch.entryId);
        assertEquals(started.startedElapsedRealtime, afterTouch.startedElapsedRealtime);
        awaitMicrophoneAtHome();
        onNotebook(activity -> {
            beginRecordTouch(activity);
            recordTouch.send(MotionEvent.ACTION_MOVE, -128, 0);
            recordTouch.send(MotionEvent.ACTION_UP, -128, 0);
        });
        await("a left touch swipe captures one linked native JPEG", 20_000,
                () -> findMedia(store.readProject(projectUri), "photo") != null && inlineCameraIdle());
        RecordingService.Snapshot afterPhoto = RecordingService.snapshot();
        assertEquals(RecordingService.State.RECORDING, afterPhoto.state);
        assertTrue(afterPhoto.locked);
        assertEquals(started.entryId, afterPhoto.entryId);
        assertEquals(started.startedElapsedRealtime, afterPhoto.startedElapsedRealtime);
        assertTrue(afterPhoto.elapsedMs() > elapsedAfterTouch);
        saveScreenshot("shake-started-linked-photo.png");
        onNotebook(activity -> invokeShakeCallback(activity));
        await("a second recognized shake ends narration", 15_000,
                () -> recordingState(RecordingService.State.IDLE));
        awaitPublishedMedia(1, 1, 0);
        JSONObject index = store.readProject(projectUri);
        assertEquals("Shake and touch actions belong to one uninterrupted capture entry", 1, index.getJSONArray("entries").length());
        JSONObject entry = readEntry(started.entryId);
        assertEquals(2, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio");
        JSONObject photo = findMedia(index, "photo");
        assertEquals(1, audio.getJSONArray("markers").length());
        assertEquals(audio.getString("id"), audio.getJSONArray("markers").getJSONObject(0).getString("mediaId"));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(Instant.parse(photo.getString("startedAt")).toEpochMilli() >= started.startedAt);
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertRealJpeg(store.mediaUri(projectUri, photo.getString("path")));
    }

    @Test public void recognizedShakeStopsHeldVideoAndLateFingerReleaseCannotRestartCapture() throws Exception {
        assertTrue(preferences.edit().putBoolean("shake_recording_enabled", true).commit());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        onNotebook(this::beginRecordTouch);
        await("held narration starts before its linked video", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_MOVE, 120, 0));
        awaitInlineVideoRecording();
        long videoReadyAt = RecordingService.snapshot().elapsedMs();
        await("the linked video has time to encode real frames", 5_000,
                () -> RecordingService.snapshot().elapsedMs() >= videoReadyAt + 1600);
        assertHeldNarration(started);
        long elapsedBeforeStop = RecordingService.snapshot().elapsedMs();
        onNotebook(activity -> {
            assertTrue(((InlineCamera) readField(activity, "inlineCamera")).isRecording());
            invokeShakeCallback(activity);
            assertFalse("Shake-stop owns and cancels the existing hold", (Boolean) readField(activity, "touching"));
            assertFalse(activity.findViewById(R.id.record_button).isPressed());
            assertFalse(((GestureGuideView) readField(activity, "gestureGuide")).isActive());
        });
        await("shake-stop finalizes both recording owners before finger release", 20_000,
                () -> recordingState(RecordingService.State.IDLE) && inlineCameraIdle());
        awaitMicrophoneAtHome();
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 0, 0);
            recordTouch.send(MotionEvent.ACTION_MOVE, -128, 0);
            recordTouch.send(MotionEvent.ACTION_UP, -128, 0);
        });
        assertNoRecordingFor(500);
        awaitPublishedMedia(1, 0, 1);
        JSONObject index = store.readProject(projectUri);
        assertEquals("A late pointer stream cannot create a second entry", 1, index.getJSONArray("entries").length());
        JSONObject entry = readEntry(ownedEntryId);
        assertEquals(2, entry.getJSONArray("media").length());
        JSONObject audio = findMedia(index, "audio"), video = findMedia(index, "video");
        assertNotNull(audio);
        assertNotNull(video);
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertTrue(audio.getLong("durationMs") >= elapsedBeforeStop);
        assertTrue(video.getLong("durationMs") >= 1500);
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertEncodedVideo(store.mediaUri(projectUri, video.getString("path")));
        assertTrue(inlineCameraIdle());
    }

    @Test public void noteEditorsLockDuringProjectSaveAndRecoverTheirDraftAfterFailure() throws Exception {
        String entryId = UUID.randomUUID().toString();
        store.saveText(projectUri, entryId, "Original note", new JSONObject(), new JSONArray().put("original"));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitRecentTitle("Original note");
        longPressRecent();
        String savedTitle = "Saved calibration", savedText = "The calibration passed.";
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_title_input)).setText(savedTitle);
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText(savedText);
            ((EditText) dialog.findViewById(R.id.note_tags_input)).setText("calibration, bench");
        });
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextWorkingIndexWrite(projectUri)) {
            onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
            assertTrue("The save is held at the real project index provider", barrier.awaitBlocked(10, TimeUnit.SECONDS));
            onNoteDialog(dialog -> {
                assertNoteEditorEnabled(dialog, false);
                assertEquals(savedTitle, ((EditText) dialog.findViewById(R.id.note_title_input)).getText().toString());
                assertEquals(savedText, ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
                assertEquals("calibration, bench", ((EditText) dialog.findViewById(R.id.note_tags_input)).getText().toString());
            });
            assertFalse("The deterministic save barrier must not expire", barrier.timedOut());
        }
        JSONObject saved = awaitTextEntry(savedText);
        awaitNotebookReady();
        assertEquals(entryId, saved.getString("id"));
        assertEquals(savedTitle, saved.getString("title"));
        assertEquals(new JSONArray().put("calibration").put("bench").toString(), saved.getJSONArray("tags").toString());
        awaitRecentTitle(savedTitle);
        longPressRecent();
        String retryTitle = "Retry calibration", retryText = "The follow-up calibration passed.";
        onNoteDialog(dialog -> {
            ((EditText) dialog.findViewById(R.id.note_title_input)).setText(retryTitle);
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText(retryText);
            ((EditText) dialog.findViewById(R.id.note_tags_input)).setText("calibration, retry");
        });
        try (TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextWorkingIndexWrite(projectUri)) {
            TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(projectUri);
            onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
            assertTrue("The failing save also reaches the index provider", barrier.awaitBlocked(10, TimeUnit.SECONDS));
            onNoteDialog(dialog -> assertNoteEditorEnabled(dialog, false));
            assertFalse(barrier.timedOut());
        }
        await("a failed index write keeps the editor open for correction and retry", 15_000, () -> {
            AtomicBoolean retryReady = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "noteDialog");
                EditText body = dialog == null ? null : dialog.findViewById(R.id.note_text_input);
                retryReady.set(dialog != null && dialog.isShowing() && body != null && body.getError() != null
                        && dialog.findViewById(R.id.note_save).isEnabled());
            });
            return retryReady.get();
        });
        onNoteDialog(dialog -> {
            assertNoteEditorEnabled(dialog, true);
            assertEquals(retryTitle, ((EditText) dialog.findViewById(R.id.note_title_input)).getText().toString());
            assertEquals(retryText, ((EditText) dialog.findViewById(R.id.note_text_input)).getText().toString());
            assertEquals("calibration, retry", ((EditText) dialog.findViewById(R.id.note_tags_input)).getText().toString());
        });
        JSONObject afterFailure = readEntry(entryId);
        assertEquals("Failed writes preserve the previously committed note", savedText, afterFailure.getString("text"));
        assertEquals(savedTitle, afterFailure.getString("title"));
        assertEquals(saved.getJSONArray("tags").toString(), afterFailure.getJSONArray("tags").toString());
        onNoteDialog(dialog -> assertTrue(dialog.findViewById(R.id.note_save).performClick()));
        JSONObject retried = awaitTextEntry(retryText);
        awaitNotebookReady();
        assertEquals(entryId, retried.getString("id"));
        assertEquals(retryTitle, retried.getString("title"));
        assertEquals(new JSONArray().put("calibration").put("retry").toString(), retried.getJSONArray("tags").toString());
        assertEquals(saved.getString("createdAt"), retried.getString("createdAt"));
        assertEquals(0, retried.getJSONArray("media").length());
    }

    private static void assertNoteEditorEnabled(AlertDialog dialog, boolean expected) {
        for (int id : new int[]{R.id.note_title_input, R.id.note_text_input, R.id.note_tags_input}) {
            EditText input = dialog.findViewById(id);
            assertNotNull(input);
            assertEquals("Note input must follow the save transaction state: " + input.getHint(), expected, input.isEnabled());
        }
        assertEquals(expected, dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
        assertEquals(expected, dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled());
    }

    @Test public void northeastMarkersRearmAtCenterWithinOneHeldOriginal() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(this::beginRecordTouch);
        await("held narration is ready for northeast markers", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 900);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            assertTrue("Held feedback stays active while using the one-finger marker gesture",
                    activity.findViewById(R.id.record_button).isPressed());
            recordTouch.send(MotionEvent.ACTION_MOVE, 30, -30);
            RecordingGesture gesture = (RecordingGesture) readField(activity, "gesture");
            assertEquals("The diagonal approach below the activation radius does not mark", RecordingGesture.Direction.NONE,
                    gesture.getDirection());
            assertEquals(0, RecordingService.snapshot().markerCount);
            recordTouch.send(MotionEvent.ACTION_MOVE, 70, -70);
            assertEquals("The old diagonal radius no longer activates the farther marker target", RecordingGesture.Direction.NONE,
                    gesture.getDirection());
            assertEquals(0, RecordingService.snapshot().markerCount);
            recordTouch.send(MotionEvent.ACTION_MOVE, 90, -90);
            assertEquals("The northeast target is a marker, not lock or video", RecordingGesture.Direction.MARKER,
                    gesture.getDirection());
            assertHeldNarration(started);
        });
        await("first northeast gesture is journaled", 10_000, () -> RecordingService.snapshot().markerCount == 1);
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 85, -90);
            recordTouch.send(MotionEvent.ACTION_MOVE, 100, -70);
            assertEquals("Remaining in the marker region cannot repeat the action", 1, RecordingService.snapshot().markerCount);
            assertHeldNarration(started);
        });
        saveScreenshot("northeast-marker-active.png");
        onNotebook(activity -> {
            // A real batched move must still notice the historical return through home.
            recordTouch.sendBatchedMove(0, 0, 90, -90);
            assertEquals(RecordingGesture.Direction.MARKER,
                    ((RecordingGesture) readField(activity, "gesture")).getDirection());
            recordTouch.send(MotionEvent.ACTION_UP, 90, -90);
            assertFalse("Release ends held microphone feedback",
                    activity.findViewById(R.id.record_button).isPressed());
        });
        await("release stages and publishes the twice-marked original", 25_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject entry = readEntry(started.entryId);
        assertEquals("The marker diagonal creates neither photo nor video", 1, entry.getJSONArray("media").length());
        JSONObject audio = entry.getJSONArray("media").getJSONObject(0);
        JSONArray markers = audio.getJSONArray("markers");
        assertEquals(2, markers.length());
        for (int i = 0; i < markers.length(); i++) {
            assertEquals(audio.getString("id"), markers.getJSONObject(i).getString("mediaId"));
            assertTrue(markers.getJSONObject(i).getLong("offsetMs") >= 800);
            assertTrue(markers.getJSONObject(i).getLong("offsetMs") <= audio.getLong("durationMs"));
        }
        assertTrue(markers.getJSONObject(1).getLong("offsetMs") > markers.getJSONObject(0).getLong("offsetMs"));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        assertNull(RecordingService.snapshot().markerError);
    }

    @Test public void offCenterPressUsesTheActualMicCenterBeforeArmingActions() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        final float[] center = new float[2];
        onNotebook(activity -> {
            View mic = activity.findViewById(R.id.record_button);
            int[] position = new int[2];
            mic.getLocationOnScreen(position);
            center[0] = position[0] + mic.getWidth() * mic.getScaleX() / 2f;
            center[1] = position[1] + mic.getHeight() * mic.getScaleY() / 2f;
            beginRecordTouch(activity, -80, 35);
            assertGuideCenter(activity, center[0], center[1]);
        });
        await("an off-center hold still starts narration normally", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1000);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        onNotebook(activity -> {
            recordTouch.send(MotionEvent.ACTION_MOVE, 2, -2);
            RecordingGesture gesture = (RecordingGesture) readField(activity, "gesture");
            assertEquals("Off-center press jitter does not take a photo", RecordingGesture.Direction.NONE, gesture.getDirection());
            assertFalse("An off-center initial press waits to pass through home", gesture.isArmed());
            assertGuideCenter(activity, center[0], center[1]);
            recordTouch.send(MotionEvent.ACTION_MOVE, 80, -35); // Actual center, relative to this DOWN.
            assertTrue(gesture.isCentered());
            assertTrue(gesture.isArmed());
            recordTouch.send(MotionEvent.ACTION_MOVE, 90, -45); // Still inside the actual home radius.
            assertEquals(RecordingGesture.Direction.NONE, gesture.getDirection());
            assertEquals(0, RecordingService.snapshot().markerCount);
            assertGuideCenter(activity, center[0], center[1]);
            assertHeldNarration(started);
            recordTouch.send(MotionEvent.ACTION_MOVE, 170, -125); // Actual center + (90, -90).
            assertEquals(RecordingGesture.Direction.MARKER, gesture.getDirection());
            assertGuideCenter(activity, center[0], center[1]);
        });
        await("the rearmed off-center hold accepts one intended marker", 10_000,
                () -> RecordingService.snapshot().markerCount == 1);
        saveScreenshot("off-center-home-anchor.png");
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 170, -125));
        await("the off-center hold preserves one marked audio file", 25_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject entry = readEntry(started.entryId);
        assertEquals("Jitter must not create stray photo or video files", 1, entry.getJSONArray("media").length());
        JSONObject audio = entry.getJSONArray("media").getJSONObject(0);
        assertEquals(1, audio.getJSONArray("markers").length());
        assertEquals(audio.getString("id"), audio.getJSONArray("markers").getJSONObject(0).getString("mediaId"));
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
    }

    @Test public void aSecondMarkedRecordingCanStageWhileTheFirstProjectSaveIsBlocked() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        RecordingService.Snapshot first;
        RecordingService.Snapshot second;
        TestDocumentsProvider.WriteBarrier barrier = TestDocumentsProvider.blockNextWorkingIndexWrite(projectUri);
        try {
            onNotebook(this::beginRecordTouch);
            await("first original records before background publication", 15_000,
                    () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1100);
            first = RecordingService.snapshot();
            ownedEntryId = first.entryId;
            onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 0, 0));
            assertTrue("The first publication reaches the actual SAF index write", barrier.awaitBlocked(10, TimeUnit.SECONDS));
            await("the microphone becomes idle while the index provider remains blocked", 10_000,
                    () -> recordingState(RecordingService.State.IDLE));
            assertTrue("Provider publication is still blocked before the next capture", barrier.isBlocked());
            assertEquals(1, store.retryablePendingCount());

            // Do not wait for projectLoading: the cached project must permit capture while a
            // previous original waits on the selected storage provider.
            onNotebook(activity -> {
                assertTrue(activity.findViewById(R.id.record_button).isEnabled());
                beginRecordTouch(activity);
            });
            await("the next held microphone starts before the first index write is released", 10_000,
                    () -> recordingState(RecordingService.State.RECORDING)
                            && !first.entryId.equals(RecordingService.snapshot().entryId)
                            && RecordingService.snapshot().elapsedMs() >= 1100);
            second = RecordingService.snapshot();
            assertNotEquals(first.entryId, second.entryId);
            assertTrue(barrier.isBlocked());
            onNotebook(activity -> {
                recordTouch.send(MotionEvent.ACTION_MOVE, 90, -90);
                assertHeldNarration(second);
                recordTouch.send(MotionEvent.ACTION_UP, 90, -90);
            });
            await("both originals finalize locally without waiting for the index provider", 10_000,
                    () -> recordingState(RecordingService.State.IDLE) && store.retryablePendingCount() == 2);
            assertTrue("Both originals are staged before provider access is restored", barrier.isBlocked());
            assertFalse(barrier.timedOut());
            assertEquals(1, RecordingService.snapshot().markerCount);
            assertNull(RecordingService.snapshot().markerError);
            notebook.recreate();
            await("the recreated capture screen opens from cache while publication is blocked", 5_000, () -> {
                AtomicBoolean ready = new AtomicBoolean();
                onNotebook(activity -> {
                    View mic = activity.findViewById(R.id.record_button);
                    TextView title = activity.findViewById(R.id.project_title);
                    ready.set(mic != null && mic.isShown() && mic.isEnabled()
                            && title.getText().toString().contains("Native capture integration"));
                });
                return ready.get();
            });
            assertTrue("Recreating the screen does not release or cancel the publisher", barrier.isBlocked());
            assertEquals("Both staged originals remain owned by the publication queue", 2, store.retryablePendingCount());
            saveScreenshot("two-captures-awaiting-save.png");
        } finally {
            barrier.release();
        }
        assertFalse("The test released the barrier before its fail-safe timeout", barrier.timedOut());
        await("both staged originals are added to the same working project", 30_000,
                () -> !ProjectPublisher.snapshot().running
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 2);
        JSONObject firstEntry = readEntry(first.entryId);
        JSONObject secondEntry = readEntry(second.entryId);
        assertEquals(1, firstEntry.getJSONArray("media").length());
        assertEquals(1, secondEntry.getJSONArray("media").length());
        JSONObject firstAudio = firstEntry.getJSONArray("media").getJSONObject(0);
        JSONObject secondAudio = secondEntry.getJSONArray("media").getJSONObject(0);
        assertEquals(first.startedAt, Instant.parse(firstAudio.getString("startedAt")).toEpochMilli());
        assertEquals(second.startedAt, Instant.parse(secondAudio.getString("startedAt")).toEpochMilli());
        assertFalse("The second capture's marker cannot leak into the preceding audio", firstAudio.has("markers"));
        assertEquals(1, secondAudio.getJSONArray("markers").length());
        assertEquals(secondAudio.getString("id"), secondAudio.getJSONArray("markers").getJSONObject(0).getString("mediaId"));
        assertEncodedAudio(store.mediaUri(projectUri, firstAudio.getString("path")));
        assertEncodedAudio(store.mediaUri(projectUri, secondAudio.getString("path")));
        assertEquals("Successive captures leave the working project unarchived", 0, projectArchives().length);
        assertEquals(0, store.retryablePendingCount());
    }

    @Test public void splitTouchMarkersImmediatelyBeforeReleaseStayOnTheOriginalAudio() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> {
            View marker = activity.findViewById(R.id.add_marker);
            assertTrue("Marker control remains discoverable while idle", marker.isShown());
            assertFalse("Idle audio cannot receive markers", marker.isEnabled());
            beginRecordTouch(activity);
        });
        await("held narration is ready for two final moments", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1800);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        long earliestOffset = started.elapsedMs();
        onNotebook(activity -> {
            View marker = activity.findViewById(R.id.add_marker);
            assertTrue(marker.isEnabled());
            assertEquals("Both controls share the genuine split-touch ancestor", recordTouch.target,
                    activity.findViewById(R.id.capture_pages));
            recordTouch.tapSecondPointer(marker);
            recordTouch.tapSecondPointer(marker);
            assertHeldNarration(started);
        });
        // Native Button clicks are posted after POINTER_UP. The next main turn releases
        // pointer 0 immediately after those clicks, without awaiting any journal write.
        onNotebook(activity -> {
            assertHeldNarration(started);
            recordTouch.send(MotionEvent.ACTION_UP, 0, 0);
        });
        await("both accepted markers survive immediate audio finalization", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == 1);
        JSONObject entry = readEntry(ownedEntryId);
        assertEquals(1, entry.getJSONArray("media").length());
        JSONObject audio = entry.getJSONArray("media").getJSONObject(0);
        JSONArray markers = audio.getJSONArray("markers");
        assertEquals("Stopping must drain both accepted marker requests", 2, markers.length());
        assertNotEquals(markers.getJSONObject(0).getString("id"), markers.getJSONObject(1).getString("id"));
        long previous = -1;
        for (int i = 0; i < markers.length(); i++) {
            JSONObject marker = markers.getJSONObject(i);
            assertEquals(audio.getString("id"), marker.getString("mediaId"));
            long offset = marker.getLong("offsetMs");
            assertTrue("Marker offsets are captured at the input moment", offset >= earliestOffset);
            assertTrue(offset >= previous);
            assertTrue(offset <= Math.max(audio.getLong("durationMs"), audio.getJSONObject("metadata").getLong("encodedDurationMs")));
            assertNotNull(Instant.parse(marker.getString("createdAt")));
            previous = offset;
        }
        assertEquals(started.startedAt, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        assertEquals(2, RecordingService.snapshot().markerCount);
        assertEquals(previous, RecordingService.snapshot().lastMarkerOffsetMs);
        assertNull(RecordingService.snapshot().markerError);
        assertEncodedAudio(store.mediaUri(projectUri, audio.getString("path")));
        awaitNotebookReady();
        onNotebook(activity -> assertFalse(activity.findViewById(R.id.add_marker).isEnabled()));
    }

    @Test public void markerSeekAndPlaybackEditsStayBoundToTheirOwnAudioClip() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject first = captureAudioWithNativeMarker(null, 700, 2400);
        String entryId = ownedEntryId;
        String firstId = first.getString("id");
        String firstMarkerId = first.getJSONArray("markers").getJSONObject(0).getString("id");
        store.updateAudioMarker(projectUri, entryId, firstId, firstMarkerId, "First clip");
        JSONObject second = captureAudioWithNativeMarker(entryId, 1300, 4300);
        String secondId = second.getString("id");
        String markerId = second.getJSONArray("markers").getJSONObject(0).getString("id");
        long markerOffset = second.getJSONArray("markers").getJSONObject(0).getLong("offsetMs");
        store.updateAudioMarker(projectUri, entryId, secondId, markerId, "Second clip");
        String firstBytes = mediaDigest(first);
        String secondBytes = mediaDigest(second);
        notebook.recreate();
        awaitNotebookReady();
        AtomicReference<View> initialMarker = new AtomicReference<>();
        onNotebook(activity -> {
            assertTrue(activity.findViewById(R.id.recent_note_card).performClick());
            EntryViewer viewer = (EntryViewer) readField(activity, "entryViewer");
            initialMarker.set(taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_PLAY_ID, markerId));
            assertFalse(initialMarker.get().isEnabled());
        });
        await("both original audio controls resolve in the same entry", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onEntryViewer(viewer -> ready.set(mediaCard(viewer, firstId).findViewById(EntryViewer.AUDIO_PLAY_ID).isEnabled()
                    && mediaCard(viewer, secondId).findViewById(EntryViewer.AUDIO_PLAY_ID).isEnabled()));
            return ready.get();
        });
        AtomicInteger idleChanges = new AtomicInteger();
        TextWatcher idleWatcher = countTextChanges(idleChanges);
        onEntryViewer(viewer -> {
            TextView idlePlay = mediaCard(viewer, firstId).findViewById(EntryViewer.AUDIO_PLAY_ID);
            idlePlay.addTextChangedListener(idleWatcher);
            View jump = taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_PLAY_ID, markerId);
            assertNotNull("Each marker exposes its original clip-specific action", jump);
            assertSame("File resolution should enable the original marker control", initialMarker.get(), jump);
            assertTrue(jump.isEnabled());
            assertTrue(jump.performClick());
            SeekBar loading = mediaCard(viewer, secondId).findViewById(EntryViewer.AUDIO_SEEK_ID);
            assertTrue("The loading timeline covers the selected marker", loading.getMax() > markerOffset);
            assertEquals("The thumb stays on the marker while preparing", markerOffset, loading.getProgress());
        });
        await("marker jumps within the second original, rather than playing the first clip", 5_000, () -> {
            AtomicBoolean reached = new AtomicBoolean();
            onEntryViewer(viewer -> {
                View firstCard = mediaCard(viewer, firstId), secondCard = mediaCard(viewer, secondId);
                SeekBar firstSeek = firstCard.findViewById(EntryViewer.AUDIO_SEEK_ID);
                SeekBar secondSeek = secondCard.findViewById(EntryViewer.AUDIO_SEEK_ID);
                reached.set(secondSeek.isEnabled() && secondSeek.getProgress() > markerOffset
                        && secondSeek.getProgress() <= markerOffset + 1200
                        && "Pause audio".contentEquals(secondCard.findViewById(EntryViewer.AUDIO_PLAY_ID).getContentDescription())
                        && firstSeek.getProgress() == 0
                        && "Play audio".contentEquals(firstCard.findViewById(EntryViewer.AUDIO_PLAY_ID).getContentDescription()));
            });
            return reached.get();
        });
        AtomicInteger pausedOffset = new AtomicInteger();
        onEntryViewer(viewer -> {
            View secondCard = mediaCard(viewer, secondId);
            assertTrue(secondCard.findViewById(EntryViewer.AUDIO_PLAY_ID).performClick());
            TextView idlePlay = mediaCard(viewer, firstId).findViewById(EntryViewer.AUDIO_PLAY_ID);
            idlePlay.removeTextChangedListener(idleWatcher);
            assertEquals("Starting and pausing leave the other clip's controls alone", 0, idleChanges.get());
            SeekBar seek = secondCard.findViewById(EntryViewer.AUDIO_SEEK_ID);
            int target = Math.min(seek.getMax() - 300, seek.getProgress() + 700);
            Bundle progress = new Bundle();
            progress.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, target);
            assertTrue("TalkBack seeks the actual paused audio without touch callbacks",
                    seek.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(), progress));
            pausedOffset.set(target);
            assertTrue(secondCard.findViewById(EntryViewer.ADD_MARKER_ID).performClick());
        });
        awaitMarkerDialog();
        saveMarkerLabel("Playback check");
        await("playback marker is persisted on the second original", 15_000,
                () -> mediaById(readEntry(entryId), secondId).getJSONArray("markers").length() == 2);
        JSONObject playback = markerByLabel(mediaById(readEntry(entryId), secondId), "Playback check");
        assertNotNull(playback);
        assertEquals(secondId, playback.getString("mediaId"));
        assertEquals("Playback marker uses the paused native player position", pausedOffset.get(), playback.getLong("offsetMs"), 100);
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_EDIT_ID, markerId).performClick()));
        awaitMarkerDialog();
        saveMarkerLabel("Renamed checkpoint");
        await("renamed label persists without changing marker identity", 15_000,
                () -> "Renamed checkpoint".equals(markerById(mediaById(readEntry(entryId), secondId), markerId).optString("label")));
        assertEquals(markerOffset, markerById(mediaById(readEntry(entryId), secondId), markerId).getLong("offsetMs"));
        saveScreenshot("audio-markers.png");
        String playbackId = playback.getString("id");
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_EDIT_ID, playbackId).performClick()));
        awaitMarkerDialog();
        onMarkerDialog(dialog -> assertTrue(dialog.findViewById(EntryViewer.MARKER_DELETE_ID).performClick()));
        await("deleting one marker preserves the other clip and marker", 15_000,
                () -> mediaById(readEntry(entryId), secondId).getJSONArray("markers").length() == 1);
        JSONObject finalEntry = readEntry(entryId);
        assertEquals(2, finalEntry.getJSONArray("media").length());
        assertEquals("First clip", markerById(mediaById(finalEntry, firstId), firstMarkerId).getString("label"));
        assertEquals("Renamed checkpoint", markerById(mediaById(finalEntry, secondId), markerId).getString("label"));
        assertOriginalUnchanged(first, mediaById(finalEntry, firstId));
        assertOriginalUnchanged(second, mediaById(finalEntry, secondId));
        assertEquals(firstBytes, mediaDigest(mediaById(finalEntry, firstId)));
        assertEquals(secondBytes, mediaDigest(mediaById(finalEntry, secondId)));
        onEntryViewer(viewer -> viewer.dismiss());
        notebook.recreate();
        awaitNotebookReady();
        openRecentEntry();
        onEntryViewer(viewer -> {
            assertNotNull(taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_PLAY_ID, markerId));
            assertNull(taggedId(mediaCard(viewer, secondId), EntryViewer.MARKER_PLAY_ID, playbackId));
        });
    }

    @Test public void unfinishedMarkerRenameSurvivesRecreationWithoutChangingTheRecording() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        JSONObject marker = audio.getJSONArray("markers").getJSONObject(0);
        String id = marker.getString("id");
        String label = "Unfinished field label";
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, id).performClick()));
        awaitMarkerDialog();
        onMarkerDialog(dialog -> {
            EditText input = dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID);
            input.setText(label);
            input.setSelection(11, 16);
        });
        recreateWithPendingCapture(null, () -> onNotebook(activity -> {
            assertTrue(activity.findViewById(R.id.recent_note_card).performClick());
            assertNull("Opening another editor would displace the unfinished marker", readField(activity, "entryViewer"));
        }));
        onMarkerDialog(dialog -> {
            EditText input = dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID);
            assertEquals(label, input.getText().toString());
            assertEquals(11, input.getSelectionStart());
            assertEquals(16, input.getSelectionEnd());
            assertNotNull(dialog.findViewById(EntryViewer.MARKER_DELETE_ID));
        });
        assertEquals(marker.toString(), markerById(mediaById(readEntry(entryId), mediaId), id).toString());
        saveMarkerLabel(label);
        JSONObject edited = mediaById(readEntry(entryId), mediaId);
        assertEquals(1, edited.getJSONArray("markers").length());
        JSONObject saved = markerById(edited, id);
        assertEquals(label, saved.getString("label"));
        assertEquals(marker.getLong("offsetMs"), saved.getLong("offsetMs"));
        assertEquals(marker.getString("createdAt"), saved.getString("createdAt"));
        assertOriginalUnchanged(audio, edited);
    }

    @Test public void replacementWhilePausedPreservesMarkerLabelUntilTheOriginalReturns() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String markerId = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        String label = "Unsaved original label";
        JSONObject original = store.readProject(projectUri);
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, markerId).performClick()));
        awaitMarkerDialog();
        onMarkerDialog(dialog -> ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label));
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        JSONObject replacement = new JSONObject(original.toString()).put("id", UUID.randomUUID().toString());
        writeBothIndexes(replacement);
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        awaitNotebookReady();
        assertMarkerAvailableForCopyOnly(label);
        assertEquals(replacement.toString(), store.readProject(projectUri).toString());
        JSONObject wrongClip = new JSONObject(original.toString());
        mediaById(wrongClip.getJSONArray("entries").getJSONObject(0), mediaId)
                .put("sha256", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        writeBothIndexes(wrongClip);
        notebook.recreate();
        awaitNotebookReady();
        assertMarkerAvailableForCopyOnly(label);
        assertEquals(wrongClip.toString(), store.readProject(projectUri).toString());
        writeBothIndexes(original);
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "unavailableMarker");
            assertTrue(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
        });
        await("the original clip becomes editable again", 10_000, () -> {
            AtomicBoolean editable = new AtomicBoolean();
            onNotebook(activity -> {
                EntryViewer viewer = (EntryViewer) readField(activity, "entryViewer");
                editable.set(viewer != null && viewer.editingMarker());
            });
            return editable.get();
        });
        onMarkerDialog(dialog -> assertEquals(label,
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).getText().toString()));
        saveMarkerLabel(label);
        assertEquals(label, markerById(mediaById(readEntry(entryId), mediaId), markerId).getString("label"));
    }

    private void assertMarkerAvailableForCopyOnly(String label) {
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "unavailableMarker");
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            TextView retained = dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID);
            assertTrue(retained.isTextSelectable());
            assertEquals(label, retained.getText().toString());
            assertNull(dialog.findViewById(EntryViewer.MARKER_SAVE_ID));
            activity.onNewIntent(RecordingShortcuts.recordIntent(context));
            assertEquals(0, readField(activity, "quickMode"));
        });
    }

    @Test public void aCompletedMarkerSaveRefreshesTheRecreatedViewerAfterCancel() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String id = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        String label = "Updated while rotating";
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, id).performClick()));
        awaitMarkerDialog();
        try (var blocked = new PausedEdits()) {
            submitMarkerLabel(label);
            recreateWithMarkerLabel(label);
            onMarkerDialog(AlertDialog::cancel);
        }
        assertEquals(label, markerById(mediaById(readEntry(entryId), mediaId), id).getString("label"));
        await("the open viewer reflects the saved label", 10_000, () -> {
            AtomicBoolean updated = new AtomicBoolean();
            onEntryViewer(viewer -> {
                View edit = taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, id);
                updated.set(edit != null && edit.getContentDescription().toString().contains(label));
            });
            return updated.get();
        });
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, id).performClick()));
        awaitMarkerDialog();
        onMarkerDialog(dialog -> assertEquals(label,
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).getText().toString()));
    }

    @Test public void aDelayedMarkerSaveCannotOverwriteANewerRenameAfterRotation() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String markerId = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, markerId).performClick()));
        awaitMarkerDialog();
        JSONObject initial = store.readProject(projectUri);
        java.util.concurrent.FutureTask<JSONObject> first;
        try (var blocked = new PausedEdits()) {
            submitMarkerLabel("First label");
            first = blocked.afterSubmission(() -> store.readProject(projectUri));
            recreateWithMarkerLabel("First label");
            submitMarkerLabel("Second label");
            assertMarkerRevisions(initial, store.readProject(projectUri), 0);
        }
        awaitMarkerSaved();
        JSONObject intermediate = first.get(5, TimeUnit.SECONDS);
        assertMarkerRevisions(initial, intermediate, 1);
        assertEquals("First label", markerById(findMedia(intermediate, "audio"), markerId).getString("label"));
        assertMarkerRevisions(initial, store.readProject(projectUri), 2);
        JSONObject saved = mediaById(readEntry(entryId), mediaId);
        assertEquals(1, saved.getJSONArray("markers").length());
        assertEquals("Second label", markerById(saved, markerId).getString("label"));
        assertOriginalUnchanged(audio, saved);
    }

    @Test public void completedMarkerWriteDuringRecreationIsNotOfferedForSubmissionAgain() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String markerId = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        String label = "Verified on return";
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, markerId).performClick()));
        awaitMarkerDialog();
        try (var barrier = TestDocumentsProvider.blockNextWorkingIndexWrite(projectUri)) {
            onMarkerDialog(dialog -> {
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label);
                assertTrue(dialog.findViewById(EntryViewer.MARKER_SAVE_ID).performClick());
            });
            assertTrue(barrier.awaitBlocked(10, TimeUnit.SECONDS));
            notebook.recreate();
            assertTrue("Activity recreation does not wait on storage", barrier.isBlocked());
        }
        awaitNotebookReady();
        onEntryViewer(viewer -> assertFalse("A confirmed save should close the editor", viewer.editingMarker()));
        JSONObject saved = mediaById(readEntry(entryId), mediaId);
        assertEquals(1, saved.getJSONArray("markers").length());
        assertEquals(label, markerById(saved, markerId).getString("label"));
    }

    @Test public void openMarkerEditorRejectsAReplacementProjectOrAudioClip() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String markerId = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        openRecentEntry();
        onEntryViewer(viewer -> assertTrue(taggedId(mediaCard(viewer, mediaId), EntryViewer.MARKER_EDIT_ID, markerId).performClick()));
        awaitMarkerDialog();
        File directory = new File(fixtureRoot, "Native capture integration");
        File index = new File(directory, "index.json");
        File mirror = new File(directory, "index.pending.json");
        String original = store.readProject(projectUri).toString();
        String label = "Observation in the original recording";
        onMarkerDialog(dialog -> ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label));
        onNotebook(activity -> {
            activity.onNewIntent(RecordingShortcuts.recordIntent(context));
            assertEquals("A shortcut cannot arm the microphone over an unfinished label", 0, readField(activity, "quickMode"));
        });
        onMarkerDialog(dialog -> assertEquals(label,
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).getText().toString()));
        for (String change : new String[]{"project", "recording", "marker", "rename", "delete"}) {
            JSONObject replacement = new JSONObject(original);
            JSONObject clip = mediaById(replacement.getJSONArray("entries").getJSONObject(0), mediaId);
            if (change.equals("project")) replacement.put("id", UUID.randomUUID().toString());
            else if (change.equals("marker")) markerById(clip, markerId).put("createdAt", "2023-01-01T01:00:00Z");
            else if (change.equals("rename") || change.equals("delete"))
                markerById(clip, markerId).put("label", "Changed since the editor opened");
            else clip.put("sha256", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
            byte[] changed = replacement.toString().getBytes(StandardCharsets.UTF_8);
            Files.write(index.toPath(), changed);
            Files.write(mirror.toPath(), changed);
            onMarkerDialog(dialog -> {
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label);
                assertTrue(dialog.findViewById(change.equals("delete")
                        ? EntryViewer.MARKER_DELETE_ID : EntryViewer.MARKER_SAVE_ID).performClick());
            });
            PausedEdits.awaitCompletion();
            instrumentation.waitForIdleSync();
            assertArrayEquals(changed, Files.readAllBytes(index.toPath()));
            assertArrayEquals(changed, Files.readAllBytes(mirror.toPath()));
            onMarkerDialog(dialog -> {
                EditText input = dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID);
                assertEquals(label, input.getText().toString());
                assertNotNull(input.getError());
            });
        }
        Files.write(index.toPath(), original.getBytes(StandardCharsets.UTF_8));
        Files.write(mirror.toPath(), original.getBytes(StandardCharsets.UTF_8));
        saveMarkerLabel(label);
        assertEquals(label, markerById(mediaById(readEntry(entryId), mediaId), markerId).getString("label"));
    }

    @Test public void failedNewMarkerCanRetryWithChangedLabelThroughAnotherFailure() throws Exception {
        retryNewMarker(false);
    }

    @Test public void failedNewMarkerKeepsItsIdentityThroughRecreationAndRetries() throws Exception {
        retryNewMarker(true);
    }

    @Test public void threeQueuedLabelsAcrossRecreationsUseTheSameNewMarker() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        openPlaybackMarker(mediaId);
        AtomicReference<String> markerId = new AtomicReference<>();
        onEntryViewer(viewer -> markerId.set(viewer.currentMarkerDraft().id));
        JSONObject initial = store.readProject(projectUri);
        java.util.concurrent.FutureTask<JSONObject> first, second;
        try (var blocked = new PausedEdits()) {
            submitMarkerLabel("A");
            first = blocked.afterSubmission(() -> store.readProject(projectUri));
            recreateWithMarkerLabel("A");
            submitMarkerLabel("B");
            second = blocked.afterSubmission(() -> store.readProject(projectUri));
            recreateWithMarkerLabel("B");
            submitMarkerLabel("C");
        }
        JSONObject added = first.get(5, TimeUnit.SECONDS), renamed = second.get(5, TimeUnit.SECONDS);
        assertMarkerRevisions(initial, added, 1);
        assertMarkerRevisions(initial, renamed, 2);
        assertEquals("A", markerById(findMedia(added, "audio"), markerId.get()).getString("label"));
        assertEquals("B", markerById(findMedia(renamed, "audio"), markerId.get()).getString("label"));
        JSONObject saved = mediaById(readEntry(entryId), mediaId);
        assertEquals(2, saved.getJSONArray("markers").length());
        assertEquals("C", markerById(saved, markerId.get()).getString("label"));
        assertMarkerRevisions(initial, store.readProject(projectUri), 3);
        awaitMarkerSaved();
        assertOriginalUnchanged(audio, saved);
    }

    private void assertMarkerRevisions(JSONObject initial, JSONObject saved, int edits) throws Exception {
        String before = findMedia(initial, "audio").getJSONObject("transcript").getString("status");
        String after = findMedia(saved, "audio").getJSONObject("transcript").getString("status");
        if (!before.equals(after)) {
            assertEquals("pending", before);
            assertTrue(after, "complete".equals(after) || "no_speech".equals(after) || "failed".equals(after));
            edits++;
        }
        assertEquals(initial.getLong("revision") + edits, saved.getLong("revision"));
    }

    private void openPlaybackMarker(String mediaId) throws Exception {
        openRecentEntry();
        await("audio is ready for a new playback marker", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onEntryViewer(viewer -> ready.set(mediaCard(viewer, mediaId).findViewById(EntryViewer.ADD_MARKER_ID).isEnabled()));
            return ready.get();
        });
        onEntryViewer(viewer -> assertTrue(mediaCard(viewer, mediaId).findViewById(EntryViewer.ADD_MARKER_ID).performClick()));
        awaitMarkerDialog();
    }

    private void retryNewMarker(boolean recreate) throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 500, 1700);
        String entryId = ownedEntryId, mediaId = audio.getString("id");
        String bytes = mediaDigest(audio);
        openPlaybackMarker(mediaId);
        failMarkerSubmission("First attempt");
        store.retryPending();
        JSONObject recovered = markerByLabel(mediaById(readEntry(entryId), mediaId), "First attempt");
        assertNotNull("The original add is recoverable after failed publication", recovered);
        if (recreate) recreateWithMarkerLabel("First attempt");
        failMarkerSubmission("Edited after failure");
        if (recreate) recreateWithMarkerLabel("Edited after failure");
        saveMarkerLabel("Final corrected label");
        JSONObject finalAudio = mediaById(readEntry(entryId), mediaId);
        assertEquals("Retries create one new marker beside the original recording marker", 2,
                finalAudio.getJSONArray("markers").length());
        JSONObject corrected = markerById(finalAudio, recovered.getString("id"));
        assertNotNull(corrected);
        assertEquals("Final corrected label", corrected.getString("label"));
        assertEquals(recovered.getLong("offsetMs"), corrected.getLong("offsetMs"));
        assertEquals(recovered.getString("createdAt"), corrected.getString("createdAt"));
        assertOriginalUnchanged(audio, finalAudio);
        assertEquals(bytes, mediaDigest(finalAudio));
    }

    private void recreateWithMarkerLabel(String label) throws Exception {
        notebook.recreate();
        awaitNotebookReady();
        onMarkerDialog(dialog -> assertEquals(label,
                ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).getText().toString()));
    }

    private void failMarkerSubmission(String label) throws Exception {
        TestDocumentsProvider.failNextWorkingIndexWriteAfterTruncate(projectUri);
        onMarkerDialog(dialog -> {
            ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label);
            assertTrue(dialog.findViewById(EntryViewer.MARKER_SAVE_ID).performClick());
        });
        await("failed marker publication leaves the same editor available for retry", 15_000, () -> {
            AtomicBoolean failed = new AtomicBoolean();
            onEntryViewer(viewer -> {
                AlertDialog dialog = (AlertDialog) readField(viewer, "markerDialog");
                if (dialog != null && dialog.isShowing()) {
                    EditText input = dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID);
                    failed.set(input.isEnabled() && input.getError() != null
                            && dialog.findViewById(EntryViewer.MARKER_SAVE_ID).isEnabled());
                }
            });
            return failed.get();
        });
    }

    @Test public void tagsAndAllWordSearchSurviveFilesDialogAndRecreation() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        quickRecordGesture(0, 120);
        awaitNoteDialog();
        saveTaggedNote(null, "Lens alignment\nBlue optical bench.", "Bench, OPTICS, bench");
        JSONObject optics = awaitTextEntry("Lens alignment\nBlue optical bench.");
        assertTagSet(optics, "bench", "optics");
        longPressRecent();
        saveTaggedNote("Alignment reference", "Blue optics alignment reference.", "Bench, optics");
        optics = readEntry(optics.getString("id"));
        assertEquals("Alignment reference", optics.getString("title"));
        assertEquals("Blue optics alignment reference.", optics.getString("text"));
        assertTagSet(optics, "bench", "optics");
        String vacuumId = UUID.randomUUID().toString();
        store.saveText(projectUri, vacuumId, "Vacuum pressure baseline", new JSONObject(), new JSONArray().put("vacuum"));
        store.updateEntry(projectUri, vacuumId, "Vacuum reference", null);
        notebook.recreate();
        awaitNotebookReady();
        JSONObject audio = captureAudioWithNativeMarker(null, 600, 1700);
        String audioEntry = ownedEntryId;
        String audioId = audio.getString("id");
        String markerId = audio.getJSONArray("markers").getJSONObject(0).getString("id");
        store.updateAudioMarker(projectUri, audioEntry, audioId, markerId, "Blue checkpoint");
        store.updateEntry(projectUri, audioEntry, "Pump sounds", null, new JSONObject(), new JSONArray().put("bench"));
        notebook.recreate();
        awaitNotebookReady();
        awaitRecentTitle("Pump sounds");
        openAllNotesFromRecent();
        assertNotesMatch(new String[]{"Alignment reference", "Vacuum reference", "Pump sounds"}, new String[]{});
        setNotesQuery("bEnCh CHECKPOINT");
        assertNotesMatch(new String[]{"Pump sounds"}, new String[]{"Alignment reference", "Vacuum reference"});
        setNotesQuery("ALIGNMENT oPtIcS");
        assertNotesMatch(new String[]{"Alignment reference"}, new String[]{"Pump sounds", "Vacuum reference"});
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.clear_note_filters).performClick()));
        onNotebook(activity -> {
            View chip = describedView(activity.getWindow().getDecorView(), "Filter tag bench");
            assertNotNull(chip);
            assertTrue(chip.performClick());
        });
        assertNotesMatch(new String[]{"Alignment reference", "Pump sounds"}, new String[]{"Vacuum reference"});
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.markers_filter).performClick()));
        setNotesQuery("BLUE bench");
        assertNotesMatch(new String[]{"Pump sounds"}, new String[]{"Alignment reference", "Vacuum reference"});
        notebook.recreate();
        await("filtered notes restore after recreation", 10_000, () -> {
            AtomicBoolean restored = new AtomicBoolean();
            onNotebook(activity -> restored.set(activity.findViewById(R.id.notes_search).isShown()
                    && "BLUE bench".equals(((EditText) activity.findViewById(R.id.notes_search)).getText().toString())
                    && activity.findViewById(R.id.markers_filter).isSelected()));
            return restored.get();
        });
        assertNotesMatch(new String[]{"Pump sounds"}, new String[]{"Alignment reference", "Vacuum reference"});
        onNotebook(activity -> assertTrue(describedView(activity.getWindow().getDecorView(), "Filter tag bench").isSelected()));
        saveScreenshot("notes-search-tags-markers.png");
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.close_notes).performClick()));
        awaitNotebookReady();
        awaitRecentTitle("Pump sounds");
        openFilesDialog();
        onFilesDialog(dialog -> {
            assertTrue(dialog.findViewById(R.id.open_project_folder).isEnabled());
            assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
        });
        onNotebook(activity -> {
            assertEquals("Opening files must not clear the saved search query", "BLUE bench",
                    ((EditText) activity.findViewById(R.id.notes_search)).getText().toString());
            assertTrue(activity.findViewById(R.id.markers_filter).isSelected());
            assertTrue(describedView(activity.getWindow().getDecorView(), "Filter tag bench").isSelected());
        });
        assertEquals("Opening files cannot remove notes hidden by the current filters", 3,
                store.readProject(projectUri).getJSONArray("entries").length());
        awaitNotebookReady();
        swipeRecentCard(-80, MotionEvent.ACTION_UP);
        await("filtered notes reopen at their settled position", 10_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                View sheet = activity.findViewById(R.id.notes_sheet);
                shown.set(sheet.isShown() && Math.abs(sheet.getTranslationY()) < 1
                        && activity.findViewById(R.id.notes_search).isShown()
                        && !activity.findViewById(R.id.record_button).isShown());
            });
            return shown.get();
        });
        assertNotesMatch(new String[]{"Pump sounds"}, new String[]{"Alignment reference", "Vacuum reference"});
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.clear_note_filters).performClick()));
        assertNotesMatch(new String[]{"Alignment reference", "Vacuum reference", "Pump sounds"}, new String[]{});
        openEntryFromAllNotes("Alignment reference");
        onEntryViewer(viewer -> {
            TextView tags = viewer.findViewById(EntryViewer.ENTRY_TAGS_ID);
            assertNotNull(tags);
            assertTrue(tags.getText().toString().contains("bench"));
            assertTrue(tags.getText().toString().contains("optics"));
        });
        assertTagSet(readEntry(optics.getString("id")), "bench", "optics");
    }

    private JSONObject captureAudioWithNativeMarker(String attachEntryId, long markerAtMs, long stopAtMs) throws Exception {
        awaitNotebookReady();
        int previousAudioCount = mediaOfKind(store.readProject(projectUri), "audio").length();
        if (attachEntryId != null) {
            openRecentEntry();
            onEntryViewer(viewer -> {
                View attach = describedView(viewer.findViewById(EntryViewer.VIEWER_ROOT_ID), "Attach audio");
                assertNotNull(attach);
                assertTrue(attach.performClick());
            });
            awaitNotebookReady();
        }
        onNotebook(this::beginRecordTouch);
        await("held original reaches the marker input moment", 15_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= markerAtMs);
        RecordingService.Snapshot started = RecordingService.snapshot();
        ownedEntryId = started.entryId;
        if (attachEntryId != null) assertEquals(attachEntryId, started.entryId);
        onNotebook(activity -> {
            View marker = activity.findViewById(R.id.add_marker);
            assertTrue(marker.isShown());
            assertTrue(marker.isEnabled());
            recordTouch.tapSecondPointer(marker);
            assertHeldNarration(started);
        });
        await("native second-pointer tap writes one marker while the original finger stays held", 10_000,
                () -> RecordingService.snapshot().markerCount == 1);
        assertNull(RecordingService.snapshot().markerError);
        assertHeldNarration(started);
        if (attachEntryId != null) saveScreenshot("recording-marker-count.png");
        await("narration continues beyond the marker", 10_000,
                () -> recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= stopAtMs);
        onNotebook(activity -> recordTouch.send(MotionEvent.ACTION_UP, 0, 0));
        await("release saves the marked original", 20_000,
                () -> recordingState(RecordingService.State.IDLE)
                        && mediaOfKind(store.readProject(projectUri), "audio").length() == previousAudioCount + 1);
        awaitNotebookReady();
        JSONArray media = readEntry(started.entryId).getJSONArray("media");
        for (int i = 0; i < media.length(); i++) {
            JSONObject item = media.getJSONObject(i);
            if ("audio".equals(item.optString("kind"))
                    && Instant.parse(item.getString("startedAt")).toEpochMilli() == started.startedAt) {
                assertEquals(1, item.getJSONArray("markers").length());
                assertEquals(item.getString("id"), item.getJSONArray("markers").getJSONObject(0).getString("mediaId"));
                assertEncodedAudio(store.mediaUri(projectUri, item.getString("path")));
                await("the recent card shows the published recording and accepts taps", 10_000, () -> {
                    AtomicBoolean ready = new AtomicBoolean();
                    onNotebook(activity -> {
                        List<?> entries = (List<?>) readField(activity, "allNotes");
                        if (entries.isEmpty()) return;
                        JSONObject latest = (JSONObject) entries.get(0);
                        if (!started.entryId.equals(latest.optString("id")) || latest.optBoolean("_pending")) return;
                        JSONArray clips = latest.optJSONArray("media");
                        for (int j = 0; clips != null && j < clips.length(); j++)
                            if (item.optString("id").equals(clips.optJSONObject(j).optString("id"))) ready.set(true);
                    });
                    return ready.get();
                });
                return item;
            }
        }
        throw new AssertionError("The marked original is missing from its captured entry");
    }

    private JSONObject readEntry(String entryId) throws Exception {
        JSONArray entries = store.readProject(projectUri).getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++)
            if (entryId.equals(entries.getJSONObject(i).optString("id"))) return entries.getJSONObject(i);
        throw new AssertionError("Missing entry " + entryId);
    }

    private static JSONObject mediaById(JSONObject entry, String id) throws Exception {
        JSONArray media = entry.getJSONArray("media");
        for (int i = 0; i < media.length(); i++)
            if (id.equals(media.getJSONObject(i).optString("id"))) return media.getJSONObject(i);
        throw new AssertionError("Missing original " + id);
    }

    private static JSONObject markerById(JSONObject media, String id) throws Exception {
        JSONArray markers = media.getJSONArray("markers");
        for (int i = 0; i < markers.length(); i++)
            if (id.equals(markers.getJSONObject(i).optString("id"))) return markers.getJSONObject(i);
        return null;
    }

    private static JSONObject markerByLabel(JSONObject media, String label) throws Exception {
        JSONArray markers = media.getJSONArray("markers");
        for (int i = 0; i < markers.length(); i++)
            if (label.equals(markers.getJSONObject(i).optString("label"))) return markers.getJSONObject(i);
        return null;
    }

    private static View mediaCard(EntryViewer viewer, String mediaId) {
        View card = viewer.findViewById(EntryViewer.VIEWER_ROOT_ID).findViewWithTag(mediaId);
        assertNotNull("The original has its own inline card: " + mediaId, card);
        return card;
    }

    private static View taggedId(View view, int id, String tag) {
        if (view == null) return null;
        if (view.getId() == id && tag.equals(view.getTag())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = taggedId(group.getChildAt(i), id, tag);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View describedView(View view, String description) {
        if (view == null) return null;
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = describedView(group.getChildAt(i), description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void awaitMarkerDialog() throws Exception {
        await("marker label editor opens separately from the media", 5_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onEntryViewer(viewer -> {
                AlertDialog dialog = (AlertDialog) readField(viewer, "markerDialog");
                shown.set(dialog != null && dialog.isShowing() && dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID) != null);
            });
            return shown.get();
        });
    }

    private void onMarkerDialog(Consumer<AlertDialog> action) {
        onEntryViewer(viewer -> {
            AlertDialog dialog = (AlertDialog) readField(viewer, "markerDialog");
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            action.accept(dialog);
        });
    }

    private void saveMarkerLabel(String label) throws Exception {
        submitMarkerLabel(label);
        awaitMarkerSaved();
    }

    private void submitMarkerLabel(String label) {
        onMarkerDialog(dialog -> {
            ((EditText) dialog.findViewById(EntryViewer.MARKER_LABEL_INPUT_ID)).setText(label);
            assertTrue(dialog.findViewById(EntryViewer.MARKER_SAVE_ID).performClick());
        });
    }

    private void awaitMarkerSaved() throws Exception {
        await("marker label transaction finishes", 15_000, () -> {
            AtomicBoolean saved = new AtomicBoolean();
            onEntryViewer(viewer -> {
                AlertDialog dialog = (AlertDialog) readField(viewer, "markerDialog");
                saved.set(dialog == null || !dialog.isShowing());
            });
            return saved.get();
        });
    }

    private void saveTaggedNote(String title, String body, String tags) throws Exception {
        onNoteDialog(dialog -> ((EditText) dialog.findViewById(R.id.note_tags_input)).setText(tags));
        saveNote(title, body);
    }

    private static void assertTagSet(JSONObject entry, String... expected) throws Exception {
        JSONArray tags = entry.getJSONArray("tags");
        Set<String> actual = new java.util.HashSet<>();
        for (int i = 0; i < tags.length(); i++) actual.add(tags.getString(i));
        assertEquals("Duplicate normalized tags are not retained", actual.size(), tags.length());
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(expected)), actual);
    }

    private void setNotesQuery(String query) {
        onNotebook(activity -> ((EditText) activity.findViewById(R.id.notes_search)).setText(query));
    }

    private void assertOnlyNote(String id) {
        onNotebook(activity -> {
            ListView list = activity.findViewById(R.id.entry_list);
            assertEquals("Search must also exclude offscreen entries", 1, list.getCount());
            assertEquals(id, ((JSONObject) list.getItemAtPosition(0)).optString("id"));
        });
    }

    private void assertNotesMatch(String[] present, String[] absent) throws Exception {
        await("All notes applies the requested title/text/tag/marker filters", 10_000, () -> {
            AtomicBoolean matches = new AtomicBoolean(true);
            onNotebook(activity -> {
                View list = activity.findViewById(R.id.entry_list);
                if (!list.isShown()) matches.set(false);
                for (String title : present) if (!containsText(list, title)) matches.set(false);
                for (String title : absent) if (containsText(list, title)) matches.set(false);
            });
            return matches.get();
        });
    }

    private String mediaDigest(JSONObject media) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream input = context.getContentResolver().openInputStream(store.mediaUri(projectUri, media.getString("path")))) {
            assertNotNull(input);
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(Character.forDigit((value & 255) >>> 4, 16)).append(Character.forDigit(value & 15, 16));
        return hex.toString();
    }

    private static void assertOriginalUnchanged(JSONObject before, JSONObject after) throws Exception {
        for (String key : new String[]{"id", "path", "sha256", "bytes", "startedAt", "endedAt", "durationMs", "metadata"})
            assertEquals("Marker edits preserve original field " + key, before.optString(key), after.optString(key));
    }

    private void openCameraFromCapture(int horizontalDp) throws Exception {
        await("capture page camera action is ready", 5_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onNotebook(activity -> {
                View button = activity.findViewById(R.id.record_button);
                ready.set(button != null && button.isEnabled() && button.isShown());
            });
            return ready.get();
        });
        quickRecordGesture(horizontalDp, 0);
        assertEquals("Mic camera gestures stay inside MainActivity", Stage.RESUMED, notebookStage());
    }

    private void stopInlineCamera() throws Exception {
        // This scenario is owned until tearDown closes it (or explicitly clears it).
        if (notebook == null) return;
        onNotebook(activity -> {
            InlineCamera inline = (InlineCamera) readField(activity, "inlineCamera");
            if (inline != null) inline.stopVideo();
        });
        await("owned inline camera finishes before fixture cleanup", 20_000, this::inlineCameraIdle);
    }

    private boolean inlineCameraIdle() {
        AtomicBoolean stopped = new AtomicBoolean();
        onNotebook(activity -> {
            InlineCamera inline = (InlineCamera) readField(activity, "inlineCamera");
            stopped.set(inline == null || !inline.isBusy());
        });
        return stopped.get();
    }

    private void awaitInlineVideoRecording() throws Exception {
        await("swipe starts native inline video without another shutter step", 20_000, () -> {
            AtomicBoolean recording = new AtomicBoolean();
            onNotebook(activity -> {
                InlineCamera inline = (InlineCamera) readField(activity, "inlineCamera");
                View stop = activity.findViewById(InlineCamera.STOP_VIDEO_ID);
                TextView status = activity.findViewById(InlineCamera.STATUS_ID);
                cameraStatus = status == null ? "Missing inline camera status" : status.getText().toString();
                recording.set(inline != null && inline.isRecording() && stop != null && stop.isEnabled() && stop.isShown());
            });
            return recording.get();
        });
        assertEquals(Stage.RESUMED, notebookStage());
    }

    @Test public void shakeCallbacksAreIgnoredInSettingsBackgroundWithoutFocusAndWhenDisabled() throws Exception {
        assertTrue(preferences.edit().putBoolean("shake_recording_enabled", true).commit());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openShakeSettings();
        onNotebook(activity -> invokeShakeCallback(activity));
        assertNoRecordingFor(250);
        onSettingsDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()));
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.CREATED);
        assertEquals(Stage.STOPPED, notebookStage());
        onNotebook(activity -> invokeShakeCallback(activity));
        assertNoRecordingFor(250);
        notebook.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED);
        awaitNotebookReady();
        awaitRecordWindowFocus(true);
        try {
            onNotebook(activity -> activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE));
            awaitRecordWindowFocus(false);
            onNotebook(activity -> invokeShakeCallback(activity));
            assertNoRecordingFor(250);
        } finally {
            onNotebook(activity -> activity.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE));
        }
        awaitRecordWindowFocus(true);
        onNotebook(activity -> {
            ((MotionCaptureControls) readField(activity, "motionControls")).setEnabled(false);
            invokeShakeCallback(activity);
        });
        assertNoRecordingFor(400);
        assertEquals("Ineligible shakes create no captures or other media", 0,
                store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void shakeSettingIsSimpleAndPersistsWithoutReadingOldProfiles() throws Exception {
        String oldProfiles = "unreadable old directional profiles";
        assertTrue(preferences.edit().remove("shake_recording_enabled")
                .putBoolean("motion_controls", true).putString("motion_models_v1", oldProfiles).commit());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openShakeSettings();
        onSettingsDialog(dialog -> {
            android.widget.Switch shake = dialog.findViewById(R.id.motion_controls_switch);
            assertEquals("Shake to record", shake.getText().toString());
            assertTrue("Obsolete custom profiles do not disable the simple shake toggle", shake.isChecked());
            View settings = dialog.getWindow().getDecorView();
            assertFalse(containsText(settings, "Teach motion"));
            assertFalse(containsText(settings, "Sensitivity"));
            assertFalse(containsText(settings, "Reset motion"));
            assertFalse("Settings no longer contains motion sensitivity sliders", containsSeekBar(settings));
            shake.setChecked(false);
            assertFalse(preferences.getBoolean("shake_recording_enabled", true));
            assertEquals(oldProfiles, preferences.getString("motion_models_v1", null));
        });
        saveScreenshot("shake-settings.png");
        onSettingsDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()));
        notebook.recreate();
        awaitNotebookReady();
        openShakeSettings();
        onSettingsDialog(dialog -> {
            android.widget.Switch shake = dialog.findViewById(R.id.motion_controls_switch);
            assertFalse("The simple switch survives recreation", shake.isChecked());
            shake.setChecked(true);
            assertTrue(preferences.getBoolean("shake_recording_enabled", false));
            assertEquals(oldProfiles, preferences.getString("motion_models_v1", null));
            assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
        });
        assertFalse("Changing the switch does not itself start a recording", RecordingService.isBusy());
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
    }

    private void awaitRecordWindowFocus(boolean expected) throws Exception {
        await("Record window focus becomes " + expected, 5_000, () -> {
            AtomicBoolean focused = new AtomicBoolean();
            onNotebook(activity -> focused.set(activity.hasWindowFocus()));
            return focused.get() == expected;
        });
    }

    private boolean containsSeekBar(View view) {
        if (view instanceof SeekBar) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsSeekBar(group.getChildAt(i))) return true;
        }
        return false;
    }

    private void openShakeSettings() throws Exception {
        openSettingsSection(R.id.settings_recording);
    }

    private void openSettingsSection(int id) throws Exception {
        openSettingsHome();
        onSettingsDialog(dialog -> assertTrue(dialog.findViewById(id).performClick()));
    }

    private void openSettingsHome() throws Exception {
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.settings_button).performClick()));
        await("the native Settings dialog opens", 5_000, () -> {
            AtomicBoolean showing = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "settingsDialog");
                showing.set(dialog != null && dialog.isShowing());
            });
            return showing.get();
        });
    }

    private void onSettingsDialog(Consumer<AlertDialog> action) {
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "settingsDialog");
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            action.accept(dialog);
        });
    }

    private static final long INTERRUPTED_START = 1_701_000_000_000L;
    private static final double AAC_FRAME_MS = Math.ceil(1024 * 1000.0 / 48_000);

    private File interruptedPhoneClip(String entry, boolean active) throws Exception {
        File file = store.newPendingFile("audio");
        JSONObject metadata = new JSONObject().put("capturePhase", "recording")
                .put("audio", new JSONObject().put("container", "MPEG-4").put("codec", "AAC").put("source", "MIC"))
                .put("optionalMetadata", false);
        store.beginCapture(projectUri, entry, "audio", file, INTERRUPTED_START, metadata);
        try (InputStream input = instrumentation.getContext().getAssets().open("spoken-aac-stereo.m4a");
             OutputStream output = new FileOutputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        }
        store.addPendingAudioMarker(file, "before-interruption", 500, "Observation", INTERRUPTED_START + 500);
        if (!active) {
            File journal = new File(file.getPath() + ".json");
            byte[] before = Files.readAllBytes(journal.toPath());
            store.abandonCapture(file, "Release the fixture's in-process recorder");
            Files.write(journal.toPath(), before);
        }
        return file;
    }

    @Test public void interruptedAudioChecksTheEntireTrackAndKeepsAnUnreadableOriginal() throws Exception {
        File original = interruptedPhoneClip("damaged", false);
        File journal = new File(original.getPath() + ".json");
        byte[] before = Files.readAllBytes(journal.toPath());
        JSONObject record = new JSONObject(new String(before, StandardCharsets.UTF_8));
        InterruptedAudio clip = InterruptedAudio.inspect(original, record);
        // ffprobe reports 6.218 s. Android may include one 1024-sample AAC-LC packet of padding at 48 kHz.
        assertEquals(6218, clip.durationMs(), AAC_FRAME_MS);
        byte[] truncated = java.util.Arrays.copyOf(Files.readAllBytes(original.toPath()), (int) original.length() / 2);
        Files.write(original.toPath(), truncated);
        assertThrows(IOException.class, () -> InterruptedAudio.inspect(original, record));
        ProjectStore.CaptureReview review = store.reviewUnsavedCaptures(projectUri, store.knownProjectId(projectUri));
        assertTrue(review.clips().isEmpty());
        assertTrue(review.unavailable() > 0);
        assertArrayEquals(truncated, Files.readAllBytes(original.toPath()));
        assertArrayEquals(before, Files.readAllBytes(journal.toPath()));
    }

    private ProjectStore.CaptureReview captureReview() throws Exception {
        return store.reviewUnsavedCaptures(projectUri, store.knownProjectId(projectUri));
    }

    @Test public void interruptedReviewExcludesLiveFailedUnknownAndOutOfRangeCaptures() throws Exception {
        File active = interruptedPhoneClip("active", true);
        File journal = new File(active.getPath() + ".json");
        byte[] initial = Files.readAllBytes(journal.toPath());
        try {
            assertTrue(captureReview().clips().isEmpty());
            assertArrayEquals(initial, Files.readAllBytes(journal.toPath()));
        } finally { store.abandonCapture(active, "Recorder reported failure"); }
        assertTrue(captureReview().clips().isEmpty());
        JSONObject record = new JSONObject(new String(initial, StandardCharsets.UTF_8));
        record.remove("projectId");
        Files.write(journal.toPath(), record.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(captureReview().clips().isEmpty());
        Files.write(journal.toPath(), initial);
        store.addPendingAudioMarker(active, "past-the-end", 30_000, "Keep me", INTERRUPTED_START + 30_000);
        byte[] outOfRange = Files.readAllBytes(journal.toPath());
        assertTrue(captureReview().clips().isEmpty());
        store.retryPending();
        assertArrayEquals(outOfRange, Files.readAllBytes(journal.toPath()));
        assertTrue(active.exists());
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void recoveryRechecksTheOriginalAndEveryMarkerBeforeStaging() throws Exception {
        File file = interruptedPhoneClip("verify", false);
        File journal = new File(file.getPath() + ".json");
        InterruptedAudio reviewed = captureReview().clips().get(0);
        byte[] initial = Files.readAllBytes(file.toPath());
        byte[] changed = initial.clone();
        changed[changed.length / 2] ^= 1;
        Files.write(file.toPath(), changed);
        assertThrows(IOException.class, () -> store.recoverInterruptedAudio(reviewed));
        assertArrayEquals(changed, Files.readAllBytes(file.toPath()));
        Files.write(file.toPath(), initial);
        store.addPendingAudioMarker(file, "added-later", 600, "Another", INTERRUPTED_START + 600);
        byte[] updated = Files.readAllBytes(journal.toPath());
        assertThrows(IOException.class, () -> store.recoverInterruptedAudio(reviewed));
        assertArrayEquals(updated, Files.readAllBytes(journal.toPath()));
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
        InterruptedAudio fresh = captureReview().clips().get(0);
        store.recoverInterruptedAudio(fresh);
        assertThrows(IOException.class, () -> store.recoverInterruptedAudio(fresh));
        await("the reviewed recording publishes once", 15_000,
                () -> !file.exists() && !journal.exists() && !ProjectPublisher.snapshot().running);
        JSONArray media = readEntry("verify").getJSONArray("media");
        assertEquals(1, media.length());
        assertEquals(2, media.getJSONObject(0).getJSONArray("markers").length());
    }

    @Test public void interruptedAudioCannotMoveToAnotherOrReplacedProject() throws Exception {
        File file = interruptedPhoneClip("original", false);
        File journal = new File(file.getPath() + ".json");
        byte[] before = Files.readAllBytes(journal.toPath());
        InterruptedAudio reviewed = captureReview().clips().get(0);
        Uri root = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, "root:" + fixtureRoot.getName());
        Uri other = store.createWorkingProject(root, "Other notebook");
        store.setCurrentProject(other);
        assertTrue(store.reviewUnsavedCaptures(other, store.knownProjectId(other)).clips().isEmpty());
        assertThrows(IOException.class, () -> store.recoverInterruptedAudio(reviewed));
        assertEquals(0, store.readProject(other).getJSONArray("entries").length());
        store.setCurrentProject(projectUri);
        replaceOpenNotebook();
        assertThrows(IOException.class, () -> store.recoverInterruptedAudio(reviewed));
        assertEquals(reviewed.projectId(), store.knownProjectId(projectUri));
        assertEquals(reviewed.projectId(), store.readCachedProject(projectUri).getString("id"));
        assertThrows(IOException.class, () -> store.reviewUnsavedCaptures(projectUri, reviewed.projectId()));
        assertEquals(reviewed.projectId(), store.knownProjectId(projectUri));
        assertEquals(reviewed.projectId(), store.readCachedProject(projectUri).getString("id"));
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
        assertTrue(captureReview().clips().isEmpty());
        assertArrayEquals(before, Files.readAllBytes(journal.toPath()));
        assertTrue(file.exists());
    }

    private File ownedAudioJournal() throws Exception {
        RecordingService.Snapshot live = RecordingService.snapshot();
        assertEquals(projectUri, live.projectUri);
        File pending = new File(context.getFilesDir(), "pending-captures");
        File[] journals = pending.listFiles((directory, name) -> name.endsWith(".m4a.json"));
        assertNotNull(journals);
        File owned = null;
        for (File path : journals) {
            JSONObject record = new JSONObject(new String(Files.readAllBytes(path.toPath()), StandardCharsets.UTF_8));
            if (projectUri.toString().equals(record.optString("projectUri")) && live.entryId.equals(record.optString("entryId")))
                owned = path;
        }
        assertNotNull(owned);
        return owned;
    }

    @Test public void lateRecoveryCannotClearANewerFailureOrInterruptAnotherTakeInTheSameEntry() throws Exception {
        String entryId = "repeat-takes";
        File earlier = interruptedPhoneClip(entryId, false);
        InterruptedAudio recovered = captureReview().clips().get(0);
        store.recoverInterruptedAudio(recovered);
        await("the interrupted take is saved", 20_000, () -> !earlier.exists() && !ProjectPublisher.snapshot().running);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        Context unavailable = new android.content.ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public android.content.ComponentName startForegroundService(Intent intent) { return null; }
        };
        onNotebook(activity -> {
            RecordingService.start(unavailable, projectUri, entryId);
            RecordingService.Snapshot failure = RecordingService.snapshot();
            assertEquals(RecordingService.State.ERROR, failure.state);
            RecordingService.acknowledgeRecovery(context, recovered);
            assertSame(failure, RecordingService.snapshot());
            RecordingService.start(activity, projectUri, entryId);
            RecordingService.lock(activity);
        });
        await("a new take on the same entry starts", 15_000, () ->
                recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1200);
        RecordingService.Snapshot take = RecordingService.snapshot();
        assertEquals(entryId, take.entryId);
        assertTrue(take.locked);
        RecordingService.acknowledgeRecovery(context, recovered);
        assertSame("A late recovery may not replace a new recording", take, RecordingService.snapshot());
        onNotebook(activity -> RecordingService.stop(activity));
        await("both takes are saved", 20_000, () -> recordingState(RecordingService.State.IDLE)
                && readEntry(entryId).getJSONArray("media").length() == 2);
    }

    @Test public void stoppedAudioCanBeReviewedAfterJournalFailureWithoutRestart() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.record_button).performClick()));
        await("a live recording has enough audio to finalize", 15_000,
                () -> recordingState(RecordingService.State.RECORDING) && RecordingService.snapshot().elapsedMs() >= 1200);
        File owned = ownedAudioJournal();
        byte[] original = Files.readAllBytes(owned.toPath());
        try {
            Files.write(owned.toPath(), new byte[]{'{'});
            onNotebook(activity -> RecordingService.stop(activity));
            await("finalizing the local journal fails", 15_000,
                    () -> RecordingService.snapshot().state == RecordingService.State.ERROR);
            assertTrue(RecordingService.snapshot().error, RecordingService.snapshot().error.contains("journal"));
        } finally { Files.write(owned.toPath(), original); }
        JSONObject restored = new JSONObject(new String(original, StandardCharsets.UTF_8));
        assertEquals("recording", restored.getJSONObject("metadata").getString("capturePhase"));
        File stopped = new File(owned.getParentFile(), restored.getString("file"));
        InterruptedAudio.inspect(stopped, restored);
        File truncated = new File(fixtureRoot, "missing-last-byte.m4a");
        byte[] bytes = Files.readAllBytes(stopped.toPath());
        Files.write(truncated.toPath(), java.util.Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(IOException.class, () -> InterruptedAudio.inspect(truncated, restored));
        ProjectStore.CaptureReview review = captureReview();
        assertEquals("Stopped audio is no longer active after a failed save", 1, review.clips().size());
        assertEquals(owned.getName(), review.clips().get(0).captureId() + ".m4a.json");
        assertArrayEquals(original, Files.readAllBytes(owned.toPath()));
        await("the recording error is visible", 5_000, () -> {
            AtomicBoolean visible = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "recordingDialog");
                if (dialog != null && dialog.isShowing()) visible.set(dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            });
            return visible.get();
        });
        openSettingsSection(R.id.settings_storage);
        onSettingsDialog(dialog -> assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick()));
        AlertDialog prompt = awaitRecoveryDialog();
        onNotebook(activity -> assertTrue(prompt.getButton(AlertDialog.BUTTON_POSITIVE).performClick()));
        await("the recovered original is published", 20_000,
                () -> !owned.exists() && !stopped.exists() && !ProjectPublisher.snapshot().running);
        assertEquals("Recovering this recording clears its failure", RecordingService.State.IDLE, RecordingService.snapshot().state);
        assertNull(RecordingService.snapshot().error);
        notebook.recreate();
        awaitNotebookReady();
        onNotebook(activity -> assertNull(readField(activity, "recordingDialog")));
    }

    private AlertDialog awaitRecoveryDialog() throws Exception {
        AtomicReference<AlertDialog> prompt = new AtomicReference<>();
        await("a confirmation is visible", 10_000, () -> {
            onNotebook(activity -> prompt.set((AlertDialog) readField(activity, "recoveryDialog")));
            return prompt.get() != null && prompt.get().isShowing();
        });
        return prompt.get();
    }

    @Test public void quickRecordingClosesAudioRecoveryAndLeavesTheOriginalAlone() throws Exception {
        File file = interruptedPhoneClip("unconfirmed", false);
        notebook = ActivityScenario.launch(new Intent(context, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        awaitNotebookReady();
        openSettingsSection(R.id.settings_storage);
        onSettingsDialog(dialog -> assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick()));
        startQuickRecordingOver(awaitRecoveryDialog());
        assertTrue(file.exists());
        assertEquals(1, captureReview().clips().size());
        assertEquals(1, store.readProject(projectUri).getJSONArray("entries").length());
    }

    @Test public void quickRecordingClosesWatchStatusBeforeItStarts() throws Exception {
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openSettingsHome();
        onSettingsDialog(dialog -> {
            ArrayList<View> links = new ArrayList<>();
            dialog.getWindow().getDecorView().findViewsWithText(links, "Watch recordings", View.FIND_VIEWS_WITH_TEXT);
            assertEquals(1, links.size());
            assertTrue(links.get(0).performClick());
        });
        AtomicReference<AlertDialog> status = new AtomicReference<>();
        onNotebook(activity -> status.set((AlertDialog) readField(activity, "watchDialog")));
        assertTrue(status.get().isShowing());
        startQuickRecordingOver(status.get());
        assertEquals(1, store.readProject(projectUri).getJSONArray("entries").length());
    }

    private void startQuickRecordingOver(AlertDialog prompt) throws Exception {
        RecordingService.Snapshot previous = RecordingService.snapshot();
        onNotebook(activity -> {
            activity.onNewIntent(RecordingShortcuts.recordIntent(context));
            assertFalse("The shortcut must not wait behind a dialog", prompt.isShowing());
        });
        await("quick capture starts with the dialog out of the way", 15_000, () ->
                RecordingService.snapshot() != previous && recordingState(RecordingService.State.RECORDING)
                        && RecordingService.snapshot().elapsedMs() >= 1200);
        assertEquals(projectUri, RecordingService.snapshot().projectUri);
        instrumentation.runOnMainSync(() -> RecordingService.stop(context));
        await("quick capture finishes", 15_000, () -> !RecordingService.isBusy() && !ProjectPublisher.snapshot().running);
    }

    @Test public void closingStorageCancelsAQueuedReviewBeforeTheNextEdit() throws Exception {
        interruptedPhoneClip("cancel", false);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openSettingsSection(R.id.settings_storage);
        AtomicReference<ExecutorService> io = new AtomicReference<>();
        onNotebook(activity -> io.set((ExecutorService) readField(activity, "io")));
        CountDownLatch gate = new CountDownLatch(1);
        var barrier = io.get().submit(() -> gate.await(10, TimeUnit.SECONDS));
        AtomicInteger reads = TestDocumentsProvider.monitorReads(store.children(projectUri).get("index.json").uri, 0);
        try {
            onSettingsDialog(dialog -> {
                assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick());
                assertTrue(dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
            });
            instrumentation.waitForIdleSync();
        } finally { gate.countDown(); }
        assertTrue(barrier.get(5, TimeUnit.SECONDS));
        io.get().submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals("Leaving Storage should discard the read-only scan", 0, reads.get());
        assertEquals(1, captureReview().clips().size());
    }

    @Test public void interruptedReviewKeepsValidAudioBesideBrokenAndUnconfirmedClips() throws Exception {
        File valid = interruptedPhoneClip("eligible", false);
        File empty = interruptedPhoneClip("empty", false);
        Files.write(empty.toPath(), new byte[0]);
        File preparing = interruptedPhoneClip("not-started", false);
        File journal = new File(preparing.getPath() + ".json");
        JSONObject record = new JSONObject(new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8));
        record.getJSONObject("metadata").put("capturePhase", "preparing");
        Files.write(journal.toPath(), record.toString().getBytes(StandardCharsets.UTF_8));
        ProjectStore.CaptureReview review = captureReview();
        assertEquals(1, review.clips().size());
        assertEquals(ProjectStore.captureIdFor(valid), review.clips().get(0).captureId());
        assertTrue(review.unavailable() >= 2);
        assertTrue(empty.exists());
        assertTrue(preparing.exists());
    }

    private File olderRecording() throws Exception {
        File original = interruptedPhoneClip("old-clip", false);
        File journal = new File(original.getPath() + ".json");
        JSONObject queued = new JSONObject(new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8));
        queued.remove("projectId");
        queued.getJSONObject("metadata").put("capturePhase", "finalized");
        queued.put("finalized", true).put("status", "complete").put("endedAtMs", INTERRUPTED_START + 6218);
        byte[] earlier = queued.toString().getBytes(StandardCharsets.UTF_8);
        Files.write(journal.toPath(), earlier);
        return original;
    }

    private void awaitOlderSaveStatus() throws Exception {
        await("the capture screen offers to review the older save", 10_000, () -> {
            AtomicBoolean visible = new AtomicBoolean();
            onNotebook(activity -> {
                TextView status = activity.findViewById(R.id.record_status);
                visible.set(status.isShown() && status.getText().toString().contains("Review older saves"));
            });
            return visible.get();
        });
    }

    @Test public void upgradedRecordingNeedsAnExplicitDestinationAndKeepsItsMarkers() throws Exception {
        File original = olderRecording();
        File journal = new File(original.getPath() + ".json");
        byte[] earlier = Files.readAllBytes(journal.toPath());
        String digest = ProjectStore.digest(Files.newInputStream(original.toPath())).hex;
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        awaitOlderSaveStatus();
        onNotebook(activity -> {
            assertTrue(((List<?>) readField(activity, "allNotes")).isEmpty());
            assertTrue(activity.findViewById(R.id.record_status).performClick());
        });
        AlertDialog prompt = awaitRecoveryDialog();
        onNotebook(activity -> {
            String details = ((TextView) prompt.findViewById(android.R.id.message)).getText().toString();
            assertTrue(details, details.contains("Older audio"));
            assertTrue(details, details.contains("Native capture integration"));
            assertTrue(prompt.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
        });
        assertArrayEquals(earlier, Files.readAllBytes(journal.toPath()));
        assertEquals(0, store.retryPending());
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
        onSettingsDialog(dialog -> assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick()));
        AlertDialog confirmed = awaitRecoveryDialog();
        onNotebook(activity -> assertTrue(confirmed.getButton(AlertDialog.BUTTON_POSITIVE).performClick()));
        await("older audio is published once and its private copy released", 20_000,
                () -> !original.exists() && !journal.exists() && !ProjectPublisher.snapshot().running);
        JSONArray media = readEntry("old-clip").getJSONArray("media");
        assertEquals(1, media.length());
        JSONObject audio = media.getJSONObject(0);
        assertEquals(digest, mediaDigest(audio));
        assertEquals("complete", audio.getString("status"));
        assertEquals(6218, audio.getLong("durationMs"));
        assertEquals("before-interruption", audio.getJSONArray("markers").getJSONObject(0).getString("id"));
    }

    @Test public void unsavedJpegCanBeReviewedAndPublishedWithoutChangingItsBytes() throws Exception {
        File original = store.newPendingFile("photo");
        File journal = new File(original.getPath() + ".json");
        try {
            long request = System.currentTimeMillis();
            store.beginCapture(projectUri, "camera-recovery", "photo", original, request,
                    new JSONObject().put("timeSource", "capture_request_wall_clock"));
            Bitmap source = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
            try (FileOutputStream output = new FileOutputStream(original)) {
                source.eraseColor(Color.BLUE);
                assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, output));
                output.getFD().sync();
            } finally { source.recycle(); }
            String digest = ProjectStore.digest(Files.newInputStream(original.toPath())).hex;
            store.releaseStoppedCapture(original);
            notebook = ActivityScenario.launch(MainActivity.class);
            awaitNotebookReady();
            openSettingsSection(R.id.settings_storage);
            onSettingsDialog(dialog -> assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick()));
            AlertDialog prompt = awaitRecoveryDialog();
            onNotebook(activity -> {
                String details = ((TextView) prompt.findViewById(android.R.id.message)).getText().toString();
                assertTrue(details, details.contains("Interrupted photo"));
                assertTrue(prompt.getButton(AlertDialog.BUTTON_NEGATIVE).performClick());
            });
            assertTrue(original.exists());
            assertEquals(0, store.retryPending());
            onSettingsDialog(dialog -> assertTrue(dialog.findViewById(R.id.review_unsaved_captures).performClick()));
            AlertDialog confirmed = awaitRecoveryDialog();
            onNotebook(activity -> assertTrue(confirmed.getButton(AlertDialog.BUTTON_POSITIVE).performClick()));
            await("the recovered JPEG publishes once", 20_000,
                    () -> !original.exists() && !journal.exists() && !ProjectPublisher.snapshot().running);
            JSONArray saved = readEntry("camera-recovery").getJSONArray("media");
            assertEquals(1, saved.length());
            JSONObject photo = saved.getJSONObject(0);
            assertEquals("interrupted", photo.getString("status"));
            assertEquals(digest, mediaDigest(photo));
            assertEquals(request, Instant.parse(photo.getString("startedAt")).toEpochMilli());
            assertTrue(photo.getJSONObject("metadata").has("recoveredAt"));
        } finally {
            store.releaseStoppedCapture(original);
            Files.deleteIfExists(original.toPath());
            Files.deleteIfExists(journal.toPath());
        }
    }

    @Test public void recoveringInterruptedPhoneAudioRequiresConfirmationAndKeepsMarkers() throws Exception {
        File original = interruptedPhoneClip("interrupted", false);
        String digest = ProjectStore.digest(Files.newInputStream(original.toPath())).hex;
        String captureId = ProjectStore.captureIdFor(original);
        File journal = new File(original.getPath() + ".json");
        byte[] before = Files.readAllBytes(journal.toPath());
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openSettingsSection(R.id.settings_storage);
        onSettingsDialog(dialog -> {
            View review = dialog.findViewById(R.id.review_unsaved_captures);
            assertNotNull("Project storage offers interrupted audio review", review);
            assertTrue(review.performClick());
        });
        await("recovery describes its estimated end time", 10_000, () -> {
            AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
            if (root == null) return false;
            try {
                List<AccessibilityNodeInfo> messages = root.findAccessibilityNodeInfosByText("estimated");
                try { return !messages.isEmpty(); }
                finally { for (AccessibilityNodeInfo node : messages) node.recycle(); }
            } finally { root.recycle(); }
        });
        assertArrayEquals(before, Files.readAllBytes(journal.toPath()));
        assertEquals(0, store.readProject(projectUri).getJSONArray("entries").length());
        AccessibilityServiceInfo info = instrumentation.getUiAutomation().getServiceInfo();
        int previousFlags = info.flags;
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        instrumentation.getUiAutomation().setServiceInfo(info);
        try {
            await("confirm recovery", 5_000, () ->
                    performDialogAction("android:id/button1", AccessibilityNodeInfo.ACTION_CLICK, null));
        } finally {
            info.flags = previousFlags;
            instrumentation.getUiAutomation().setServiceInfo(info);
        }
        await("publication verifies and releases the pending recording", 20_000,
                () -> !original.exists() && !journal.exists() && !ProjectPublisher.snapshot().running);
        JSONArray media = readEntry("interrupted").getJSONArray("media");
        assertEquals(1, media.length());
        JSONObject audio = media.getJSONObject(0);
        assertEquals(captureId, audio.getString("id"));
        assertEquals(digest, mediaDigest(audio));
        assertEquals("interrupted", audio.getString("status"));
        assertEquals(INTERRUPTED_START, Instant.parse(audio.getString("startedAt")).toEpochMilli());
        long duration = audio.getLong("durationMs");
        assertEquals(6218, duration, AAC_FRAME_MS);
        assertEquals(INTERRUPTED_START + duration, Instant.parse(audio.getString("endedAt")).toEpochMilli());
        JSONObject metadata = audio.getJSONObject("metadata");
        assertEquals(duration, metadata.getLong("encodedDurationMs"));
        assertTrue(metadata.getString("endedAtSource").contains("estimated"));
        assertFalse(metadata.has("monotonicDurationMs"));
        assertFalse(metadata.has("endSnapshot"));
        assertFalse(metadata.getBoolean("optionalMetadata"));
        assertEquals("finalized", metadata.getString("capturePhase"));
        assertEquals("before-interruption", audio.getJSONArray("markers").getJSONObject(0).getString("id"));
        assertEquals(500, audio.getJSONArray("markers").getJSONObject(0).getLong("offsetMs"));
    }

    @Test public void darkDefaultAndLightSelectionSurviveActivityRecreation() throws Exception {
        assertFalse(preferences.contains("dark_mode"));
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        assertCapturePageOnly();
        onNotebook(activity -> assertEquals(Color.parseColor("#91C5FF"), accent(activity)));
        openSettingsSection(R.id.settings_appearance);
        AccessibilityServiceInfo info = instrumentation.getUiAutomation().getServiceInfo();
        int previousFlags = info.flags;
        info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        instrumentation.getUiAutomation().setServiceInfo(info);
        try {
            await("dark-mode switch appears in Settings", 5_000,
                    () -> accessibilitySwitch(false));
            assertTrue("Dark mode defaults on in the Settings control", accessibilitySwitch(true));
            await("light-mode preference is committed", 5_000,
                    () -> preferences.contains("dark_mode") && !preferences.getBoolean("dark_mode", true));
            await("recreated activity uses the light blue theme", 10_000,
                    () -> currentAccent() == Color.parseColor("#2C68B2"));
            notebook.recreate();
            awaitNotebookReady();
            assertCapturePageOnly();
            assertFalse(preferences.getBoolean("dark_mode", true));
            onNotebook(activity -> assertEquals(Color.parseColor("#2C68B2"), accent(activity)));
            awaitNotebookResumed();
            saveScreenshot("native-light.png");
        } finally {
            info.flags = previousFlags;
            instrumentation.getUiAutomation().setServiceInfo(info);
        }
    }

    private File unusedModelSlot(SpeechModel model) throws Exception {
        org.junit.Assume.assumeTrue("A dedicated device with no pending recordings is required",
                !RecordingService.isBusy() && !ProjectPublisher.snapshot().running && store.pendingCount() == 0);
        File installed = new File(context.getNoBackupFilesDir(), model.id);
        File staging = new File(installed.getPath() + ".pending");
        org.junit.Assume.assumeTrue("The device already has a speech model in this slot",
                !installed.exists() && !staging.exists());
        File queue = new File(context.getFilesDir(), "pending-transcripts");
        await("the previous recording's transcription job finishes", 30_000, () -> {
            String[] pending = queue.list();
            return Files.notExists(queue.toPath()) || (pending != null && pending.length == 0);
        });
        assertFalse(RecordingService.isBusy() || ProjectPublisher.snapshot().running);
        assertEquals(0, store.pendingCount());
        return installed;
    }

    @Test public void clearingThePreparedSmallModelRequiresConfirmationAndKeepsOfflineAvailability() throws Exception {
        File directory = new File(context.getNoBackupFilesDir(), SpeechModel.SMALL.id);
        boolean prepared = directory.isDirectory();
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openSettingsSection(R.id.settings_transcription);
        onSettingsDialog(dialog -> {
            View page = dialog.getWindow().getDecorView();
            View action = clickableEntry(page, "Clear Small cache");
            assertNull(clickableEntry(page, "Remove " + SpeechModel.SMALL.label));
            if (prepared) {
                assertNotNull("Prepared model files can be reclaimed separately from the bundled model", action);
                assertTrue(action.performClick());
            } else assertNull(action);
        });
        if (prepared) {
            onNotebook(activity -> {
                List<?> prompts = (List<?>) readField(activity, "prompts");
                AlertDialog prompt = (AlertDialog) prompts.get(0);
                assertTrue(containsText(prompt.getWindow().getDecorView(), "offline"));
            });
            respondToRemoval(SpeechModel.SMALL, false);
            assertTrue(directory.isDirectory());
        }
        assertTrue(SpeechModels.isReady(context, SpeechModel.SMALL));
    }

    @Test public void settingsRemoveOnlyAnUnselectedSpeechModelAfterConfirmation() throws Exception {
        SpeechModel optional = SpeechModel.LGRAPH;
        File installed = unusedModelSlot(optional);
        assertTrue(installed.mkdir());
        File owned = new File(installed, "fixture-" + UUID.randomUUID());
        try {
            assertTrue(owned.createNewFile());
            SpeechModels.select(context, optional);
            notebook = ActivityScenario.launch(MainActivity.class);
            awaitNotebookReady();
            openSettingsSection(R.id.settings_transcription);
            String remove = "Remove " + optional.label;
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                View action = clickableEntry(settings, remove);
                assertTrue("The selected model cannot be removed", action == null || !action.isShown() || !action.isEnabled());
                assertTrue(clickableEntry(settings, SpeechModel.SMALL.label).performClick());
                action = clickableEntry(settings, remove);
                assertNotNull("Installed models need a removal action", action);
                assertTrue(action.isShown());
                assertTrue(action.performClick());
            });
            respondToRemoval(optional, false);
            assertTrue(owned.isFile());
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(context));
            onSettingsDialog(dialog -> assertTrue(clickableEntry(dialog.getWindow().getDecorView(), remove).performClick()));
            respondToRemoval(optional, true);
            awaitModelRemoval(optional);
            onSettingsDialog(dialog -> assertTrue(clickableEntry(dialog.getWindow().getDecorView(),
                    "Get " + optional.label).isEnabled()));
            assertFalse(installed.exists());
            assertFalse(new File(installed + ".pending").exists());
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(context));
            assertTrue(SpeechModels.isReady(context, SpeechModel.SMALL));
        } finally {
            Files.deleteIfExists(owned.toPath());
            Files.deleteIfExists(installed.toPath());
        }
    }

    private void awaitModelRemoval(SpeechModel model) throws Exception {
        await("the model is removed", 10_000, () -> {
            AtomicBoolean finished = new AtomicBoolean();
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                View get = clickableEntry(settings, "Get " + model.label);
                finished.set(get != null && get.isShown() && containsText(settings, model.label + " removed."));
            });
            return finished.get();
        });
    }

    private void respondToRemoval(SpeechModel model, boolean confirm) {
        onNotebook(activity -> {
            List<?> prompts = (List<?>) readField(activity, "prompts");
            assertEquals(1, prompts.size());
            AlertDialog prompt = (AlertDialog) prompts.get(0);
            assertTrue(prompt.isShowing());
            assertTrue(containsText(prompt.getWindow().getDecorView(), model.label));
            assertTrue(prompt.getButton(confirm ? AlertDialog.BUTTON_POSITIVE : AlertDialog.BUTTON_NEGATIVE).performClick());
        });
    }

    @Test public void fallbackToSmallDoesNotOfferRemovalOfAStillPreferredModel() throws Exception {
        SpeechModel optional = SpeechModel.FULL;
        File installed = unusedModelSlot(optional);
        assertTrue(installed.mkdir());
        try {
            assertTrue(preferences.edit().putString("transcription_model", optional.id).commit());
            SpeechModels.quarantine(context, optional);
            assertEquals(SpeechModel.SMALL, SpeechModels.selected(context));
            notebook = ActivityScenario.launch(MainActivity.class);
            awaitNotebookReady();
            openSettingsSection(R.id.settings_transcription);
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                assertNull(clickableEntry(settings, "Remove " + optional.label));
                assertTrue(containsText(settings, "Tap Small"));
                assertTrue(clickableEntry(settings, SpeechModel.SMALL.label).performClick());
                assertTrue(clickableEntry(settings, "Remove " + optional.label).performClick());
            });
            assertEquals(SpeechModel.SMALL.id, preferences.getString("transcription_model", null));
            respondToRemoval(optional, true);
            awaitModelRemoval(optional);
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                assertFalse(containsText(settings, "Select this model again to retry"));
                assertEquals(SpeechModels.isSupported(context, optional), clickableEntry(settings, "Get " + optional.label).isEnabled());
            });
        } finally { Files.deleteIfExists(installed.toPath()); }
    }

    @Test public void invalidModelFolderReportsFailureAndLetsTheUserTryAgain() throws Exception {
        SpeechModel model = SpeechModel.LGRAPH;
        File installed = unusedModelSlot(model);
        SpeechModels.select(context, SpeechModel.SMALL);
        notebook = ActivityScenario.launch(MainActivity.class);
        awaitNotebookReady();
        openSettingsSection(R.id.settings_transcription);
        onSettingsDialog(dialog -> assertTrue(clickableEntry(dialog.getWindow().getDecorView(),
                "Get " + model.label).performClick()));
        Uri source = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY,
                "root:" + fixtureRoot.getName());
        Instrumentation.ActivityMonitor picker = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, intent.getAction());
                return new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(source));
            }
        };
        instrumentation.addMonitor(picker);
        try {
            onSettingsDialog(dialog -> assertTrue(clickableEntry(dialog.getWindow().getDecorView(),
                    "Choose model folder").performClick()));
        } finally { instrumentation.removeMonitor(picker); }
        await("the installation failure is visible", 10_000, () -> {
            AtomicBoolean failed = new AtomicBoolean();
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                View get = clickableEntry(settings, "Get " + model.label);
                failed.set(containsText(settings, "Could not install " + model.label) && get != null && get.isEnabled());
            });
            return failed.get();
        });
        assertEquals(SpeechModel.SMALL, SpeechModels.selected(context));
        assertFalse(installed.exists());
        assertFalse(new File(installed + ".pending").exists());
        assertTrue(fixtureRoot.isDirectory());
    }

    @Test public void transcriptionSettingsShowAllModelsAndInstallFromAFolder() throws Exception {
        SpeechModel previous = SpeechModels.selected(context);
        boolean lgraphReady = SpeechModels.isReady(context, SpeechModel.LGRAPH);
        try {
            SpeechModels.select(context, SpeechModel.SMALL);
            notebook = ActivityScenario.launch(MainActivity.class);
            awaitNotebookReady();
            openSettingsSection(R.id.settings_transcription);
            onSettingsDialog(dialog -> {
                View settings = dialog.getWindow().getDecorView();
                for (SpeechModel model : SpeechModel.values()) assertTrue(containsText(settings, model.label));
                android.widget.RadioButton small = (android.widget.RadioButton) clickableEntry(settings, SpeechModel.SMALL.label);
                assertTrue(small.isChecked());
                assertTrue(small.isEnabled());
                if (!lgraphReady) {
                    View getModel = clickableEntry(settings, "Get " + SpeechModel.LGRAPH.label);
                    assertNotNull(getModel);
                    assertTrue(getModel.performClick());
                }
            });
            if (!lgraphReady) {
                AtomicReference<Intent> launched = new AtomicReference<>();
                Instrumentation.ActivityMonitor monitor = new Instrumentation.ActivityMonitor() {
                    @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                        launched.set(new Intent(intent));
                        return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
                    }
                };
                instrumentation.addMonitor(monitor);
                try {
                    onSettingsDialog(dialog -> {
                        View settings = dialog.getWindow().getDecorView();
                        assertTrue(containsText(settings, SpeechModel.LGRAPH.id));
                        assertTrue(clickableEntry(settings, "Download model in browser").performClick());
                    });
                    assertEquals(Intent.ACTION_VIEW, launched.get().getAction());
                    assertEquals(Uri.parse(SpeechModel.LGRAPH.downloadUrl), launched.get().getData());
                    onSettingsDialog(dialog -> assertTrue(clickableEntry(dialog.getWindow().getDecorView(),
                            "Choose model folder").performClick()));
                    assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launched.get().getAction());
                } finally { instrumentation.removeMonitor(monitor); }
                onSettingsDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()));
            }
            onSettingsDialog(dialog -> assertTrue(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()));
            onSettingsDialog(dialog -> assertNotNull(dialog.findViewById(R.id.settings_transcription)));
        } finally {
            SpeechModels.select(context, previous);
        }
    }

    private boolean accessibilitySwitch(boolean click) {
        AccessibilityNodeInfo root = instrumentation.getUiAutomation().getRootInActiveWindow();
        if (root == null) return false;
        try {
            List<AccessibilityNodeInfo> controls = root.findAccessibilityNodeInfosByViewId(context.getPackageName() + ":id/dark_mode_switch");
            try {
                for (AccessibilityNodeInfo node : controls) if (node.isVisibleToUser() && node.isEnabled()) {
                    if (!click) return true;
                    assertTrue("Default theme switch must be checked", node.isChecked());
                    return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
                return false;
            } finally { for (AccessibilityNodeInfo node : controls) node.recycle(); }
        } finally { root.recycle(); }
    }

    private void awaitNotebookReady() throws Exception {
        await("selected project loads into the notebook", 10_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onNotebook(activity -> {
                TextView project = activity.findViewById(R.id.project_title);
                View record = activity.findViewById(R.id.record_button);
                View sheet = activity.findViewById(R.id.notes_sheet);
                ready.set(project != null && project.getText().toString().contains("Native capture integration")
                        && record != null && record.getWidth() > 0 && record.isShown()
                        && sheet != null && sheet.getVisibility() == View.GONE
                        && !((Boolean) readField(activity, "projectOperation"))
                        && !((Boolean) readField(activity, "projectLoading")));
            });
            return ready.get();
        });
    }

    private void awaitNotebookResumed() throws Exception {
        await("notebook is resumed before its review screenshot", 5_000,
                () -> notebookStage() == Stage.RESUMED);
    }

    private void assertCapturePageOnly() {
        onNotebook(activity -> {
            View record = activity.findViewById(R.id.record_button);
            View entries = activity.findViewById(R.id.entry_list);
            assertNotNull(record);
            assertTrue("Capture opens with its primary recording control visible", record.isShown());
            assertTrue("The portrait capture page has a large tactile recording control",
                    record.getWidth() >= 220 * activity.getResources().getDisplayMetrics().density);
            assertTrue("Capture must not show the historical entry list", entries == null || !entries.isShown());
            assertEquals("The notes panel has finished closing", View.GONE,
                    activity.findViewById(R.id.notes_sheet).getVisibility());
            assertTrue(activity.findViewById(R.id.record_title).isShown());
            for (String name : new String[]{"tab_capture", "tab_notebook", "tab_files"}) {
                int legacyId = activity.getResources().getIdentifier(name, "id", activity.getPackageName());
                assertTrue("Retired navigation control is absent: " + name,
                        legacyId == 0 || activity.findViewById(legacyId) == null);
            }
            View files = activity.findViewById(R.id.files_button);
            View settings = activity.findViewById(R.id.settings_button);
            assertTrue(files.isShown());
            assertTrue(settings.isShown());
            assertSame("Files belongs to the Settings header", settings.getParent(), files.getParent());
            assertTrue(activity.findViewById(R.id.recent_note_card).isShown());
            int[] filesPosition = new int[2], settingsPosition = new int[2], micPosition = new int[2];
            files.getLocationOnScreen(filesPosition);
            settings.getLocationOnScreen(settingsPosition);
            record.getLocationOnScreen(micPosition);
            assertEquals("Header actions share a row", settingsPosition[1], filesPosition[1]);
            assertTrue("The Files action sits beside Settings", filesPosition[0] + files.getWidth() <= settingsPosition[0]);
            assertTrue("Header actions stay above the microphone", filesPosition[1] < micPosition[1]);
        });
    }

    private void swipePage(int direction) {
        final float[] points = new float[4];
        onNotebook(activity -> {
            View pages = activity.findViewById(R.id.capture_pages);
            float density = activity.getResources().getDisplayMetrics().density;
            int[] position = new int[2];
            pages.getLocationOnScreen(position);
            points[0] = position[0] + pages.getWidth() * (direction < 0 ? .72f : .28f);
            points[1] = position[1] + 12 * density;
            points[2] = points[0] + direction * 120 * density;
            points[3] = points[0] + direction * 140 * density;
            Rect micBounds = new Rect();
            View mic = activity.findViewById(R.id.record_button);
            if (mic.isShown() && mic.getGlobalVisibleRect(micBounds))
                assertFalse("Horizontal swipe begins outside the microphone", micBounds.contains(Math.round(points[0]), Math.round(points[1])));
        });
        long down = SystemClock.uptimeMillis();
        int[] actions = {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP};
        float[] xs = {points[0], points[2], points[3]};
        for (int i = 0; i < actions.length; i++) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), actions[i], xs[i], points[1], 0);
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            try { assertTrue("The device accepts the horizontal input", instrumentation.getUiAutomation().injectInputEvent(event, true)); }
            finally { event.recycle(); }
            SystemClock.sleep(25);
        }
    }

    private void openFilesDialog() throws Exception {
        onNotebook(activity -> assertTrue(activity.findViewById(R.id.files_button).performClick()));
        await("header Files action opens the project-file choices", 5_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "filesDialog");
                shown.set(dialog != null && dialog.isShowing() && dialog.findViewById(R.id.files_dialog) != null);
            });
            return shown.get();
        });
    }

    private void onFilesDialog(Consumer<AlertDialog> action) {
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "filesDialog");
            assertNotNull("MainActivity owns the file choices", dialog);
            assertTrue(dialog.isShowing());
            action.accept(dialog);
        });
    }

    private void awaitNoteDialog() throws Exception {
        await("downward gesture opens the native text editor", 5_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "noteDialog");
                View save = dialog == null ? null : dialog.findViewById(R.id.note_save);
                shown.set(dialog != null && dialog.isShowing() && save != null && save.isEnabled());
            });
            return shown.get();
        });
    }

    private void onNoteDialog(Consumer<AlertDialog> action) {
        onNotebook(activity -> {
            AlertDialog dialog = (AlertDialog) readField(activity, "noteDialog");
            assertNotNull("MainActivity owns the native note editor", dialog);
            assertTrue(dialog.isShowing());
            action.accept(dialog);
        });
    }

    private void saveNote(String title, String body) throws Exception {
        submitNote(title, body);
        awaitNoteSaved();
    }

    private void submitNote(String title, String body) {
        onNoteDialog(dialog -> {
            if (title != null) ((EditText) dialog.findViewById(R.id.note_title_input)).setText(title);
            ((EditText) dialog.findViewById(R.id.note_text_input)).setText(body);
            View save = dialog.findViewById(R.id.note_save);
            assertTrue(save.isEnabled());
            assertTrue(save.performClick());
        });
    }

    private void awaitNoteSaved() throws Exception {
        await("text save commits and refreshes the current project", 20_000, () -> {
            AtomicBoolean saved = new AtomicBoolean();
            onNotebook(activity -> {
                AlertDialog dialog = (AlertDialog) readField(activity, "noteDialog");
                saved.set((dialog == null || !dialog.isShowing())
                        && !((Boolean) readField(activity, "projectOperation"))
                        && !((Boolean) readField(activity, "projectLoading")));
            });
            return saved.get();
        });
    }

    private JSONObject awaitTextEntry(String expected) throws Exception {
        await("project index contains saved text", 15_000, () -> {
            JSONArray entries = store.readProject(projectUri).getJSONArray("entries");
            return entries.length() == 1 && expected.equals(entries.getJSONObject(0).optString("text"));
        });
        return store.readProject(projectUri).getJSONArray("entries").getJSONObject(0);
    }

    private void assertDefaultMetadata(JSONObject metadata) throws Exception {
        assertEquals("enabled", metadata.getJSONObject("optionalMetadata").getString("status"));
        assertEquals(Build.MODEL, metadata.getJSONObject("device").getString("model"));
        assertEquals(Build.VERSION.SDK_INT, metadata.getJSONObject("device").getInt("sdkInt"));
        assertTrue(metadata.getLong("elapsedRealtimeNanos") > 0);
        assertFalse(metadata.getJSONObject("timezone").getString("name").isEmpty());
        assertTrue(Instant.parse(metadata.getString("observedAt")).toEpochMilli() > 0);
        assertNotEquals("disabled", metadata.getJSONObject("location").getString("status"));
        assertNotEquals("permission_denied", metadata.getJSONObject("location").getString("status"));
        assertNotEquals("disabled", metadata.getJSONObject("sensors").getString("status"));
    }

    private void assertNoRecordingFor(long durationMs) {
        long until = SystemClock.elapsedRealtime() + durationMs;
        do {
            assertFalse("No recording may start while capture is expected to remain idle", RecordingService.isBusy());
            SystemClock.sleep(25);
        } while (SystemClock.elapsedRealtime() < until);
    }

    private void awaitRecentTitle(String title) throws Exception {
        await("the bottom recent card displays " + title, 10_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                TextView recent = activity.findViewById(R.id.recent_note_title);
                shown.set(recent != null && recent.isShown() && title.equals(recent.getText().toString()));
            });
            return shown.get();
        });
    }

    private void openRecentEntry() throws Exception {
        onNotebook(activity -> {
            TouchPath tap = recentCardTouch(activity);
            tap.send(MotionEvent.ACTION_DOWN, 0, 0);
            tap.send(MotionEvent.ACTION_UP, 0, 0);
        });
        awaitEntryViewer();
    }

    private TouchPath recentCardTouch(MainActivity activity) {
        View card = activity.findViewById(R.id.recent_note_card);
        View pages = activity.findViewById(R.id.capture_pages);
        assertTrue("The recent card is visible before its gesture", card.isShown());
        int[] cardPosition = new int[2];
        int[] pagesPosition = new int[2];
        card.getLocationOnScreen(cardPosition);
        pages.getLocationOnScreen(pagesPosition);
        return new TouchPath(pages,
                cardPosition[0] - pagesPosition[0] + card.getWidth() / 2f,
                cardPosition[1] - pagesPosition[1] + card.getHeight() / 2f);
    }

    private TouchPath notesRowTouch(MainActivity activity) {
        ViewGroup entries = activity.findViewById(R.id.entry_list);
        View pages = activity.findViewById(R.id.capture_pages);
        Rect viewport = new Rect();
        assertTrue("The notes scroll viewport is visible", entries.getGlobalVisibleRect(viewport));
        float density = activity.getResources().getDisplayMetrics().density;
        int[] pagesPosition = new int[2];
        pages.getLocationOnScreen(pagesPosition);
        for (int i = 0; i < entries.getChildCount(); i++) {
            View row = entries.getChildAt(i);
            if (row instanceof ViewGroup group && group.getChildCount() > 0) row = group.getChildAt(group.getChildCount() - 1);
            Rect visible = new Rect();
            if (!row.isClickable() || !row.getGlobalVisibleRect(visible)
                    || !visible.intersect(viewport) || visible.height() < 16 * density) continue;
            int x = visible.centerX();
            int y = visible.top + Math.min(visible.height() / 2, Math.round(24 * density));
            if (y + 100 * density >= viewport.bottom) continue;
            return new TouchPath(pages, x - pagesPosition[0], y - pagesPosition[1]);
        }
        throw new AssertionError("No visible note row has room for the native downward gesture");
    }

    private void swipeRecentCard(int yDp, int terminalAction) {
        onNotebook(activity -> {
            TouchPath swipe = recentCardTouch(activity);
            swipe.send(MotionEvent.ACTION_DOWN, 0, 0);
            swipe.send(MotionEvent.ACTION_MOVE, 0, yDp);
            assertTrue("The recent-card gesture commits on release, not on movement",
                    activity.findViewById(R.id.record_button).isShown());
            swipe.send(terminalAction, 0, yDp);
        });
    }

    private void assertRecentGestureStayedOnRecord() throws Exception {
        awaitNotebookReady();
        assertCapturePageOnly();
        onNotebook(activity -> {
            EntryViewer viewer = (EntryViewer) readField(activity, "entryViewer");
            AlertDialog editor = (AlertDialog) readField(activity, "noteDialog");
            assertTrue("A rejected recent-card swipe must not open the latest entry", viewer == null || !viewer.isShowing());
            assertTrue("A rejected recent-card swipe must not trigger long-press editing", editor == null || !editor.isShowing());
        });
    }

    private void longPressRecent() throws Exception {
        final TouchPath[] press = new TouchPath[1];
        onNotebook(activity -> {
            View card = activity.findViewById(R.id.recent_note_card);
            assertTrue(card.isShown());
            assertTrue(card.isLongClickable());
            press[0] = new TouchPath(card);
            press[0].send(MotionEvent.ACTION_DOWN, 0, 0);
        });
        try {
            // Exercise Android's real long-press dispatch rather than invoking its listener.
            awaitNoteDialog();
            assertTrue("Long press waits for the platform's gesture timeout",
                    SystemClock.uptimeMillis() - press[0].downTime >= ViewConfiguration.getLongPressTimeout());
        } finally {
            onNotebook(activity -> press[0].send(MotionEvent.ACTION_UP, 0, 0));
        }
    }

    private void openAllNotesFromRecent() throws Exception {
        await("camera capture completes before opening All notes", 20_000, this::inlineCameraIdle);
        awaitNotebookReady();
        swipeRecentCard(-80, MotionEvent.ACTION_UP);
        awaitAllNotesVisible();
    }

    private void awaitAllNotesVisible() throws Exception {
        await("recent-card swipe opens the full notes list within Record", 10_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                View entries = activity.findViewById(R.id.entry_list);
                View back = activity.findViewById(R.id.close_notes);
                View sheet = activity.findViewById(R.id.notes_sheet);
                shown.set(entries != null && entries.isShown()
                        && back != null && back.isShown()
                        && sheet != null && sheet.getVisibility() == View.VISIBLE && sheet.getHeight() > 0
                        && Math.abs(sheet.getTranslationY()) < 1
                        && !activity.findViewById(R.id.record_button).isShown()
                        && activity.findViewById(R.id.files_button).isShown()
                        && containsText(activity.getWindow().getDecorView(), "All notes")
                        && !((Boolean) readField(activity, "projectOperation"))
                        && !((Boolean) readField(activity, "projectLoading")));
            });
            return shown.get();
        });
        assertEquals("All notes stays in the existing Activity", Stage.RESUMED, notebookStage());
    }

    private void openEntryFromAllNotes(String titlePart) throws Exception {
        await("saved entry card appears in All notes", 10_000, () -> {
            AtomicBoolean found = new AtomicBoolean();
            onNotebook(activity -> found.set(
                    clickableEntry(activity.findViewById(R.id.entry_list), titlePart) != null));
            return found.get();
        });
        onNotebook(activity -> {
            View card = clickableEntry(activity.findViewById(R.id.entry_list), titlePart);
            assertNotNull(card);
            assertTrue("Opening a saved entry must be handled by its card", card.performClick());
        });
        awaitEntryViewer();
    }

    private void awaitEntryViewer() throws Exception {
        await("entry opens in the native inline viewer", 10_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onNotebook(activity -> {
                EntryViewer viewer = (EntryViewer) readField(activity, "entryViewer");
                shown.set(viewer != null && viewer.isShowing()
                        && viewer.findViewById(EntryViewer.VIEWER_ROOT_ID) != null);
            });
            return shown.get();
        });
        assertEquals("Opening an entry must keep the notebook Activity in the foreground",
                Stage.RESUMED, notebookStage());
    }

    private void awaitMetadataDialog() throws Exception {
        await("metadata opens separately from the entry", 5_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onEntryViewer(viewer -> {
                AlertDialog dialog = (AlertDialog) readField(viewer, "metadataDialog");
                View content = dialog == null ? null : dialog.findViewById(EntryViewer.METADATA_CONTENT_ID);
                shown.set(dialog != null && dialog.isShowing() && content != null && content.isShown());
            });
            return shown.get();
        });
    }

    private View clickableEntry(View view, String titlePart) {
        if (view == null || !view.isShown()) return null;
        if (!(view instanceof ListView) && view.isClickable() && containsText(view, titlePart)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = clickableEntry(group.getChildAt(i), titlePart);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void onEntryViewer(Consumer<EntryViewer> action) {
        onNotebook(activity -> {
            EntryViewer viewer = (EntryViewer) readField(activity, "entryViewer");
            assertNotNull("MainActivity owns the inline entry dialog", viewer);
            assertTrue("Entry dialog must still be open", viewer.isShowing());
            action.accept(viewer);
        });
    }

    private void assertLinkedPhotoAndAudioViewer(JSONObject originalPhoto) throws Exception {
        await("inline photo renders a decoded bitmap from the real JPEG", 15_000, () -> {
            AtomicBoolean decoded = new AtomicBoolean();
            onEntryViewer(viewer -> {
                ImageView image = viewer.findViewById(EntryViewer.PHOTO_ID);
                if (image != null && image.isShown() && image.getDrawable() instanceof BitmapDrawable) {
                    Bitmap bitmap = ((BitmapDrawable) image.getDrawable()).getBitmap();
                    decoded.set(bitmap != null && !bitmap.isRecycled() && bitmap.getWidth() > 0 && bitmap.getHeight() > 0);
                }
            });
            return decoded.get();
        });
        await("inline audio original becomes ready to play", 15_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onEntryViewer(viewer -> {
                View play = viewer.findViewById(EntryViewer.AUDIO_PLAY_ID);
                ready.set(play != null && play.isShown() && play.isEnabled());
            });
            return ready.get();
        });
        onEntryViewer(viewer -> {
            assertNull("Detailed metadata is not mixed into the initial media view",
                    viewer.findViewById(EntryViewer.METADATA_CONTENT_ID));
            assertNull("Metadata opens only after its separate action", readField(viewer, "metadataDialog"));
            assertPlaybackTick(viewer, false);
            assertTrue(viewer.findViewById(EntryViewer.AUDIO_PLAY_ID).performClick());
        });
        await("inline audio actually plays and advances through encoded samples", 15_000, () -> {
            AtomicBoolean playing = new AtomicBoolean();
            onEntryViewer(viewer -> {
                View play = viewer.findViewById(EntryViewer.AUDIO_PLAY_ID);
                SeekBar seek = viewer.findViewById(EntryViewer.AUDIO_SEEK_ID);
                playing.set("Pause audio".contentEquals(play.getContentDescription())
                        && seek.isEnabled() && seek.getProgress() > 0);
            });
            return playing.get();
        });
        AtomicInteger pausedPosition = new AtomicInteger();
        onEntryViewer(viewer -> {
            assertPlaybackTick(viewer, true);
            assertTrue(viewer.findViewById(EntryViewer.AUDIO_PLAY_ID).performClick());
            assertPlaybackTick(viewer, false);
            assertEquals("Play audio", viewer.findViewById(EntryViewer.AUDIO_PLAY_ID).getContentDescription().toString());
            SeekBar seek = viewer.findViewById(EntryViewer.AUDIO_SEEK_ID);
            pausedPosition.set(seek.getProgress());
            assertTrue("Pause keeps the already-played position", pausedPosition.get() > 0);
        });
        long pausedUntil = SystemClock.elapsedRealtime() + 350;
        do {
            onEntryViewer(viewer -> assertEquals("Paused audio must stop advancing",
                    pausedPosition.get(), ((SeekBar) viewer.findViewById(EntryViewer.AUDIO_SEEK_ID)).getProgress()));
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < pausedUntil);
        saveScreenshot("entry-photo-audio.png");
        onEntryViewer(viewer -> assertTrue(viewer.findViewById(EntryViewer.METADATA_BUTTON_ID).performClick()));
        await("capture metadata opens in a separate dialog", 5_000, () -> {
            AtomicBoolean shown = new AtomicBoolean();
            onEntryViewer(viewer -> {
                AlertDialog metadata = (AlertDialog) readField(viewer, "metadataDialog");
                TextView content = metadata == null ? null : metadata.findViewById(EntryViewer.METADATA_CONTENT_ID);
                shown.set(metadata != null && metadata.isShowing() && content != null && content.isShown());
            });
            return shown.get();
        });
        onEntryViewer(viewer -> {
            AlertDialog metadata = (AlertDialog) readField(viewer, "metadataDialog");
            TextView content = metadata.findViewById(EntryViewer.METADATA_CONTENT_ID);
            try {
                JSONObject displayed = new JSONObject(content.getText().toString());
                assertEquals("photo", displayed.getString("kind"));
                assertEquals(originalPhoto.getString("path"), displayed.getString("path"));
                assertEquals(originalPhoto.getString("startedAt"), displayed.getString("startedAt"));
            } catch (org.json.JSONException error) { throw new AssertionError("Metadata must preserve the original capture record", error); }
            metadata.dismiss();
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
            assertPlaybackTick(viewer, false);
        });
        awaitNotebookResumed();
    }

    private void assertInlineVideoViewer() throws Exception {
        await("native embedded video original becomes ready", 15_000, () -> {
            AtomicBoolean ready = new AtomicBoolean();
            onEntryViewer(viewer -> {
                View play = viewer.findViewById(EntryViewer.VIDEO_PLAY_ID);
                VideoView video = viewer.findViewById(EntryViewer.VIDEO_VIEW_ID);
                ready.set(play != null && play.isShown() && play.isEnabled() && video != null && video.isShown());
            });
            return ready.get();
        });
        onEntryViewer(viewer -> {
            assertPlaybackTick(viewer, false);
            assertTrue(viewer.findViewById(EntryViewer.VIDEO_PLAY_ID).performClick());
        });
        await("embedded video advances beyond the backward-seek target", 15_000, () -> {
            AtomicBoolean playing = new AtomicBoolean();
            onEntryViewer(viewer -> {
                VideoView video = viewer.findViewById(EntryViewer.VIDEO_VIEW_ID);
                SeekBar seek = viewer.findViewById(EntryViewer.VIDEO_SEEK_ID);
                // Screenshot wall time does not establish how far decoded media advanced.
                playing.set(video.isPlaying() && video.getCurrentPosition() > 600
                        && seek.getProgress() > 600);
            });
            return playing.get();
        });
        assertEquals("Video playback stays inside the notebook Activity", Stage.RESUMED, notebookStage());
        saveScreenshot("entry-video-playing.png");
        onEntryViewer(viewer -> {
            View play = viewer.findViewById(EntryViewer.VIDEO_PLAY_ID);
            assertEquals("Pause video", play.getContentDescription().toString());
            assertPlaybackTick(viewer, true);
            assertTrue(play.performClick());
            assertPlaybackTick(viewer, false);
            assertFalse("Pause stops native video playback", ((VideoView) viewer.findViewById(EntryViewer.VIDEO_VIEW_ID)).isPlaying());
            assertEquals("Play video", play.getContentDescription().toString());
            SeekBar seek = viewer.findViewById(EntryViewer.VIDEO_SEEK_ID);
            assertTrue("Playback advanced beyond the backward-seek target", seek.getProgress() > 600);
            Bundle progress = new Bundle();
            progress.putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 0);
            assertTrue("TalkBack can seek paused video back to the beginning",
                    seek.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.getId(), progress));
            assertTrue(play.performClick());
        });
        await("native video resumes after the accessibility seek", 10_000, () -> {
            AtomicBoolean playing = new AtomicBoolean();
            onEntryViewer(viewer -> playing.set(((VideoView) viewer.findViewById(EntryViewer.VIDEO_VIEW_ID)).isPlaying()));
            return playing.get();
        });
        onEntryViewer(viewer -> {
            assertTrue("The actual VideoView restarted at the requested position, not its old pause position",
                    ((VideoView) viewer.findViewById(EntryViewer.VIDEO_VIEW_ID)).getCurrentPosition() < 600);
            assertTrue(viewer.findViewById(EntryViewer.CLOSE_ID).performClick());
            assertPlaybackTick(viewer, false);
        });
        awaitNotebookResumed();
    }

    private static void assertPlaybackTick(EntryViewer viewer, boolean expected) {
        if (Build.VERSION.SDK_INT >= 29) {
            Handler handler = (Handler) readField(viewer, "main");
            Runnable tick = (Runnable) readField(viewer, "tick");
            assertEquals("Progress callbacks run only while playback is active", expected, handler.hasCallbacks(tick));
        }
    }

    /** Observe lifecycle directly; ActivityScenario.getState waits for global UI idle. */
    private Stage notebookStage() {
        AtomicReference<Stage> stage = new AtomicReference<>();
        onNotebook(activity -> stage.set(ActivityLifecycleMonitorRegistry.getInstance()
                .getLifecycleStageOf(activity)));
        return stage.get();
    }

    /** Keep native actions bounded even while held feedback continuously requests frames. */
    private void onNotebook(Consumer<MainActivity> action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            notebook.onActivity(action::accept);
            return;
        }
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean abandoned = new AtomicBoolean();
        boolean posted = new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (!abandoned.get()) notebook.onActivity(action::accept);
            } catch (Throwable error) {
                failure.set(error);
            } finally { completed.countDown(); }
        });
        assertTrue("The main loop accepts the native test action", posted);
        try {
            if (!completed.await(5, TimeUnit.SECONDS)) {
                abandoned.set(true);
                fail("The native test action did not complete on the main thread within 5 seconds.");
            }
        } catch (InterruptedException interrupted) {
            abandoned.set(true);
            Thread.currentThread().interrupt();
            throw new AssertionError("The native test action was interrupted.", interrupted);
        }
        Throwable error = failure.get();
        if (error instanceof Error) throw (Error) error;
        if (error instanceof RuntimeException) throw (RuntimeException) error;
        if (error != null) throw new AssertionError("The native test action failed.", error);
    }

    /** Inspect the Activity-owned dialog without adding test-only APIs to production code. */
    private static Object readField(Object owner, String name) {
        try {
            Field field = owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("Native Activity/dialog ownership contract changed: " + name, error);
        }
    }

    private static void invokeShakeCallback(MainActivity activity) {
        try {
            java.lang.reflect.Method method = MainActivity.class.getDeclaredMethod("toggleRecordingFromShake");
            method.setAccessible(true);
            method.invoke(activity);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError("Recognized shake callback failed", error);
        }
    }

    /** A deliberate new center press waits for the previous drag's bounded return animation. */
    private void awaitMicrophoneAtHome() throws Exception {
        await("the released microphone returns to its fixed home before the next center press", 3_000, () -> {
            AtomicBoolean home = new AtomicBoolean();
            onNotebook(activity -> {
                View mic = activity.findViewById(R.id.record_button);
                home.set(mic.isShown() && mic.isEnabled() && !mic.isPressed()
                        && Math.abs(mic.getTranslationX()) < 1f && Math.abs(mic.getTranslationY()) < 1f
                        && Math.abs(mic.getScaleX() - 1f) < .01f && Math.abs(mic.getScaleY() - 1f) < .01f);
            });
            return home.get();
        });
    }

    private void beginRecordTouch(MainActivity activity) {
        beginRecordTouch(activity, 0, 0);
    }

    private void beginRecordTouch(MainActivity activity, int offsetXDp, int offsetYDp) {
        View control = activity.findViewById(R.id.record_button);
        assertNotNull(control);
        assertTrue(control.isShown() && control.isEnabled());
        View pages = activity.findViewById(R.id.capture_pages);
        int[] controlPosition = new int[2];
        int[] pagePosition = new int[2];
        control.getLocationOnScreen(controlPosition);
        pages.getLocationOnScreen(pagePosition);
        // Enter through the parent so a microphone gesture must be excluded from page navigation.
        recordTouch = new TouchPath(pages,
                controlPosition[0] - pagePosition[0] + control.getWidth() * control.getScaleX() / 2f
                        + offsetXDp * control.getResources().getDisplayMetrics().density,
                controlPosition[1] - pagePosition[1] + control.getHeight() * control.getScaleY() / 2f
                        + offsetYDp * control.getResources().getDisplayMetrics().density);
        recordTouch.send(MotionEvent.ACTION_DOWN, 0, 0);
    }

    private static void assertGuideCenter(MainActivity activity, float screenX, float screenY) {
        GestureGuideView guide = (GestureGuideView) readField(activity, "gestureGuide");
        int[] position = new int[2];
        guide.getLocationOnScreen(position);
        assertEquals("The guide stays anchored at the actual microphone center", screenX,
                position[0] + (Float) readField(guide, "originX"), 1.5f);
        assertEquals("The guide stays anchored at the actual microphone center", screenY,
                position[1] + (Float) readField(guide, "originY"), 1.5f);
    }

    private void quickRecordGesture(int xDp, int yDp) {
        // One UI turn completes the swipe before the 180 ms hold callback can run.
        onNotebook(activity -> {
            beginRecordTouch(activity);
            if (xDp != 0 || yDp != 0) recordTouch.send(MotionEvent.ACTION_MOVE, xDp, yDp);
            recordTouch.send(MotionEvent.ACTION_UP, xDp, yDp);
        });
    }

    /** Keep raw pointer coordinates fixed to DOWN while the target translates/scales beneath them. */
    private static final class TouchPath {
        final View target;
        final long downTime = SystemClock.uptimeMillis();
        final float originX, originY, density;

        TouchPath(View target) { this(target, target.getWidth() / 2f, target.getHeight() / 2f); }

        TouchPath(View target, float localX, float localY) {
            this.target = target;
            int[] position = new int[2];
            target.getLocationOnScreen(position);
            originX = position[0] + localX;
            originY = position[1] + localY;
            density = target.getResources().getDisplayMetrics().density;
        }

        void send(int action, int xDp, int yDp) {
            int[] position = new int[2];
            target.getLocationOnScreen(position);
            MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    originX + xDp * density, originY + yDp * density, 0);
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            event.offsetLocation(-position[0], -position[1]);
            try { assertTrue("Native touch target must handle its gesture", target.dispatchTouchEvent(event)); }
            finally { event.recycle(); }
        }

        void sendPointers(int action, int[] ids, float[] xDp, float[] yDp) {
            int[] position = new int[2];
            target.getLocationOnScreen(position);
            MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[ids.length];
            MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[ids.length];
            for (int i = 0; i < ids.length; i++) {
                properties[i] = new MotionEvent.PointerProperties();
                properties[i].id = ids[i];
                properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                coordinates[i] = new MotionEvent.PointerCoords();
                coordinates[i].x = originX + xDp[i] * density;
                coordinates[i].y = originY + yDp[i] * density;
                coordinates[i].pressure = 1f;
                coordinates[i].size = 1f;
            }
            MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    ids.length, properties, coordinates, 0, 0, 1f, 1f, 0, 0,
                    android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
            event.offsetLocation(-position[0], -position[1]);
            try { assertTrue("The native touch hierarchy routes the pointer stream", target.dispatchTouchEvent(event)); }
            finally { event.recycle(); }
        }

        void tapSecondPointer(View control) {
            int[] parent = new int[2], button = new int[2];
            target.getLocationOnScreen(parent);
            control.getLocationOnScreen(button);
            MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[2];
            MotionEvent.PointerCoords[] coordinates = new MotionEvent.PointerCoords[2];
            for (int i = 0; i < 2; i++) {
                properties[i] = new MotionEvent.PointerProperties();
                properties[i].id = i;
                properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                coordinates[i] = new MotionEvent.PointerCoords();
                coordinates[i].pressure = 1f;
                coordinates[i].size = 1f;
            }
            coordinates[0].x = originX;
            coordinates[0].y = originY;
            coordinates[1].x = button[0] + control.getWidth() / 2f;
            coordinates[1].y = button[1] + control.getHeight() / 2f;
            for (int action : new int[]{MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP}) {
                MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                        action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, properties, coordinates,
                        0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0);
                event.offsetLocation(-parent[0], -parent[1]);
                try { assertTrue("The common ancestor routes the genuine second pointer", target.dispatchTouchEvent(event)); }
                finally { event.recycle(); }
            }
        }

        void sendBatchedMove(int historicalXDp, int historicalYDp, int currentXDp, int currentYDp) {
            int[] position = new int[2];
            target.getLocationOnScreen(position);
            long now = SystemClock.uptimeMillis();
            MotionEvent event = MotionEvent.obtain(downTime, now - 1, MotionEvent.ACTION_MOVE,
                    originX + historicalXDp * density, originY + historicalYDp * density, 0);
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            event.addBatch(now, originX + currentXDp * density, originY + currentYDp * density, 1f, 1f, 0);
            // Translate the entire batch once; current and historical samples retain the fixed raw DOWN origin.
            event.offsetLocation(-position[0], -position[1]);
            assertEquals("The native event contains the historical center sample", 1, event.getHistorySize());
            try { assertTrue("Native touch target handles the batched motion", target.dispatchTouchEvent(event)); }
            finally { event.recycle(); }
        }
    }

    private boolean recordingState(RecordingService.State wanted) {
        RecordingService.Snapshot state = RecordingService.snapshot();
        if (state.state == RecordingService.State.ERROR) fail("Native recorder failed: " + state.error);
        return state.state == wanted;
    }

    private void assertHeldNarration(RecordingService.Snapshot started) {
        RecordingService.Snapshot current = RecordingService.snapshot();
        assertEquals("Camera actions keep the held narration active", RecordingService.State.RECORDING, current.state);
        assertEquals(started.entryId, current.entryId);
        assertEquals(started.projectUri, current.projectUri);
        assertEquals("Camera actions cannot restart the narration file", started.startedAt, current.startedAt);
        assertEquals(started.startedElapsedRealtime, current.startedElapsedRealtime);
        assertFalse("Camera actions do not implicitly lock held narration", current.locked);
    }

    private JSONObject findMedia(JSONObject index, String kind) throws Exception {
        JSONArray matches = mediaOfKind(index, kind);
        return matches.length() == 0 ? null : matches.getJSONObject(0);
    }

    /** Recorder IDLE acknowledges local staging; read back the working project to verify its save. */
    private void awaitPublishedMedia(int audio, int photos, int videos) throws Exception {
        await("staged originals appear in the working project", 30_000, () -> {
            JSONObject index = store.readProject(projectUri);
            return mediaOfKind(index, "audio").length() == audio
                    && mediaOfKind(index, "photo").length() == photos
                    && mediaOfKind(index, "video").length() == videos;
        });
    }

    private JSONArray mediaOfKind(JSONObject index, String kind) throws Exception {
        JSONArray matches = new JSONArray();
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                if (kind.equals(item.getString("kind"))) matches.put(item);
            }
        }
        return matches;
    }

    /** Sample the actual fill, away from the center icon/rim and independent of view transforms. */
    private static int recordFillPixel(View view) {
        assertTrue("The microphone has a drawable native size", view.getWidth() > 0 && view.getHeight() > 0);
        Bitmap image = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(image));
            int fill = image.getPixel(view.getWidth() / 4, view.getHeight() / 2);
            assertTrue("The sampled recording-control interior is painted", Color.alpha(fill) > 0);
            return fill;
        } finally { image.recycle(); }
    }

    private void assertRealJpeg(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            assertNotNull(input);
            BitmapFactory.decodeStream(input, null, bounds);
        }
        assertEquals("image/jpeg", bounds.outMimeType);
        assertTrue("Camera must produce a decodable JPEG width", bounds.outWidth > 0);
        assertTrue("Camera must produce a decodable JPEG height", bounds.outHeight > 0);
    }

    private void assertEncodedAudio(Uri uri) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull(duration);
            assertTrue("Encoded audio must have a positive media duration", Long.parseLong(duration) > 0);
        } finally { retriever.release(); }
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            boolean audioFound = false;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioFound = true;
                    extractor.selectTrack(i);
                    assertTrue("Audio track must contain encoded samples",
                            extractor.readSampleData(ByteBuffer.allocate(128 * 1024), 0) > 0);
                    break;
                }
            }
            assertTrue("Saved original must contain an audio track", audioFound);
        } finally { extractor.release(); }
    }

    private long encodedDuration(Uri uri) throws Exception {
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(context, uri);
            String duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull(duration);
            return Long.parseLong(duration);
        } finally { reader.release(); }
    }

    private long lastAudioSampleTimeMs(Uri uri) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int track = 0; track < extractor.getTrackCount(); track++) {
                String mime = extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                extractor.selectTrack(track);
                ByteBuffer sample = ByteBuffer.allocate(128 * 1024);
                long lastSampleUs = -1;
                do {
                    long sampleTimeUs = extractor.getSampleTime();
                    if (sampleTimeUs < 0) break;
                    sample.clear();
                    assertTrue("Every timed audio sample contains encoded data", extractor.readSampleData(sample, 0) > 0);
                    lastSampleUs = Math.max(lastSampleUs, sampleTimeUs);
                } while (extractor.advance());
                assertTrue("The audio original contains timestamped samples", lastSampleUs >= 0);
                return lastSampleUs / 1000;
            }
            throw new AssertionError("No encoded audio track was present");
        } finally { extractor.release(); }
    }

    private void assertEncodedVideo(Uri uri) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, uri);
            assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
            assertTrue(Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)) > 0);
            assertTrue(Integer.parseInt(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)) > 0);
            String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            assertNotNull(duration);
            assertTrue("Encoded video must have positive media duration", Long.parseLong(duration) > 0);
            Bitmap frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            assertNotNull("The original MP4 must decode a real video frame", frame);
            try { assertTrue(frame.getWidth() > 0 && frame.getHeight() > 0); }
            finally { frame.recycle(); }
        } finally { retriever.release(); }
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            boolean found = false;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    found = true;
                    extractor.selectTrack(i);
                    assertTrue("Video track must contain encoded samples",
                            extractor.readSampleData(ByteBuffer.allocate(4 * 1024 * 1024), 0) > 0);
                    long time = extractor.getSampleTime();
                    assertTrue("An underreported device frame size must not reject a valid video",
                            InlineCamera.readVideoFrame(extractor, 1));
                    assertEquals("Retrying must read the same encoded frame", time, extractor.getSampleTime());
                    break;
                }
            }
            assertTrue("Saved original must contain a video track", found);
        } finally { extractor.release(); }
    }

    private static int accent(Activity activity) {
        TypedValue value = new TypedValue();
        assertTrue(activity.getTheme().resolveAttribute(android.R.attr.colorAccent, value, true));
        return value.data;
    }

    private boolean containsText(View view, String value) {
        if (view instanceof TextView && ((TextView) view).getText().toString().contains(value)) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) if (containsText(group.getChildAt(i), value)) return true;
        }
        return false;
    }

    private void saveScreenshot(String name) throws IOException {
        name = "beta23-final-" + name;
        awaitScreenshotMainTurn();
        // Held feedback intentionally keeps drawing. A fully idle UI is neither required
        // nor a bounded condition here. Behavior is established by each test's assertions;
        // this short delay lets window transitions settle only for the review image.
        SystemClock.sleep(600);
        awaitScreenshotMainTurn();
        Bitmap screenshot = instrumentation.getUiAutomation().takeScreenshot();
        assertNotNull("UiAutomation must return the actual emulator screenshot", screenshot);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FieldnoteBetaReview");
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri image = context.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                assertNotNull("Review screenshot must receive a MediaStore destination", image);
                try (OutputStream output = context.getContentResolver().openOutputStream(image, "w")) {
                    assertNotNull(output);
                    assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output));
                }
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.Images.Media.IS_PENDING, 0);
                assertEquals(1, context.getContentResolver().update(image, ready, null, null));
                Log.i("FieldnoteAcceptance", "Review screenshot " + name + " saved to " + image);
            } else {
                File directory = context.getExternalFilesDir("review");
                assertNotNull(directory);
                assertTrue(directory.isDirectory() || directory.mkdirs());
                try (FileOutputStream output = new FileOutputStream(new File(directory, name))) {
                    assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output));
                }
            }
        } finally { screenshot.recycle(); }
    }

    private void awaitScreenshotMainTurn() throws IOException {
        CountDownLatch delivered = new CountDownLatch(1);
        if (!new Handler(Looper.getMainLooper()).post(delivered::countDown))
            throw new IOException("The main loop could not accept the screenshot synchronization callback.");
        try {
            if (!delivered.await(3, TimeUnit.SECONDS))
                throw new IOException("The main loop did not respond within 3 seconds before a review screenshot.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Screenshot synchronization was interrupted.", interrupted);
        }
    }

    private int currentAccent() {
        AtomicInteger result = new AtomicInteger();
        onNotebook(activity -> result.set(accent(activity)));
        return result.get();
    }

    private interface Condition { boolean matches() throws Exception; }
    private void await(String description, long timeoutMs, Condition condition) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            if (condition.matches()) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        RecordingService.Snapshot audio = RecordingService.snapshot();
        fail("Timed out: " + description + ". Audio=" + audio.state + ", error=" + audio.error
                + ", camera=" + cameraStatus);
    }

    private void restore(SharedPreferences target, Map<String, ?> previous) {
        SharedPreferences.Editor edit = target.edit().clear();
        for (Map.Entry<String, ?> entry : previous.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String) edit.putString(entry.getKey(), (String) value);
            else if (value instanceof Boolean) edit.putBoolean(entry.getKey(), (Boolean) value);
            else if (value instanceof Integer) edit.putInt(entry.getKey(), (Integer) value);
            else if (value instanceof Long) edit.putLong(entry.getKey(), (Long) value);
            else if (value instanceof Float) edit.putFloat(entry.getKey(), (Float) value);
            else if (value instanceof Set) {
                @SuppressWarnings("unchecked") Set<String> strings = (Set<String>) value;
                edit.putStringSet(entry.getKey(), strings);
            }
        }
        assertTrue(edit.commit());
    }

    private void deleteOwnPendingCaptures() throws Exception {
        File pending = new File(context.getFilesDir(), "pending-captures").getCanonicalFile();
        File[] journals = pending.listFiles((directory, name) -> name.endsWith(".json"));
        if (journals == null) return;
        for (File journal : journals) {
            JSONObject record = new JSONObject(new String(Files.readAllBytes(journal.toPath()), StandardCharsets.UTF_8));
            if (!projectUri.toString().equals(record.optString("projectUri"))) continue;
            File file = new File(pending, record.getString("file")).getCanonicalFile();
            if (!pending.equals(file.getParentFile())) throw new IOException("Test pending file escaped its staging directory");
            for (String suffix : new String[]{"", ".json", ".json.bak", ".json.new"}) {
                File own = new File(file.getPath() + suffix);
                if (own.exists() && !own.delete()) throw new IOException("Could not remove owned pending test capture");
            }
        }
    }

    private void deleteFixture(File file) throws IOException {
        String root = fixtureRoot.getCanonicalPath();
        String path = file.getCanonicalPath();
        if (!path.equals(root) && !path.startsWith(root + File.separator)) throw new IOException("Test cleanup escaped its fixture");
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) throw new IOException("Could not list owned fixture");
            for (File child : children) deleteFixture(child);
        }
        if (file.exists() && !file.delete()) throw new IOException("Could not remove owned fixture");
    }
}

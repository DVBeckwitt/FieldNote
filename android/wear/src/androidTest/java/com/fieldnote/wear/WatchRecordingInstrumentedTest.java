package com.fieldnote.wear;

import static org.junit.Assert.*;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.widget.TextView;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.fieldnote.watchlink.WatchTransfer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/** Dedicated-emulator lifecycle/encoder checks. No acoustic or Samsung-gesture claim. */
@RunWith(AndroidJUnit4.class)
public final class WatchRecordingInstrumentedTest {
    private Instrumentation instrumentation;
    private Context context;
    private ActivityScenario<WatchActivity> scenario;
    private SharedPreferences preferences;
    private String priorPhone;
    private File queueDirectory;
    private Set<String> priorFiles;
    private boolean admitted;

    @Test public void notificationInterruptionDoesNotEscapeTheWatchRecorder() throws Exception {
        AtomicBoolean attempted = new AtomicBoolean();
        Context unavailable = new ContextWrapper(context) {
            @Override public Object getSystemService(String name) {
                if (!NOTIFICATION_SERVICE.equals(name)) return super.getSystemService(name);
                attempted.set(true);
                throw new IllegalStateException("Notification service interrupted");
            }
        };
        WatchRecordingService service = new WatchRecordingService();
        Method attach = ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        attach.setAccessible(true);
        attach.invoke(service, unavailable);
        Method update = WatchRecordingService.class.getDeclaredMethod("updateNotification", int.class, boolean.class, long.class);
        update.setAccessible(true);
        update.invoke(service, R.string.starting_recording, true, 0L);
        assertTrue(attempted.get());
    }

    @Before public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        assertTrue("Run destructive instrumentation only on a dedicated emulator",
                Build.MODEL.startsWith("sdk_") || Build.FINGERPRINT.contains("generic"));
        assertEquals(WatchRecordingService.State.IDLE, snapshot().state());
        admitted = true;
        queueDirectory = new File(context.getFilesDir(), "pending-recordings");
        priorFiles = fileNames();
        preferences = context.getSharedPreferences("watch_link", Context.MODE_PRIVATE);
        priorPhone = preferences.getString("phone_address", null);
        assertTrue(preferences.edit().remove("phone_address").commit());
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.POST_NOTIFICATIONS);
        }
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        scenario = ActivityScenario.launch(new Intent(context, WatchActivity.class)
                .setAction(WatchRecordingService.ACTION_OPEN));
    }

    @After public void tearDown() throws Exception {
        if (!admitted) return;
        try {
            onMain(() -> WatchRecordingService.finish(false));
            await("recorder teardown", 10_000, () -> snapshot().state() == WatchRecordingService.State.IDLE);
            if (scenario != null) scenario.close();
            if (queueDirectory != null && priorFiles != null) {
                File[] files = queueDirectory.listFiles();
                if (files != null) for (File file : files) {
                    if (!priorFiles.contains(file.getName())) assertTrue("Remove only this test's original", file.delete());
                }
            }
        } finally {
            if (preferences != null) assertTrue(preferences.edit().putString("phone_address", priorPhone).commit());
        }
    }

    @Test public void missingWatchServiceDoesNotLeaveTheRecordButtonBusy() throws Exception {
        onMain(() -> WatchRecordingService.start(new Activity() {
            @Override public String getPackageName() { return context.getPackageName(); }
            @Override public int checkSelfPermission(String permission) { return PackageManager.PERMISSION_GRANTED; }
            @Override public ComponentName startForegroundService(Intent service) { return null; }
        }));
        assertEquals(WatchRecordingService.State.IDLE, snapshot().state());
        assertEquals(R.string.start_failed, snapshot().message());
        assertNull(session());
        startRecording();
        onMain(() -> WatchRecordingService.finish(false));
        awaitIdle();
        assertTrue(newCaptures().isEmpty());
    }

    @Test public void stopIsAcceptedBeforeTheNextActivityCallback() throws Exception {
        startRecording();
        onMain(() -> {
            WatchRecordingService.finish(true);
            assertEquals(WatchRecordingService.State.SAVING, WatchRecordingService.snapshot().state());
            WatchRecordingService.finish(false);
        });
        awaitIdle();
        assertEquals(1, newCaptures().size());
        assertPlayable(newCaptures().get(0));
    }

    @Test public void serviceTeardownPreservesAnAcceptedSaveResult() throws Exception {
        Field owner = WatchRecordingService.class.getDeclaredField("owner");
        Field worker = WatchRecordingService.class.getDeclaredField("worker");
        Field destroyed = WatchRecordingService.class.getDeclaredField("destroyed");
        owner.setAccessible(true);
        worker.setAccessible(true);
        destroyed.setAccessible(true);
        for (boolean invalidTime : new boolean[]{false, true}) {
            startRecording();
            WatchRecordingService service = (WatchRecordingService) owner.get(null);
            File part = activeFile();
            CountDownLatch release = new CountDownLatch(1);
            FutureTask<Boolean> held = new FutureTask<>(() -> release.await(15, TimeUnit.SECONDS));
            assertTrue(((Handler) worker.get(service)).post(held));
            try {
                if (invalidTime) setField(service, "startedAt", 0L);
                onMain(() -> {
                    WatchRecordingService.finish(true);
                    assertTrue(context.stopService(new Intent(context, WatchRecordingService.class)));
                });
                await("service closes while the save is queued", 5_000, () -> destroyed.getBoolean(service));
            } finally {
                release.countDown();
                assertTrue(held.get(5, TimeUnit.SECONDS));
            }
            awaitIdle();
            assertEquals(invalidTime ? R.string.recording_interrupted : R.string.saved_on_watch, snapshot().message());
            assertEquals(invalidTime, part.exists());
            assertEquals(1, newCaptures().size());
            assertPlayable(newCaptures().get(0));
        }
    }

    @Test public void stopBeforeServiceCreationDoesNotStartTheMicrophoneOrProduceAPartialClip() throws Exception {
        scenario.onActivity(activity -> {
            WatchRecordingService.start(activity);
            WatchRecordingService.finish(true);
            assertEquals(WatchRecordingService.State.SAVING, WatchRecordingService.snapshot().state());
        });
        awaitIdle();
        assertEquals(context.getString(R.string.stopped_before_start), context.getString(snapshot().message()));
        assertEquals(priorFiles, fileNames());
    }

    @Test public void stopDuringServiceStartupCannotBeOverriddenByAnotherCommand() throws Exception {
        scenario.onActivity(activity -> {
            WatchRecordingService.start(activity);
            assertEquals(WatchRecordingService.State.STARTING, WatchRecordingService.snapshot().state());
            WatchRecordingService.finish(false);
            assertEquals(WatchRecordingService.State.SAVING, WatchRecordingService.snapshot().state());
            WatchRecordingService.finish(true);
        });
        awaitIdle();
        assertEquals(R.string.ready, snapshot().message());
        assertTrue(newCaptures().isEmpty());
        assertEquals(priorFiles, fileNames());
    }

    @Test public void homeReopenAndNotificationStopPreserveAudioAndRejectStaleStop() throws Exception {
        startRecording();
        long firstStarted = snapshot().startedElapsed();
        PendingIntent staleStop = recordingNotification().actions[0].actionIntent;
        File active = activeFile();
        long beforeHome = active.length();
        shell("input keyevent KEYCODE_HOME");
        await("audio continues on Home", 10_000, () -> active.length() > beforeHome + 8192);
        assertEquals(firstStarted, snapshot().startedElapsed());
        recordingNotification().contentIntent.send();
        await("notification reopens the existing Activity", 10_000,
                () -> scenario.getState() == androidx.lifecycle.Lifecycle.State.RESUMED);
        assertEquals(WatchRecordingService.State.RECORDING, snapshot().state());
        scenario.recreate();
        assertEquals("Recreation keeps the same capture", firstStarted, snapshot().startedElapsed());
        staleStop.send();
        awaitIdle();
        List<WatchRecordingQueue.Capture> saved = newCaptures();
        assertEquals(1, saved.size());
        assertPlayable(saved.get(0));

        startRecording();
        long secondStarted = snapshot().startedElapsed();
        File secondFile = activeFile();
        long beforeStale = secondFile.length();
        staleStop.send();
        await("a stale Stop leaves the new capture writing", 10_000,
                () -> secondFile.length() > beforeStale + 8192);
        assertEquals(secondStarted, snapshot().startedElapsed());
        recordingNotification().actions[0].actionIntent.send();
        awaitIdle();
        saved = newCaptures();
        assertEquals(2, saved.size());
        for (WatchRecordingQueue.Capture capture : saved) assertPlayable(capture);
    }

    @Test public void limitEventsFinalizeAndQueueAudioWhileUnrelatedAndStaleEventsDoNot() throws Exception {
        for (int event : new int[] {MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING,
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED}) {
            int savedBefore = newCaptures().size();
            startRecording();
            String session = session();
            // Inject only the framework information callback. Audio encoding, service
            // finalization and queue publication are real. This does not fill 128 MiB.
            recorderInfo(UUID.randomUUID().toString(), event);
            recorderInfo(session, MediaRecorder.MEDIA_RECORDER_INFO_UNKNOWN);
            assertEquals(WatchRecordingService.State.RECORDING, snapshot().state());
            recorderInfo(session, event);
            awaitIdle();
            assertEquals(R.string.limit_saved_on_watch, snapshot().message());
            List<WatchRecordingQueue.Capture> saved = newCaptures();
            assertEquals(savedBefore + 1, saved.size());
            for (WatchRecordingQueue.Capture capture : saved) assertPlayable(capture);
        }
    }

    @Test public void discardRemovesOnlyActiveOriginal() throws Exception {
        startRecording();
        onMain(() -> WatchRecordingService.finish(true));
        awaitIdle();
        WatchRecordingQueue.Capture retained = newCaptures().get(0);
        byte[] original = Files.readAllBytes(retained.file().toPath());
        startRecording();
        onMain(() -> WatchRecordingService.finish(false));
        awaitIdle();
        assertEquals(1, newCaptures().size());
        assertArrayEquals(original, Files.readAllBytes(retained.file().toPath()));
    }

    @Test public void stalePermissionResultsCannotStartAnotherRecording() throws Exception {
        int microphone = permissionCode("MICROPHONE_REQUEST");
        int notifications = permissionCode("NOTIFICATION_REQUEST");
        scenario.recreate();
        scenario.onActivity(activity -> {
            activity.onRequestPermissionsResult(microphone, new String[]{Manifest.permission.RECORD_AUDIO},
                    new int[]{PackageManager.PERMISSION_GRANTED});
            assertEquals(WatchRecordingService.State.IDLE, WatchRecordingService.snapshot().state());
            activity.onRequestPermissionsResult(notifications, new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    new int[]{PackageManager.PERMISSION_DENIED});
            assertEquals(WatchRecordingService.State.IDLE, WatchRecordingService.snapshot().state());
        });
    }

    @Test public void permissionRequestSurvivesRecreationAndIsConsumedOnce() throws Exception {
        int microphone = permissionCode("MICROPHONE_REQUEST");
        scenario.onActivity(activity -> setField(activity, "requestingMicrophone", true));
        scenario.recreate();
        scenario.onActivity(activity -> activity.onRequestPermissionsResult(microphone,
                new String[]{Manifest.permission.RECORD_AUDIO}, new int[]{PackageManager.PERMISSION_GRANTED}));
        await("granted request starts the watch recorder", 10_000,
                () -> snapshot().state() == WatchRecordingService.State.RECORDING);
        onMain(() -> WatchRecordingService.finish(false));
        awaitIdle();
        scenario.onActivity(activity -> activity.onRequestPermissionsResult(microphone,
                new String[]{Manifest.permission.RECORD_AUDIO}, new int[]{PackageManager.PERMISSION_GRANTED}));
        assertEquals(WatchRecordingService.State.IDLE, snapshot().state());
    }

    @SuppressWarnings("deprecation")
    @Test public void stopFailureKeepsNonemptyOriginalOutsideSendQueue() throws Exception {
        File partial = WatchRecordingQueue.begin(context);
        byte[] recorded = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        Files.write(partial.toPath(), recorded);
        WatchRecordingService service = new WatchRecordingService();
        MediaRecorder unprepared = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(context) : new MediaRecorder();
        setField(service, "recorder", unprepared);
        setField(service, "temporary", partial);
        Method finish = WatchRecordingService.class.getDeclaredMethod("finishCapture", boolean.class);
        finish.setAccessible(true);
        assertNull(finish.invoke(service, true));
        assertTrue("Only a deliberate discard can delete this original", partial.isFile());
        assertArrayEquals(recorded, Files.readAllBytes(partial.toPath()));
        assertTrue(newCaptures().isEmpty());
    }

    @SuppressWarnings("deprecation")
    @Test public void queuedRecorderErrorCannotOverrideAnAcceptedDiscard() throws Exception {
        WatchRecordingService service = new WatchRecordingService();
        File partial = WatchRecordingQueue.begin(context);
        Files.write(partial.toPath(), new byte[8]);
        MediaRecorder recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(context) : new MediaRecorder();
        setField(service, "recorder", recorder);
        setField(service, "temporary", partial);
        String token = UUID.randomUUID().toString();
        setField(service, "token", token);
        Method error = WatchRecordingService.class.getDeclaredMethod("recordingError", MediaRecorder.class);
        Method finish = WatchRecordingService.class.getDeclaredMethod("finishCapture", boolean.class);
        error.setAccessible(true);
        finish.setAccessible(true);
        WatchRecordingService.Snapshot before = snapshot();
        try {
            onMain(() -> {
                setField(service, "currentToken", token);
                setField(service, "snapshot", new WatchRecordingService.Snapshot(
                        WatchRecordingService.State.SAVING, 0, R.string.saving_recording));
            });
            error.invoke(service, recorder);
            instrumentation.waitForIdleSync();
            assertNull(finish.invoke(service, false));
            assertFalse("The discard still owns the temporary original", partial.exists());
            assertTrue(newCaptures().isEmpty());
        } finally {
            recorder.release();
            onMain(() -> {
                setField(service, "currentToken", null);
                setField(service, "snapshot", before);
            });
        }
    }

    private static int permissionCode(String name) throws ReflectiveOperationException {
        Field field = WatchActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    @Test public void failedFinalRenameCannotBeOverwrittenByTheNextRecording() throws Exception {
        File first = WatchRecordingQueue.begin(context);
        byte[] original = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        try (FileOutputStream output = new FileOutputStream(first)) { output.write(original); }
        UUID id = UUID.randomUUID();
        File blockedDestination = new File(queueDirectory, id + "_100_200.m4a");
        assertTrue(blockedDestination.mkdir());
        assertThrows(java.io.IOException.class, () -> WatchRecordingQueue.commit(first, id, 100, 200));
        File next = WatchRecordingQueue.begin(context);
        assertNotEquals(first, next);
        assertArrayEquals(original, Files.readAllBytes(first.toPath()));
    }

    @Test public void queueNeverOverwritesAnExistingClipWithTheSameName() throws Exception {
        UUID id = UUID.randomUUID();
        File first = WatchRecordingQueue.begin(context);
        File second = WatchRecordingQueue.begin(context);
        byte[] earlier = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        byte[] later = new byte[]{8, 7, 6, 5, 4, 3, 2, 1};
        Files.write(first.toPath(), earlier);
        Files.write(second.toPath(), later);
        WatchRecordingQueue.Capture saved = WatchRecordingQueue.commit(first, id, 100, 200);
        assertThrows(java.io.IOException.class, () -> WatchRecordingQueue.commit(second, id, 100, 200));
        assertArrayEquals(earlier, Files.readAllBytes(saved.file().toPath()));
        assertArrayEquals(later, Files.readAllBytes(second.toPath()));
    }

    @Test public void untransferableRecordingsStayOutsideTheSendQueue() throws Exception {
        File partial = WatchRecordingQueue.begin(context);
        Files.write(partial.toPath(), new byte[7]);
        UUID id = UUID.randomUUID();
        assertThrows(IOException.class, () -> WatchRecordingQueue.commit(partial, id, 100, 200));
        Files.write(partial.toPath(), new byte[8]);
        assertThrows(IOException.class, () -> WatchRecordingQueue.commit(partial, id, 100, 100));
        assertThrows(IOException.class, () -> WatchRecordingQueue.commit(partial, id, 100, 101 + TimeUnit.DAYS.toMillis(1)));
        assertTrue(newCaptures().isEmpty());
        assertEquals(8, partial.length());
    }

    @Test public void inaccessibleWatchQueueDoesNotLookEmpty() throws Exception {
        File root = Files.createTempDirectory(context.getCacheDir().toPath(), "queue-").toFile();
        File blocked = new File(root, "pending-recordings");
        Context isolated = new ContextWrapper(context) {
            @Override public File getFilesDir() { return root; }
        };
        try {
            assertTrue(WatchRecordingQueue.pending(isolated).isEmpty());
            assertTrue(blocked.createNewFile());
            assertThrows(IOException.class, () -> WatchRecordingQueue.pending(isolated));
        } finally {
            Files.deleteIfExists(blocked.toPath());
            Files.delete(root.toPath());
        }
    }

    @Test public void damagedClipIsIdentifiedBeforeAskingForAPhone() throws Exception {
        File damaged = WatchRecordingQueue.begin(context);
        Files.write(damaged.toPath(), new byte[7]);
        WatchRecordingQueue.Capture clip = new WatchRecordingQueue.Capture(UUID.randomUUID(), 100, 200, damaged);
        AtomicReference<WatchUploader.Result> result = new AtomicReference<>();
        WatchUploader.sendCapture(context, clip, result::set);
        await("local clip validation", 5000, () -> result.get() != null);
        assertEquals("Recording incomplete. File kept on watch.", context.getString(result.get().message()));
        assertEquals(7, damaged.length());
    }

    @Test public void manualSendAndItsResultSurviveActivityRecreation() throws Exception {
        File missing = WatchRecordingQueue.begin(context);
        assertTrue(missing.delete());
        WatchRecordingQueue.Capture clip = new WatchRecordingQueue.Capture(UUID.randomUUID(), 100, 200, missing);
        Field executor = WatchUploader.class.getDeclaredField("UPLOADS");
        executor.setAccessible(true);
        CountDownLatch release = new CountDownLatch(1);
        var blocked = ((ExecutorService) executor.get(null)).submit(() -> release.await(30, TimeUnit.SECONDS));
        Method send = WatchActivity.class.getDeclaredMethod("sendSaved", WatchRecordingQueue.Capture.class);
        send.setAccessible(true);
        try {
            scenario.onActivity(activity -> {
                try { send.invoke(activity, clip); }
                catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
            });
            scenario.recreate();
            assertSendState(R.string.sending, false);
        } finally {
            release.countDown();
            assertTrue(blocked.get(5, TimeUnit.SECONDS));
        }
        await("the recreated screen receives the transfer result", 5000,
                () -> snapshot().message() == R.string.recording_unavailable);
        assertSendState(R.string.recording_unavailable, true);
        scenario.recreate();
        assertSendState(R.string.recording_unavailable, true);
    }

    private void assertSendState(int message, boolean enabled) throws Exception {
        Field status = WatchActivity.class.getDeclaredField("status");
        Field secondary = WatchActivity.class.getDeclaredField("secondary");
        status.setAccessible(true);
        secondary.setAccessible(true);
        scenario.onActivity(activity -> {
            try {
                assertEquals(context.getString(message), ((TextView) status.get(activity)).getText().toString());
                assertEquals(enabled, ((TextView) secondary.get(activity)).isEnabled());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        });
    }

    @Test public void unavailableWatchRecordingIsNotReportedAsSent() throws Exception {
        File temporary = WatchRecordingQueue.begin(context);
        assertTrue(temporary.delete());
        WatchRecordingQueue.Capture missing = new WatchRecordingQueue.Capture(UUID.randomUUID(), 100, 200, temporary);
        AtomicReference<WatchUploader.Result> result = new AtomicReference<>();
        WatchUploader.sendCapture(context, missing, result::set);
        await("watch reports the missing clip", 5000, () -> result.get() != null);
        assertEquals(R.string.recording_unavailable, result.get().message());
        assertEquals(R.string.recording_unavailable, result.get().messageAtLimit());
        assertNotNull(result.get().error());
    }

    private void startRecording() throws Exception {
        scenario.onActivity(WatchRecordingService::start);
        await("foreground microphone starts", 10_000,
                () -> snapshot().state() == WatchRecordingService.State.RECORDING);
        await("real encoded audio reaches disk", 10_000, () -> activeFile().length() > 24_000
                && SystemClock.elapsedRealtime() - snapshot().startedElapsed() > 1_500);
        assertNotNull(recordingNotification());
    }

    private void awaitIdle() throws Exception {
        await("recording is finalized", 10_000, () -> snapshot().state() == WatchRecordingService.State.IDLE);
    }

    private File activeFile() {
        File[] files = queueDirectory.listFiles(file -> file.getName().endsWith(".part")
                && !priorFiles.contains(file.getName()));
        assertNotNull(files);
        assertEquals("One live temporary original", 1, files.length);
        return files[0];
    }

    private List<WatchRecordingQueue.Capture> newCaptures() throws IOException {
        return WatchRecordingQueue.pending(context).stream()
                .filter(capture -> !priorFiles.contains(capture.file().getName())).collect(Collectors.toList());
    }

    private Notification recordingNotification() throws Exception {
        AtomicReference<Notification> found = new AtomicReference<>();
        await("recording notification has Stop", 5_000, () -> {
            for (StatusBarNotification posted : context.getSystemService(NotificationManager.class).getActiveNotifications()) {
                Notification notification = posted.getNotification();
                if (notification.actions != null && notification.actions.length == 1) found.set(notification);
            }
            return found.get() != null;
        });
        return found.get();
    }

    private void assertPlayable(WatchRecordingQueue.Capture capture) throws Exception {
        assertTrue(capture.file().length() <= WatchTransfer.MAX_BYTES);
        assertTrue(capture.endedAtMillis() > capture.startedAtMillis());
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(capture.file().getAbsolutePath());
            assertEquals(1, extractor.getTrackCount());
            MediaFormat format = extractor.getTrackFormat(0);
            assertEquals(MediaFormat.MIMETYPE_AUDIO_AAC, format.getString(MediaFormat.KEY_MIME));
            assertTrue(format.getLong(MediaFormat.KEY_DURATION) > 500_000);
            extractor.selectTrack(0);
            assertTrue(extractor.readSampleData(ByteBuffer.allocate(8192), 0) > 0);
        } finally { extractor.release(); }
    }

    private WatchRecordingService.Snapshot snapshot() {
        AtomicReference<WatchRecordingService.Snapshot> result = new AtomicReference<>();
        onMain(() -> result.set(WatchRecordingService.snapshot()));
        return result.get();
    }

    private String session() throws Exception {
        Field field = WatchRecordingService.class.getDeclaredField("currentToken");
        field.setAccessible(true);
        AtomicReference<String> result = new AtomicReference<>();
        onMain(() -> { try { result.set((String) field.get(null)); } catch (ReflectiveOperationException error) { throw new AssertionError(error); } });
        return result.get();
    }

    private void recorderInfo(String session, int what) throws Exception {
        Method method = WatchRecordingService.class.getDeclaredMethod("recordingInfo", String.class, int.class);
        method.setAccessible(true);
        onMain(() -> { try { method.invoke(null, session, what); } catch (ReflectiveOperationException error) { throw new AssertionError(error); } });
    }

    private Set<String> fileNames() {
        String[] files = queueDirectory.list();
        return files == null ? Set.of() : new HashSet<>(Arrays.asList(files));
    }

    private void onMain(Runnable work) {
        AtomicReference<Throwable> error = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try { work.run(); } catch (Throwable failure) { error.set(failure); }
        });
        if (error.get() != null) throw new AssertionError("Main-thread test operation failed", error.get());
    }

    private void shell(String command) throws Exception {
        try (ParcelFileDescriptor descriptor = instrumentation.getUiAutomation().executeShellCommand(command);
             InputStream output = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            while (output.read() != -1) { }
        }
    }

    private interface Condition { boolean get() throws Exception; }

    private void await(String message, long timeout, Condition condition) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.get()) return;
            SystemClock.sleep(50);
        }
        fail(message);
    }
}

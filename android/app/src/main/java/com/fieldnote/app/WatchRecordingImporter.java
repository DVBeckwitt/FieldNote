package com.fieldnote.app;

import android.content.ContentResolver;
import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.AtomicFile;
import android.util.Base64;

import com.fieldnote.watchlink.WatchTransfer;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.UUID;

/** Receives a finalized, paired watch original into the normal local publication queue. */
final class WatchRecordingImporter {
    private static final Object IMPORT_LOCK = new Object();
    private static final String RECEIPTS_DIRECTORY = "watch-recording-receipts";

    private WatchRecordingImporter() {}

    /** Runs on a worker. A return means local durability. The project saves independently. */
    static void importRecording(Context context, String clipId, long startedAtMs, long endedAtMs,
                                long byteCount, InputStream audio) throws IOException {
        UUID id = canonicalId(clipId);
        WatchTransfer.validate(new WatchTransfer.Header(id, startedAtMs, endedAtMs, byteCount));

        synchronized (IMPORT_LOCK) {
            ProjectStore store = new ProjectStore(context);
            File directory = new File(context.getFilesDir(), RECEIPTS_DIRECTORY);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("The phone could not open the watch recording inbox.");
            }
            AtomicFile receiptFile = new AtomicFile(new File(directory, id + ".json"));
            File received = new File(directory, "incoming.m4a");
            try {
                JSONObject receipt = readReceipt(receiptFile);
                Uri project = receipt == null ? store.currentProject() : Uri.parse(receipt.getString("projectUri"));
                if (project == null || !ContentResolver.SCHEME_CONTENT.equals(project.getScheme())) {
                    throw new IOException("Select a Fieldnote project on the phone first.");
                }
                if (receipt != null) verifyHeader(receipt, startedAtMs, endedAtMs, byteCount);
                boolean accepted = receipt != null && receipt.getBoolean("accepted");
                ProjectStore.WatchPending pending = store.watchPending(id);
                if (accepted && pending == ProjectStore.WatchPending.NONE) {
                    if (!receipt.getString("fingerprint").equals(receive(null, audio, byteCount))) {
                        throw new IOException("The watch reused a recording ID with different audio.");
                    }
                    return;
                }
                project = store.beginWatchTransfer(project, receipt == null);
                String projectId = store.knownProjectId(project);
                if (receipt == null) {
                    // Bind before reading the body so even a partly received clip keeps
                    // its destination if the phone changes projects while disconnected.
                    receipt = new JSONObject().put("projectUri", project.toString()).put("projectId", projectId)
                            .put("startedAtMs", startedAtMs).put("endedAtMs", endedAtMs)
                            .put("bytes", byteCount).put("accepted", false);
                    writeReceipt(receiptFile, receipt);
                } else if (receipt.has("projectId") && projectId != null && !projectId.equals(receipt.getString("projectId"))) {
                    throw new IOException("The watch recording belongs to a different project. Restore that project before retrying.");
                } else if (!project.toString().equals(receipt.getString("projectUri"))) {
                    writeReceipt(receiptFile, receipt.put("projectUri", project.toString()));
                }

                File incoming = accepted && pending == ProjectStore.WatchPending.ORIGINAL ? null : received;
                String fingerprint = receive(incoming, audio, byteCount);
                if ((accepted || receipt.has("fingerprint")) && !receipt.getString("fingerprint").equals(fingerprint)) {
                    throw new IOException("The watch reused a recording ID with different audio.");
                }
                if (!accepted) {
                    long encodedDurationMs = validateAudio(received);
                    receipt.put("fingerprint", fingerprint).put("encodedDurationMs", encodedDurationMs);
                    writeReceipt(receiptFile, receipt);
                }
                try (FileInputStream previous = store.prepareWatchRecording(id, incoming, accepted)) {
                    if (previous != null && (previous.getChannel().size() != byteCount
                            || !fingerprint.equals(receive(null, previous, byteCount)))) {
                        throw new IOException("The watch recording differs from the retained original.");
                    }
                }
                if (!accepted) {
                    // Commit the receipt before exposing a finalized journal to the
                    // publisher. After interruption, either the original remains to
                    // stage or it was already published and must never be recreated.
                    writeReceipt(receiptFile, receipt.put("accepted", true));
                }
                JSONObject metadata = new JSONObject().put("source", "wear-os")
                        .put("encodedDurationMs", receipt.getLong("encodedDurationMs"));
                String sha256 = ProjectArchive.hex(Base64.decode(fingerprint, Base64.NO_WRAP));
                store.publishWatchRecording(project, receipt.optString("projectId", null), id,
                        startedAtMs, endedAtMs, metadata, new ProjectStore.Digest(byteCount, sha256));
            } catch (JSONException failure) {
                throw new IOException("The watch recording receipt is unreadable.", failure);
            } finally {
                store.endWatchTransfer();
                if (received.exists()) received.delete();
            }
        }
    }

    static void verifyOlderReceipt(Context context, JSONObject journal, String projectId, ProjectStore.Digest original)
            throws IOException, JSONException {
        String capture = journal.getString("captureId");
        if (!capture.startsWith("capture-watch-")) return;
        UUID id = canonicalId(capture.substring("capture-watch-".length()));
        File directory = new File(context.getFilesDir(), RECEIPTS_DIRECTORY);
        JSONObject receipt = readReceipt(new AtomicFile(new File(directory, id + ".json")));
        if (receipt == null || !receipt.getBoolean("accepted")
                || !journal.getString("projectUri").equals(receipt.getString("projectUri"))
                || !projectId.equals(receipt.optString("projectId", projectId)))
            throw new IOException("The watch receipt does not confirm this capture.");
        verifyHeader(receipt, journal.getLong("startedAtMs"), journal.getLong("endedAtMs"), original.bytes);
        try {
            if (!original.hex.equals(ProjectArchive.hex(Base64.decode(receipt.getString("fingerprint"), Base64.NO_WRAP))))
                throw new IOException("The watch recording differs from the original receipt.");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("The watch receipt is unreadable.", invalid);
        }
    }

    private static UUID canonicalId(String value) throws IOException {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.toString().equals(value)) return parsed;
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // Reject abbreviated, malformed, or missing IDs before touching a file.
        }
        throw new IOException("The watch recording ID is invalid.");
    }

    private static String receive(File target, InputStream audio, long byteCount) throws IOException {
        MessageDigest digest = ProjectArchive.sha256();
        try (FileOutputStream output = target == null ? null : new FileOutputStream(target)) {
            DataInputStream input = new DataInputStream(audio);
            byte[] buffer = new byte[64 * 1024];
            long remaining = byteCount;
            while (remaining > 0) {
                int count = (int) Math.min(remaining, buffer.length);
                input.readFully(buffer, 0, count);
                if (output != null) output.write(buffer, 0, count);
                digest.update(buffer, 0, count);
                remaining -= count;
            }
            if (output != null) output.getFD().sync();
        }
        return Base64.encodeToString(digest.digest(), Base64.NO_WRAP);
    }

    private static long validateAudio(File file) throws IOException {
        try (DataInputStream header = new DataInputStream(new FileInputStream(file))) {
            header.readInt();
            if (header.readInt() != 0x66747970) throw new IOException("The watch recording is not an M4A original.");
        }
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            if (extractor.getTrackCount() == 1) {
                MediaFormat format = extractor.getTrackFormat(0);
                if (MediaFormat.MIMETYPE_AUDIO_AAC.equals(format.getString(MediaFormat.KEY_MIME))
                        && format.containsKey(MediaFormat.KEY_DURATION)) {
                    long durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000;
                    extractor.selectTrack(0);
                    // AAC priming can put the first valid sample before time zero.
                    if (durationMs > 0 && extractor.getSampleTrackIndex() == 0) return durationMs;
                }
            }
            throw new IOException("The watch recording has no finalized AAC audio track.");
        } catch (RuntimeException failure) {
            throw new IOException("The watch recording could not be opened.", failure);
        } finally {
            extractor.release();
        }
    }

    private static synchronized JSONObject readReceipt(AtomicFile file) throws IOException, JSONException {
        try { return ProjectJson.parseObject(file.readFully()); }
        catch (FileNotFoundException missing) {
            if (file.getBaseFile().exists()) throw missing;
            return null;
        }
    }

    private static void verifyHeader(JSONObject receipt, long startedAt, long endedAt,
                                     long byteCount) throws IOException, JSONException {
        if (receipt.getLong("startedAtMs") != startedAt || receipt.getLong("endedAtMs") != endedAt
                || receipt.getLong("bytes") != byteCount) {
            throw new IOException("The watch reused a recording ID with different size or timestamps.");
        }
    }

    private static synchronized void writeReceipt(AtomicFile file, JSONObject receipt) throws IOException {
        byte[] serialized = ProjectJson.encode(receipt.toString());
        FileOutputStream output = file.startWrite();
        try {
            output.write(serialized);
            file.finishWrite(output);
        } catch (IOException | RuntimeException failure) {
            file.failWrite(output);
            throw failure;
        }
        if (!java.util.Arrays.equals(serialized, file.readFully())) {
            throw new IOException("The phone could not preserve the watch recording receipt.");
        }
    }
}

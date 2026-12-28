package com.fieldnote.app;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.time.Instant;

record InterruptedAudio(Uri project, String projectId, String captureId, long startedAtMs, long durationMs,
                        String journalSha256, ProjectStore.Digest original) {
    static InterruptedAudio inspect(File file, JSONObject journal) throws IOException, JSONException {
        String id = journal.getString("captureId");
        long start = journal.getLong("startedAtMs");
        JSONObject metadata = journal.getJSONObject("metadata");
        JSONObject audio = metadata.getJSONObject("audio");
        if (!"MIC".equals(audio.optString("source")) || !"AAC".equals(audio.optString("codec"))
                || !"MPEG-4".equals(audio.optString("container")) || !file.isFile() || file.length() == 0)
            throw new IOException("No phone audio original was found.");
        long duration = encodedDuration(file);
        if (start < 0 || duration <= 0 || start > Long.MAX_VALUE - duration)
            throw new IOException("The interrupted recording has invalid capture times.");
        if (journal.has("markers"))
            EntryAnnotations.validateMarkerArray(journal.getJSONArray("markers"), id, duration);
        return new InterruptedAudio(Uri.parse(journal.getString("projectUri")), journal.getString("projectId"),
                id, start, duration, ProjectStore.indexDigest(journal), ProjectStore.digest(new FileInputStream(file)));
    }

    JSONObject recoveredMetadata(JSONObject journal) throws JSONException {
        return journal.getJSONObject("metadata")
                .put("capturePhase", "finalized")
                .put("encodedDurationMs", durationMs)
                .put("endedAtSource", "estimated from capture start and encoded audio duration")
                .put("interruptionReason", "Recovered from an interrupted phone recording")
                .put("recoveredAt", Instant.now().toString());
    }

    private static long mediaDataBytes(File file) throws IOException {
        long bytes = 0;
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length();
            while (input.getFilePointer() < length) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Audio review stopped.");
                long start = input.getFilePointer();
                long size = Integer.toUnsignedLong(input.readInt());
                int type = input.readInt();
                if (size == 1) size = input.readLong();
                else if (size == 0) size = length - start;
                long header = input.getFilePointer() - start;
                if (size < header || size > length - start) throw new IOException("The audio container is incomplete.");
                if (type == 0x6d646174) bytes += size - header; // ISO BMFF mdat
                input.seek(start + size);
            }
        }
        if (bytes == 0) throw new IOException("No audio data was found.");
        return bytes;
    }

    private static long encodedDuration(File file) throws IOException {
        long expectedBytes = mediaDataBytes(file);
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            if (extractor.getTrackCount() != 1) throw new IOException("Expected a single audio track.");
            MediaFormat format = extractor.getTrackFormat(0);
            if (!MediaFormat.MIMETYPE_AUDIO_AAC.equals(format.getString(MediaFormat.KEY_MIME)))
                throw new IOException("No AAC audio track was found.");
            int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            long durationUs = format.getLong(MediaFormat.KEY_DURATION);
            if (rate <= 0 || durationUs <= 0) throw new IOException("No audio duration was found.");
            extractor.selectTrack(0);
            ByteBuffer packet = ByteBuffer.allocateDirect(64 * 1024);
            long lastUs = Long.MIN_VALUE;
            long bytes = 0;
            while (extractor.getSampleTrackIndex() >= 0) {
                long timeUs = extractor.getSampleTime();
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Audio review stopped.");
                int size = extractor.readSampleData(packet, 0);
                if (timeUs <= lastUs || size <= 0)
                    throw new IOException("The interrupted audio track contains an unreadable packet.");
                bytes += size;
                lastUs = timeUs;
                packet.clear();
                if (!extractor.advance()) break;
            }
            // MediaRecorder varies packet durations. Its single audio track must account for the entire mdat payload.
            if (bytes != expectedBytes) throw new IOException("The interrupted audio track is incomplete.");
            return Math.round(durationUs / 1000.0);
        } catch (RuntimeException error) {
            throw new IOException("The interrupted audio track could not be read.", error);
        } finally {
            extractor.release();
        }
    }
}

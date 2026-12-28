package com.fieldnote.wear;

import android.content.Context;

import com.fieldnote.watchlink.WatchTransfer;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

final class WatchRecordingQueue {
    private static final String DIRECTORY = "pending-recordings";
    private static final String EXTENSION = ".m4a";

    record Capture(UUID id, long startedAtMillis, long endedAtMillis, File file) {
        WatchTransfer.Header header(long size) {
            return new WatchTransfer.Header(id, startedAtMillis, endedAtMillis, size);
        }
    }

    private WatchRecordingQueue() { }

    static File begin(Context context) throws IOException {
        File directory = new File(context.getFilesDir(), DIRECTORY);
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Cannot create watch recording directory");
        }
        // A failed final rename or interrupted recorder must never be overwritten
        // by the next session. Keep its original available for recovery.
        return File.createTempFile("recording-", ".part", directory);
    }

    static Capture commit(File temporary, UUID id, long startedAtMillis, long endedAtMillis) throws IOException {
        File completed = new File(temporary.getParentFile(),
                id + "_" + startedAtMillis + "_" + endedAtMillis + EXTENSION);
        Capture capture = new Capture(id, startedAtMillis, endedAtMillis, completed);
        WatchTransfer.validate(capture.header(temporary.length()));
        Files.move(temporary.toPath(), completed.toPath());
        return capture;
    }

    static List<Capture> pending(Context context) throws IOException {
        List<Capture> captures = new ArrayList<>();
        File directory = new File(context.getFilesDir(), DIRECTORY);
        File[] files = directory.listFiles();
        if (files == null) {
            if (Files.notExists(directory.toPath())) return captures;
            throw new IOException("Cannot read the saved watch recordings.");
        }
        for (File file : files) {
            String name = file.getName();
            if (!file.isFile() || !name.endsWith(EXTENSION)) continue;
            String[] fields = name.substring(0, name.length() - EXTENSION.length()).split("_");
            if (fields.length != 3) continue;
            try {
                UUID id = UUID.fromString(fields[0]);
                long start = Long.parseLong(fields[1]);
                long end = Long.parseLong(fields[2]);
                if (start > 0 && end >= start) captures.add(new Capture(id, start, end, file));
            } catch (IllegalArgumentException ignored) {
                // A file outside the queue format cannot be delivered as a capture.
            }
        }
        captures.sort(Comparator.comparingLong(Capture::startedAtMillis));
        return captures;
    }
}

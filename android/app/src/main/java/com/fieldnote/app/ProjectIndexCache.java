package com.fieldnote.app;

import android.util.AtomicFile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** The private index slot also accepts plain JSON from earlier versions. */
final class ProjectIndexCache {
    private static final int CACHE_BLOCK = 4 * 1024;
    private static final int BUFFER_SIZE = 16 * 1024;

    private ProjectIndexCache() {}

    static byte[] read(File file) throws IOException {
        try (BufferedInputStream input = new BufferedInputStream(new AtomicFile(file).openRead())) {
            return ProjectStore.readBytes(compressed(input) ? new GZIPInputStream(input, BUFFER_SIZE) : input);
        }
    }

    static boolean update(File file, byte[] verified) throws IOException {
        AtomicFile slot = new AtomicFile(file);
        boolean compress = verified.length > CACHE_BLOCK;
        if (matches(slot, verified, compress)) return false;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Project cache update interrupted.");
        FileOutputStream output = slot.startWrite();
        try {
            if (compress) {
                // AtomicFile must keep the descriptor open until finishWrite syncs it.
                BufferedOutputStream buffer = new BufferedOutputStream(output) {
                    @Override public void close() throws IOException { flush(); }
                };
                try (GZIPOutputStream gzip = new FastGzip(buffer)) {
                    gzip.write(verified);
                }
            } else {
                output.write(verified);
            }
            slot.finishWrite(output);
        } catch (IOException | RuntimeException failure) {
            slot.failWrite(output);
            throw failure;
        }
        if (!matches(slot, verified, compress)) throw new IOException("Cannot verify the updated project cache.");
        return true;
    }

    private static final class FastGzip extends GZIPOutputStream {
        FastGzip(BufferedOutputStream output) throws IOException {
            super(output, BUFFER_SIZE);
            def.setLevel(Deflater.BEST_SPEED);
        }
    }

    private static boolean compressed(BufferedInputStream input) throws IOException {
        input.mark(2);
        int magic = input.read() | (input.read() << 8);
        input.reset();
        return magic == GZIPInputStream.GZIP_MAGIC;
    }

    private static boolean matches(AtomicFile slot, byte[] verified, boolean compress) {
        try (BufferedInputStream file = new BufferedInputStream(slot.openRead())) {
            if (compressed(file) != compress) return false;
            return ProjectStore.matchesBytes(compress ? new GZIPInputStream(file, BUFFER_SIZE) : file, verified);
        } catch (IOException missingOrDamaged) {
            return false;
        }
    }
}

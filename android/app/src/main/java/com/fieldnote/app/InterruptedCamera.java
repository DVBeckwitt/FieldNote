package com.fieldnote.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.time.Instant;

record InterruptedCamera(Uri project, String projectId, String fileName, String kind, long startedAtMs,
                         long durationMs, String journalSha256, ProjectStore.Digest original) {
    static InterruptedCamera inspect(File file, JSONObject journal) throws IOException, JSONException {
        String kind = journal.getString("kind");
        long start = journal.getLong("startedAtMs");
        if (!file.isFile() || file.length() == 0) throw new IOException("The camera original is missing.");
        long duration = 0;
        if ("photo".equals(kind)) checkJpeg(file);
        else if ("video".equals(kind)) duration = InlineCamera.validateVideo(file);
        else throw new IOException("This capture is not a camera original.");
        if (start < 0 || start > Long.MAX_VALUE - duration) throw new IOException("The camera request time is invalid.");
        return new InterruptedCamera(Uri.parse(journal.getString("projectUri")), journal.getString("projectId"),
                file.getName(), kind, start, duration, ProjectStore.indexDigest(journal),
                ProjectStore.digest(new FileInputStream(file)));
    }

    private static void checkJpeg(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            if (input.length() < 4 || input.readUnsignedShort() != 0xffd8)
                throw new IOException("Missing JPEG header.");
            input.seek(input.length() - 2);
            if (input.readUnsignedShort() != 0xffd9) throw new IOException("The JPEG is incomplete.");
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0 || !"image/jpeg".equals(options.outMimeType))
            throw new IOException("The photo has no readable JPEG image.");
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 512)
            options.inSampleSize *= 2;
        Bitmap preview = BitmapFactory.decodeFile(file.getPath(), options);
        if (preview == null) throw new IOException("The JPEG could not be decoded.");
        preview.recycle();
    }

    JSONObject recoveredMetadata(JSONObject journal) throws JSONException {
        JSONObject result = journal.getJSONObject("metadata")
                .put("timeSource", "capture_request_wall_clock")
                .put("originalEncodingPreserved", true)
                .put("recoveredAt", Instant.now().toString());
        if ("video".equals(kind)) result.put("encodedDurationMs", durationMs)
                .put("endedAtSource", "estimated from request time and encoded video duration");
        return result;
    }
}

package com.fieldnote.app;

import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Uncompressed project storage. ProjectStore serializes mutations and supplies SAF access. */
final class WorkingProjectFiles {
    private static final String INDEX = "index.json";
    private static final String PENDING_INDEX = "index.pending.json";
    private static final String DIRECTORY = DocumentsContract.Document.MIME_TYPE_DIR;
    private static final String BINARY = "application/octet-stream";
    private static final long MEDIA_LIMIT = 4L * 1024L * 1024L * 1024L;
    private static final int INDEX_LIMIT = 32 * 1024 * 1024;

    private final ProjectStore store;

    WorkingProjectFiles(ProjectStore store) { this.store = store; }

    Uri create(Uri parentTree, String name, JSONObject index, ProjectArchive.MediaSource source)
            throws IOException, JSONException {
        byte[] encoded = prepare(index).bytes;
        Uri parent = store.directoryUri(parentTree);
        Set<String> names = new HashSet<>();
        for (String child : store.children(parent).keySet()) names.add(folded(child));
        String candidate = name;
        for (int suffix = 2; names.contains(folded(candidate)); suffix++) {
            candidate = name + " (" + suffix + ")";
        }
        Uri project = createNamed(parent, DIRECTORY, candidate);
        Uri originals = createNamed(project, DIRECTORY, "media");
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                String path = item.getString("path");
                ProjectStore.Digest expected = fingerprint(item);
                try (InputStream input = source.open(path)) {
                    Uri destination = createNamed(originals, BINARY, ProjectStore.mediaFilename(path));
                    writeOriginal(destination, input, expected);
                }
            }
        }
        // The workspace becomes readable only after every original was verified.
        writeVerifiedIndex(createNamed(project, "application/json", INDEX), encoded);
        return project;
    }

    JSONObject read(Uri directory) throws IOException, JSONException {
        return readCopy(directory).index;
    }

    IndexCopy readCopy(Uri directory) throws IOException, JSONException {
        return readCopy(directory, null);
    }

    IndexCopy readCopy(Uri directory, ProjectStore.VerifiedView displayed) throws IOException, JSONException {
        Uri project = store.directoryUri(directory);
        return readSlots(project, store.children(project), null, displayed).latest();
    }

    IndexCopy recheckCopy(Uri directory, IndexCopy expected) throws IOException, JSONException {
        Uri project = store.directoryUri(directory);
        return readSlots(project, store.children(project), expected, null).latest();
    }

    IndexCopy readForRetry(Uri directory, ProjectStore.EditBase base, IndexCopy edit) throws IOException, JSONException {
        Uri project = store.directoryUri(directory);
        IndexSlots slots = readSlots(project, store.children(project), null, null, edit);
        IndexCopy latest = slots.latest();
        IndexCopy older = latest == slots.pending ? slots.canonical : slots.pending;
        // Older journals can predate the interrupted-write record. A matching
        // new revision does not establish that its other copy is safe to replace.
        if (older != null && older != latest && latest.index.optLong("revision") == edit.index.optLong("revision")
                && !base.matches(older)) {
            throw new IOException("The other project index changed during the pending edit. Both copies were preserved.");
        }
        return latest;
    }

    void verifyForClose(Uri directory, IndexCopy expected) throws IOException, JSONException {
        Map<String, ProjectStore.Document> originals = mediaFiles(directory);
        JSONArray entries = expected.index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                String filename = ProjectStore.mediaFilename(item.getString("path"));
                ProjectStore.Document original = originals.get(filename);
                ProjectStore.Digest fingerprint = fingerprint(item);
                if (original == null || original.isDirectory()
                        || !fingerprint.equals(ProjectStore.digest(store.openInput(original.uri), fingerprint.bytes))) {
                    throw new IOException("The original media file is missing or changed: " + filename);
                }
            }
        }
        Uri project = store.directoryUri(directory);
        Map<String, ProjectStore.Document> children = store.children(project);
        IndexSlots slots = readSlots(project, children, expected, null);
        IndexCopy latest = slots.latest();
        if (latest != expected)
            throw new IOException("The project changed while finishing. Review the project and try again.");
        // The folder's main index must be current when opened outside Fieldnote.
        if (slots.canonical != latest) {
            Uri canonical = fileOrCreate(project, children, INDEX, "application/json");
            writeVerifiedIndex(canonical, latest.bytes);
            store.confirmMirror(project);
        }
    }

    void writeIndex(Uri directory, IndexCopy previous, IndexCopy next) throws IOException, JSONException {
        Uri project = store.directoryUri(directory);
        Map<String, ProjectStore.Document> children = store.children(project);
        IndexSlots slots = readSlots(project, children, previous, null, next);
        if (slots.latest() != previous)
            throw new IOException("The working project changed while preparing the save. Open it again and retry.");
        writeNext(project, children, slots, previous, next);
    }

    private void writeNext(Uri project, Map<String, ProjectStore.Document> children, IndexSlots slots,
                           IndexCopy latest, IndexCopy next) throws IOException, JSONException {
        if (!latest.index.getString("id").equals(next.index.getString("id"))
                || latest.index.optLong("revision") + 1 != next.index.optLong("revision")) {
            throw new IOException("The working project changed while preparing the save. Open it again and retry.");
        }

        Uri canonical = fileOrCreate(project, children, INDEX, "application/json");
        if (slots.canonical != latest) {
            // Never truncate the sole verified copy of the latest committed revision.
            writeVerifiedIndex(canonical, latest.bytes);
            store.confirmMirror(project);
        }
        Uri pending = fileOrCreate(project, children, PENDING_INDEX, "application/json");
        byte[] observed = null;
        boolean mirroring = false;
        try {
            writeIndexBytes(pending, next.bytes);
            observed = ProjectStore.readBytes(store.openInput(pending), next.bytes);
            if (observed != next.bytes) throw new IOException("The storage provider did not preserve the complete project index.");
            Map<String, ProjectStore.Document> published = store.children(project);
            if (!sameFile(published.get(PENDING_INDEX), pending) || !sameFile(published.get(INDEX), canonical)
                    || !ProjectStore.matchesBytes(store.openInput(canonical), latest.bytes)) {
                throw new IOException("The project changed outside Fieldnote while saving. Both index copies were preserved.");
            }
            mirroring = true;
            writeVerifiedIndex(canonical, next.bytes);
        } catch (IOException | RuntimeException failure) {
            boolean interrupted = Thread.interrupted();
            try {
                if (observed == null) {
                    long size = -1;
                    try { size = store.reportedSize(pending); }
                    catch (RuntimeException unavailable) { failure.addSuppressed(unavailable); }
                    if (size < next.bytes.length) {
                        try { observed = ProjectStore.readBytes(store.openInput(pending), next.bytes); }
                        catch (IOException | RuntimeException unavailable) { failure.addSuppressed(unavailable); }
                    }
                }
                store.rememberUnconfirmedIndex(project, latest.bytes, next.bytes, mirroring,
                        isPartialCopy(observed, next.bytes) ? observed : null);
            } catch (IOException | RuntimeException recording) {
                failure.addSuppressed(recording);
                throw failure;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            // A verified pending copy can repair a failed mirror on the next save.
            if (!mirroring || interrupted || !(failure instanceof IOException) || failure instanceof InterruptedIOException) throw failure;
            return;
        }
        store.confirmMirror(project);
    }

    void addOriginal(Uri directory, JSONObject media, File source, UUID stagingId) throws IOException, JSONException {
        String filename = ProjectStore.mediaFilename(media.getString("path"));
        ProjectStore.Digest expected = fingerprint(media);
        Uri originals = mediaDirectory(directory);
        Map<String, ProjectStore.Document> children = store.children(originals);
        ProjectStore.Document existing = children.get(filename);
        if (existing != null) {
            if (!existing.isDirectory() && expected.equals(ProjectStore.digest(store.openInput(existing.uri), expected.bytes))) return;
            throw new IOException("A different original already uses this filename. Both originals were preserved.");
        }

        String stagedName = stagingId + ".pending";
        ProjectStore.Document retained = children.get(stagedName);
        Uri staged = null;
        Uri published;
        try {
            if (retained != null) {
                if (retained.isDirectory() || !expected.equals(ProjectStore.digest(store.openInput(retained.uri), expected.bytes))) {
                    throw new IOException("A different temporary copy was preserved. Move " + stagedName + " out of media before retrying.");
                }
                if (hasIndexedPath(read(directory), "media/" + stagedName)) {
                    throw new IOException("An indexed original already uses the pending filename. Both originals were preserved.");
                }
                staged = retained.uri;
            } else {
                try (InputStream input = new FileInputStream(source)) {
                    staged = createNamed(originals, BINARY, stagedName);
                    writeOriginal(staged, input, expected);
                }
            }
            published = store.renameDocument(staged, filename);
        } catch (IOException failed) {
            if (retained == null && staged != null && source.isFile()) {
                try { store.discardStagedCopy(staged, stagedName); }
                catch (IOException cleanup) { failed.addSuppressed(cleanup); }
            }
            throw failed;
        }
        if (!filename.equals(store.document(published).name)
                || !expected.equals(ProjectStore.digest(store.openInput(published), expected.bytes))) {
            throw new IOException("The storage provider did not preserve the finalized original.");
        }
    }

    Uri mediaUri(Uri directory, String path) throws IOException {
        String filename = ProjectStore.mediaFilename(path);
        return originalUri(mediaFiles(directory), filename);
    }

    Map<String, ProjectStore.Document> mediaFiles(Uri directory) throws IOException {
        return store.children(mediaDirectory(directory));
    }

    static Uri originalUri(Map<String, ProjectStore.Document> files, String filename) throws IOException {
        ProjectStore.Document file = files.get(filename);
        if (file == null || file.isDirectory()) throw new IOException("The original media file is missing: " + filename);
        return file.uri;
    }

    private Uri mediaDirectory(Uri project) throws IOException {
        ProjectStore.Document originals = store.children(store.directoryUri(project)).get("media");
        if (originals == null || !originals.isDirectory()) throw new IOException("The project's media folder is missing.");
        return originals.uri;
    }

    private Uri createNamed(Uri parent, String type, String name) throws IOException {
        Uri created = store.createDocument(parent, type, name);
        if (!name.equals(store.document(created).name)) {
            throw new IOException("The storage provider changed a project filename. Choose a location that preserves filenames.");
        }
        return created;
    }

    private Uri fileOrCreate(Uri parent, Map<String, ProjectStore.Document> children, String name, String mime)
            throws IOException {
        ProjectStore.Document existing = children.get(name);
        if (existing == null) return createNamed(parent, mime, name);
        if (existing.isDirectory()) throw new IOException("A folder is using a reserved project filename: " + name);
        return existing.uri;
    }

    private static boolean sameFile(ProjectStore.Document document, Uri expected) {
        return document != null && !document.isDirectory() && expected.equals(document.uri);
    }

    private IndexSlots readSlots(Uri project, Map<String, ProjectStore.Document> children, IndexCopy expected,
                                 ProjectStore.VerifiedView displayed) throws IOException {
        return readSlots(project, children, expected, displayed, null);
    }

    private IndexSlots readSlots(Uri project, Map<String, ProjectStore.Document> children, IndexCopy expected,
                                 ProjectStore.VerifiedView displayed, IndexCopy staged) throws IOException {
        byte[] current = readIndexBytes(children.get(INDEX), expected == null ? null : expected.bytes);
        byte[] second = readIndexBytes(children.get(PENDING_INDEX), expected == null ? current : expected.bytes);
        IndexCopy canonical = parseIndex(current, second, expected, displayed, null);
        IndexCopy pending = second != null && store.isInterruptedIndex(project, second) ? null
                : parseIndex(second, current, expected == null ? canonical : expected, displayed, staged);
        boolean newerPending = canonical != null && pending != null
                && pending.index.optLong("revision") > canonical.index.optLong("revision");
        store.checkUnconfirmedIndex(project, current, pending == null ? null : pending.bytes, newerPending);
        return new IndexSlots(canonical, pending);
    }

    private byte[] readIndexBytes(ProjectStore.Document file, byte[] reference) throws IOException {
        if (file == null) return null;
        if (file.isDirectory()) throw new IOException("A folder is using a reserved project index filename.");
        // A provider read failure is not proof of a truncated copy. In particular, it
        // must never authorize replacing an inaccessible, potentially newer revision.
        return ProjectStore.readBytes(store.openInput(file.uri), reference);
    }

    static boolean isPartialCopy(byte[] bytes, byte[] other) {
        if (bytes == null || other == null || bytes.length >= other.length) return false;
        for (int i = 0; i < bytes.length; i++) if (bytes[i] != other[i]) return false;
        return true;
    }

    private IndexCopy parseIndex(byte[] bytes, byte[] other, IndexCopy verified,
                                 ProjectStore.VerifiedView displayed, IndexCopy staged) throws IOException {
        if (bytes == null) return null;
        if (verified != null && bytes == verified.bytes) return verified;
        if (displayed != null && displayed.matches(bytes)) return new IndexCopy(displayed.index, bytes);
        try {
            JSONObject index = ProjectJson.parseObject(bytes);
            store.validateIndex(index);
            return new IndexCopy(index, bytes);
        } catch (ProjectJson.UnsupportedDocumentException unsupported) {
            if (isPartialCopy(bytes, other) || (staged != null && isPartialCopy(bytes, staged.bytes))) return null;
            throw unsupported;
        } catch (InterruptedIOException unavailable) {
            throw unavailable;
        } catch (IOException | JSONException invalid) {
            return null;
        }
    }

    IndexCopy prepare(JSONObject index) throws IOException, JSONException {
        store.validateIndex(index);
        ProjectArchive.validatePortableIndex(index);
        JSONObject snapshot = ProjectJson.copyObject(index);
        String json = snapshot.toString();
        if (json == null) throw new JSONException("The project index could not be encoded.");
        byte[] bytes = ProjectJson.encode(json);
        if (bytes.length > INDEX_LIMIT) throw new ProjectJson.LimitExceededException("The project index exceeds the 32 MiB limit.");
        // Enforce the reader's structural limits before touching either copy.
        ProjectJson.validateStructure(json);
        return new IndexCopy(snapshot, bytes);
    }

    IndexCopy recoverEdit(byte[] bytes) throws IOException, JSONException {
        JSONObject index = ProjectJson.parseObject(bytes);
        store.validateIndex(index);
        ProjectArchive.validatePortableIndex(index);
        return new IndexCopy(index, bytes);
    }

    private void writeIndexBytes(Uri target, byte[] expected) throws IOException {
        try (OutputStream output = store.openOutput(target)) { output.write(expected); }
    }

    private void writeVerifiedIndex(Uri target, byte[] expected) throws IOException {
        writeIndexBytes(target, expected);
        if (!ProjectStore.matchesBytes(store.openInput(target), expected)) {
            throw new IOException("The storage provider did not preserve the complete project index.");
        }
    }

    private void writeOriginal(Uri target, InputStream source, ProjectStore.Digest expected) throws IOException {
        try (OutputStream output = store.openOutput(target)) {
            ProjectStore.transferBounded(source, output, expected.bytes);
        }
        if (!expected.equals(ProjectStore.digest(store.openInput(target), expected.bytes))) {
            throw new IOException("The copied original did not match its expected length and checksum.");
        }
    }

    private static ProjectStore.Digest fingerprint(JSONObject media) throws IOException, JSONException {
        long bytes = media.getLong("bytes");
        String sha = media.getString("sha256").toLowerCase(Locale.ROOT);
        if (bytes < 1 || bytes > MEDIA_LIMIT || !sha.matches("[0-9a-f]{64}")) {
            throw new IOException("An original has an invalid length or checksum.");
        }
        return new ProjectStore.Digest(bytes, sha);
    }

    private static boolean hasIndexedPath(JSONObject index, String path) throws JSONException {
        String expected = folded(path);
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                if (expected.equals(folded(media.getJSONObject(j).getString("path")))) return true;
            }
        }
        return false;
    }

    private static String folded(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    static final class IndexCopy {
        final JSONObject index;
        final byte[] bytes;

        private IndexCopy(JSONObject index, byte[] bytes) {
            this.index = index;
            this.bytes = bytes;
        }
    }

    private static final class IndexSlots {
        final IndexCopy canonical;
        final IndexCopy pending;

        IndexSlots(IndexCopy canonical, IndexCopy pending) {
            this.canonical = canonical;
            this.pending = pending;
        }

        IndexCopy latest() throws IOException, JSONException {
            if (canonical == null && pending == null) throw new IOException("The folder has no readable Fieldnote project index.");
            if (canonical == null) return pending;
            if (pending == null || canonical == pending) return canonical;
            long currentRevision = canonical.index.optLong("revision");
            long pendingRevision = pending.index.optLong("revision");
            if (!canonical.index.getString("id").equals(pending.index.getString("id"))
                    || (currentRevision == pendingRevision && !Arrays.equals(canonical.bytes, pending.bytes))) {
                throw new IOException("The folder contains conflicting project index copies. Both copies were preserved.");
            }
            return currentRevision >= pendingRevision ? canonical : pending;
        }
    }
}

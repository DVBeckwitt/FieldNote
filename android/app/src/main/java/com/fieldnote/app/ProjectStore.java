package com.fieldnote.app;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.AtomicFile;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileFilter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Editable projects use uncompressed working folders. Finished ZIPs are portable snapshots.
 * SAF providers do not promise atomic replacement. Durable private previous/next archives
 * and a journal protect publication, and failed captures retain their original bytes.
 * A successful save requires a fresh read and full verification of the selected ZIP.
 * Legacy project folders remain readable and are copied, never modified, during migration.
 * Unfinished or invalid recordings are retained without claiming that they were saved.
 */
public final class ProjectStore {
    // A host can be recreated between Save and the storage lock. Keep edits in
    // submission order even when the new editor is ready before the old write.
    static final Executor EDITS = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();
    private static final Object CAPTURE_LOCK = new Object();
    private static final Object CACHE_LOCK = new Object();
    private static CachedRevision lastCacheRead;
    private static final Object PREF_LOCK = new Object();
    private static File checkedArchiveWorkDirectory;
    private static volatile long publishedGeneration;
    private static final long MAX_ARCHIVE_BYTES = 8L * 1024 * 1024 * 1024;
    private static final String INDEX = "index.json";
    private static final String BACKUP = "index.backup.json";
    private static final String PENDING_INDEX = "index.pending.json";
    private static final String LAST_CREATED_PROJECT = "last-created-project";
    private static final String WORKING = "working-project:";
    private static final String WORKING_ID = "working-project-id:";
    private static final String WORKING_NAME = "working-project-name:";
    private static final String MIRROR_BASE = "unconfirmed-index-base:";
    private static final String MIRROR_NEXT = "unconfirmed-index-next:";
    private static final String MIRROR_VERIFIED = "unconfirmed-index-verified:";
    private static final String MIRROR_PARTIAL = "unconfirmed-index-partial:";
    private static final String STALE_CACHE = "stale-project-cache:";
    private static final int MAX_PROJECT_NAME = 100;
    private static final String CLOSED = "closed-project:";
    private static final String EDITABLE_COPY = "editable-copy:";
    private static final String IMPORTED_ID = "imported-project-id:";
    private static final String ADOPTED_PUBLICATION = "adopted-archive-publication:";
    private static final String WORKING_FLOW = "working-project-flow";
    private static final Set<String> ACTIVE_CAPTURES = new HashSet<>();
    private static Uri finishingProject;
    private static Uri receivingWatchProject;
    private static final int JSON_LIMIT = 32 * 1024 * 1024;
    private static final int JSON_BLOCK = 16 * 1024;
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter
            .ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US).withZone(ZoneOffset.UTC);
    private final ContentResolver resolver;
    private final Context appContext;
    private final SharedPreferences preferences;
    private final File pendingDirectory;
    private final File publicationsDirectory;
    private final File workingEditsDirectory;
    private final File archiveWorkDirectory;
    private final File projectCacheDirectory;
    private final WorkingProjectFiles workingFiles = new WorkingProjectFiles(this);
    private volatile String lastError = "";

    public ProjectStore(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        resolver = app.getContentResolver();
        preferences = app.getSharedPreferences("fieldnote-folders", Context.MODE_PRIVATE);
        pendingDirectory = new File(app.getFilesDir(), "pending-captures");
        publicationsDirectory = new File(app.getFilesDir(), "archive-publications");
        workingEditsDirectory = new File(app.getFilesDir(), "working-project-edits");
        archiveWorkDirectory = new File(app.getCacheDir(), "archive-work");
        projectCacheDirectory = new File(app.getCacheDir(), "project-index");
    }

    /** Process-local notification hint for durable project changes. */
    public static long publicationGeneration() { return publishedGeneration; }

    /** Starts an editable project in the selected folder. */
    public Uri createWorkingProject(Uri parent, String name) throws IOException {
        synchronized (LOCK) {
            try {
                String clean = folderName(name);
                JSONObject index = newProjectIndex(clean);
                Uri directory = workingFiles.create(parent, clean, index, path -> {
                    throw new IOException("An empty project has no originals.");
                });
                registerWorkingProject(directory, index, parent, null, true, null);
                cacheVerifiedProject(directory, index);
                return directory;
            } catch (JSONException failure) { throw problem("Could not create the project folder", failure); }
        }
    }

    /** Imports a verified snapshot as an editable folder, leaving the source untouched. */
    public Uri importWorkingProject(Uri source, Uri parent) throws IOException {
        synchronized (LOCK) {
            if (source == null) throw new IOException("Choose a project to import.");
            clearInterruptedArchiveWork();
            Uri journalSource = bookmarkedImportSource(source);
            Uri existing = preferenceUri(EDITABLE_COPY + journalSource);
            if (isWorkingProject(existing)) {
                String expected = preferences.getString(IMPORTED_ID + journalSource, null);
                try { queueProjectTranscripts(existing, readWorkingIndex(existing, null, expected).index); }
                catch (JSONException failure) { throw problem("Could not open the imported project", failure); }
                setCurrentProject(existing);
                return existing;
            }
            ProjectArchive.Verified archive = null;
            try {
                Uri directory;
                JSONObject index;
                File publication = publicationDirectory(journalSource);
                JSONObject pending = hasPublication(publication) ? publicationRecord(publication, journalSource) : null;
                boolean adoptPublication = pending != null && !isLegacyFinish(pending);
                synchronized (CAPTURE_LOCK) {
                    requireNoCaptureFor(journalSource, false);
                    if (!source.equals(journalSource)) requireNoCaptureFor(source, false);
                    if (isReceivingWatchFor(journalSource) || isReceivingWatchFor(source)) {
                        throw new IOException("Wait for the watch recording to arrive before importing.");
                    }
                }
                if (adoptPublication || isArchive(source)) {
                    archive = adoptPublication ? archiveForWorkingImport(source, publication, pending)
                            : readArchive(source, false);
                    index = archive.index;
                    try (ZipFile originals = new ZipFile(archive.file)) {
                        directory = workingFiles.create(parent, folderName(index.getString("name")), index,
                                path -> originals.getInputStream(originals.getEntry(path)));
                    }
                } else {
                    index = readLegacyProject(source);
                    directory = workingFiles.create(parent, folderName(index.getString("name")), index,
                            path -> openInput(legacyMediaUri(source, path)));
                }
                // A copied project may contain a pending transcript from an earlier app
                // session or a manually copied working snapshot.
                registerWorkingProject(directory, index, parent, journalSource, false, adoptPublication ? archive.sha256 : null);
                if (adoptPublication) clearAdoptedPublication(journalSource, publication);
                queueProjectTranscripts(directory, index);
                cacheVerifiedProject(directory, index);
                if (!isArchiveFixture(source)) {
                    boolean retry;
                    try { retry = retryablePendingCount() > 0; }
                    catch (UncheckedIOException unavailable) { retry = true; }
                    if (retry) ProjectPublisher.retry(appContext);
                }
                return directory;
            } catch (JSONException failure) { throw problem("Could not import this project", failure); }
            finally { if (archive != null) deleteWorkFile(archive.file); }
        }
    }

    /** Matches picker aliases without changing a previously persisted journal URI or its grant. */
    private Uri bookmarkedImportSource(Uri selected) throws IOException {
        String documentId = importDocumentId(selected);
        if (documentId == null || hasPublication(publicationDirectory(selected))) return selected;
        List<Uri> bookmarked = projects();
        Uri matchingBookmark = selected;
        boolean hasEditableCopy = isWorkingProject(preferenceUri(EDITABLE_COPY + selected));
        for (Uri saved : bookmarked) {
            if (saved.equals(selected) || isWorkingProject(saved)
                    || !java.util.Objects.equals(selected.getAuthority(), saved.getAuthority())
                    || !documentId.equals(importDocumentId(saved))) continue;
            if (hasPublication(publicationDirectory(saved))) return saved;
            if (!hasEditableCopy && isWorkingProject(preferenceUri(EDITABLE_COPY + saved))) {
                matchingBookmark = saved;
                hasEditableCopy = true;
            } else if (!hasEditableCopy && matchingBookmark.equals(selected) && !bookmarked.contains(selected)) {
                matchingBookmark = saved;
            }
        }
        return matchingBookmark;
    }

    private static String importDocumentId(Uri uri) {
        if (!"content".equals(uri.getScheme()) || uri.getAuthority() == null) return null;
        try { return DocumentsContract.getDocumentId(uri); }
        catch (IllegalArgumentException notDocument) {
            try { return DocumentsContract.getTreeDocumentId(uri); }
            catch (IllegalArgumentException notTree) { return null; }
        }
    }

    public boolean isWorkingProject(Uri project) {
        return project != null && preferences.contains(WORKING + project);
    }

    String knownProjectId(Uri project) {
        return preferences.getString(WORKING_ID + project, null);
    }

    private String knownProjectName(Uri project) {
        return preferences.getString(WORKING_NAME + project, null);
    }

    record ProjectLabel(String id, String name) {}

    ProjectLabel knownProjectLabel(Uri project) {
        var saved = preferences.getAll();
        Object id = saved.get(WORKING_ID + project);
        Object name = saved.get(WORKING_NAME + project);
        return new ProjectLabel(id instanceof String value && !value.trim().isEmpty() ? value : null,
                name instanceof String label && !label.isEmpty() ? label : null);
    }

    String projectListName(Uri project) throws IOException {
        if (isWorkingProject(project)) {
            String name = knownProjectName(project);
            if (name != null) return name;
        }
        JSONObject cached = readCachedProject(project);
        return (cached == null ? readProject(project) : cached).optString("name", "Project");
    }

    private void rememberWorkingIndex(Uri project, JSONObject index) {
        String id = index.optString("id");
        String name = index.optString("name");
        if (name.isEmpty() || name.length() > MAX_PROJECT_NAME) name = null;
        if (id.equals(knownProjectId(project)) && java.util.Objects.equals(name, knownProjectName(project)))
            return;
        preferences.edit().putString(WORKING_ID + project, id).putString(WORKING_NAME + project, name).apply();
    }

    // An external editor need not increment the revision. Keep the previous and
    // attempted byte identities until the main index is known to be current.
    void rememberUnconfirmedIndex(Uri project, byte[] previous, byte[] next, boolean verified, byte[] partial)
            throws IOException {
        if (!preferences.edit().putString(MIRROR_BASE + project, digestBytes(previous))
                .putString(MIRROR_NEXT + project, digestBytes(next))
                .putBoolean(MIRROR_VERIFIED + project, verified)
                .putString(MIRROR_PARTIAL + project, partial == null ? null : digestBytes(partial)).commit())
            throw new IOException("The interrupted save could not be recorded on this phone.");
    }

    private SharedPreferences.Editor clearMirrorRecord(SharedPreferences.Editor edit, Uri project) {
        return edit.remove(MIRROR_BASE + project).remove(MIRROR_NEXT + project)
                .remove(MIRROR_VERIFIED + project).remove(MIRROR_PARTIAL + project);
    }

    void confirmMirror(Uri project) throws IOException {
        if (preferences.contains(MIRROR_NEXT + project) && !clearMirrorRecord(preferences.edit(), project).commit())
            throw new IOException("The index was repaired, but Fieldnote could not record the repair.");
    }

    void checkUnconfirmedIndex(Uri project, byte[] current, byte[] pending, boolean newerPending) throws IOException {
        String next = preferences.getString(MIRROR_NEXT + project, null);
        if (next == null) return;
        String base = preferences.getString(MIRROR_BASE + project, null);
        String main = current == null ? null : digestBytes(current);
        if (next.equals(main) || (current != null && Arrays.equals(current, pending) && !main.equals(base))) {
            confirmMirror(project);
            return;
        }
        boolean verified = preferences.getBoolean(MIRROR_VERIFIED + project, false);
        if (pending == null || !next.equals(digestBytes(pending))) {
            if (verified && !(newerPending && main.equals(base)))
                throw new IOException("The most recent saved index is unavailable. Restore access to index.pending.json before continuing.");
            return;
        }
        if (current != null && !main.equals(base) && !WorkingProjectFiles.isPartialCopy(current, pending))
            throw new IOException("The project changed outside Fieldnote during a save. Both index copies were preserved. Restore the original index.json before retrying.");
        if (!verified && !preferences.edit().putBoolean(MIRROR_VERIFIED + project, true).commit())
            throw new IOException("Fieldnote could not record the verified second index.");
    }

    boolean isInterruptedIndex(Uri project, byte[] bytes) throws IOException {
        String partial = preferences.getString(MIRROR_PARTIAL + project, null);
        return partial != null && partial.equals(digestBytes(bytes));
    }

    /** Verifies and closes the project in place, keeping its folder available to reopen. */
    public Uri finishWorkingProject(Uri project) throws IOException {
        return finishWorkingProject(project, knownProjectId(project));
    }

    Uri finishWorkingProject(Uri project, String expectedProjectId) throws IOException {
        synchronized (LOCK) {
            if (project == null) throw new IOException("Open a project before finishing it.");
            if (!isWorkingProject(project)) throw new IOException("Open an editable project before finishing it.");
            if (project.equals(preferenceUri(CLOSED + project))) return project;
            synchronized (CAPTURE_LOCK) {
                requireNoCaptureFor(project, true);
                if (isReceivingWatchFor(project)) throw new IOException("Wait for the watch recording to arrive before finishing.");
                finishingProject = project;
            }
            try {
                completeWorkingEdit(project, expectedProjectId);
                WorkingProjectFiles.IndexCopy index = workingFiles.readCopy(project);
                requireFinishIdentity(index.index, expectedProjectId);
                if (queueProjectTranscripts(project, index.index)) {
                    throw new IOException("Wait for audio transcription to finish, then try again.");
                }
                workingFiles.verifyForClose(project, index);
                synchronized (PREF_LOCK) {
                    SharedPreferences.Editor edit = preferences.edit().putString(CLOSED + project, project.toString());
                    if (project.equals(currentProject())) edit.remove("current-project");
                    if (project.equals(preferenceUri(LAST_CREATED_PROJECT))) edit.remove(LAST_CREATED_PROJECT);
                    if (!edit.commit()) throw new IOException("The project folder could not be closed. Try Finish again.");
                }
                return project;
            } catch (JSONException failure) { throw problem("Could not finish this project", failure); }
            finally { synchronized (CAPTURE_LOCK) { finishingProject = null; } }
        }
    }

    private static void requireFinishIdentity(JSONObject index, String projectId) throws IOException {
        if (projectId != null && !projectId.equals(index.optString("id")))
            throw new IOException("This folder contains a different project. Restore the original project before finishing.");
    }

    private void registerWorkingProject(Uri directory, JSONObject index, Uri parent, Uri source, boolean created,
                                        String adoptedPublication) throws IOException, JSONException {
        synchronized (PREF_LOCK) {
            JSONArray bookmarks = new JSONArray();
            for (Uri saved : projects()) if (!directory.equals(saved)) bookmarks.put(saved.toString());
            bookmarks.put(directory.toString());
            SharedPreferences.Editor edit = preferences.edit().putString("projects", bookmarks.toString())
                    .putBoolean(WORKING_FLOW, true).putString(WORKING + directory, parent.toString())
                    .remove(CLOSED + directory)
                    .putString(WORKING_ID + directory, index.getString("id"))
                    .putString(WORKING_NAME + directory, index.getString("name"))
                    .putString("current-project", directory.toString());
            clearMirrorRecord(edit, directory);
            if (source != null) edit.putString(EDITABLE_COPY + source, directory.toString())
                    .putString(IMPORTED_ID + source, index.getString("id"));
            if (adoptedPublication != null) edit.putString(ADOPTED_PUBLICATION + source, adoptedPublication);
            Uri last = preferenceUri(LAST_CREATED_PROJECT);
            if (created || !isWorkingProject(last)) {
                edit.putString(LAST_CREATED_PROJECT, directory.toString());
            }
            if (!edit.commit()) throw new IOException("The editable project exists, but Fieldnote could not remember its location.");
        }
    }

    private ProjectArchive.Verified archiveForWorkingImport(Uri source, File directory, JSONObject pending)
            throws IOException, JSONException {
        ProjectArchive.Verified next = publicationArchive(directory, pending, "next");
        ProjectArchive.Verified external;
        try { external = readExternalArchive(source); }
        catch (InvalidProjectArchiveException interruptedWrite) { return next; }
        try {
            if ((next.sha256.equals(external.sha256) && next.bytes == external.bytes)
                    || (pending.optString("previousSha256").equals(external.sha256)
                    && pending.optLong("previousBytes", -1L) == external.bytes)) return next;
            throw new IOException("The ZIP changed after a pending save. The external file and the private recovery copy are both retained.");
        } finally { deleteWorkFile(external.file); }
    }

    private JSONObject newProjectIndex(String name) throws JSONException {
        return new JSONObject().put("schemaVersion", 1).put("format", "fieldnote-project")
                .put("id", UUID.randomUUID().toString()).put("name", name)
                .put("createdAt", iso(System.currentTimeMillis())).put("revision", 0)
                .put("timestampConvention", "ISO 8601 UTC; capture timezone and UTC offset are stored per media item when available.")
                .put("entries", new JSONArray());
    }

    /** Creates a historical ZIP fixture through the debug-only test provider. */
    public Uri createProject(Uri parentTree, String name) throws IOException {
        synchronized (LOCK) {
            try {
                String clean = folderName(name);
                JSONObject index = newProjectIndex(clean);
                Uri archive = createArchive(parentTree, clean, index, path -> {
                    throw new IOException("An empty project has no media members.");
                }, "create");
                rememberProject(archive);
                setCurrentProject(archive);
                synchronized (PREF_LOCK) { setPreferenceUri(LAST_CREATED_PROJECT, archive); }
                return archive;
            } catch (JSONException failure) { throw problem("Could not create the project ZIP", failure); }
        }
    }

    /** Performs provider I/O; callers should keep it off the UI thread. */
    public boolean isArchive(Uri projectUri) throws IOException {
        synchronized (LOCK) { return !document(documentReference(projectUri)).isDirectory(); }
    }

    /** Exercises the historical migration with fixtures from the debug-only test provider. */
    public Uri importLegacyProject(Uri legacyProject, Uri destinationParentTree) throws IOException {
        synchronized (LOCK) {
            requireArchiveFixture(destinationParentTree);
            if (isArchive(legacyProject)) throw new IOException("This project is already a ZIP.");
            JSONObject index = readLegacyProject(legacyProject);
            try {
                String name = folderName(index.getString("name"));
                Uri parent = directoryUri(destinationParentTree);
                String archiveName = zipName(name);
                Document existing = children(parent).get(archiveName);
                Uri archive;
                if (existing != null) {
                    if (existing.isDirectory()) throw new IOException("The destination already contains a folder named " + archiveName + ".");
                    JSONObject converted = readProject(existing.uri);
                    if (!preservesLegacy(index, converted)) throw new IOException("A different project ZIP already uses this name. Choose a different destination folder.");
                    archive = existing.uri;
                } else {
                    archive = createArchive(parent, name, index,
                            path -> openInput(legacyMediaUri(legacyProject, path)), "import");
                }
                synchronized (PREF_LOCK) {
                    JSONObject routes = new JSONObject(preferences.getString("legacy-archive-routes", "{}"));
                    routes.put(legacyProject.toString(), archive.toString());
                    JSONArray bookmarks = new JSONArray();
                    Set<String> seen = new HashSet<>();
                    for (Uri saved : projects()) {
                        Uri replacement = saved.equals(legacyProject) ? archive : saved;
                        if (seen.add(replacement.toString())) bookmarks.put(replacement.toString());
                    }
                    if (seen.add(archive.toString())) bookmarks.put(archive.toString());
                    // Only bookmarks move. The legacy folder remains an untouched backup,
                    // and its route still lets finalized beta.1 journals reach this ZIP.
                    preferences.edit().putString("legacy-archive-routes", routes.toString())
                            .putString("projects", bookmarks.toString())
                            .putString("current-project", archive.toString()).apply();
                }
                return archive;
            } catch (JSONException failure) { throw problem("Could not convert the legacy project to ZIP", failure); }
        }
    }

    /** Only the Activity's read-only view may be reused. Editors always get a new index. */
    static final class VerifiedView {
        final JSONObject index;
        private final Uri project;
        private final String digest;

        private VerifiedView(Uri project, WorkingProjectFiles.IndexCopy verified) throws IOException {
            this.project = project;
            index = verified.index;
            digest = digestBytes(verified.bytes);
        }

        boolean matches(byte[] bytes) throws IOException {
            return digest.equals(digestBytes(bytes));
        }
    }

    VerifiedView refreshWorkingView(Uri project, VerifiedView displayed) throws IOException {
        synchronized (LOCK) {
            if (!isWorkingProject(project)) throw new IOException("Open an editable project in Fieldnote first.");
            if (displayed != null && !project.equals(displayed.project)) displayed = null;
            WorkingProjectFiles.IndexCopy verified = readWorkingIndex(project, displayed, null);
            return displayed != null && verified.index == displayed.index ? displayed : new VerifiedView(project, verified);
        }
    }

    private WorkingProjectFiles.IndexCopy readWorkingIndex(Uri project, VerifiedView displayed, String importedId) throws IOException {
        try {
            WorkingProjectFiles.IndexCopy verified = workingFiles.readCopy(project, displayed);
            verifyImportedProject(importedId, verified.index);
            rememberWorkingIndex(project, verified.index);
            cacheVerifiedProject(project, verified.bytes);
            return verified;
        } catch (JSONException failure) { throw problem("The editable project contains an invalid index", failure); }
    }

    public JSONObject readProject(Uri projectUri) throws IOException {
        synchronized (LOCK) {
            if (isWorkingProject(projectUri)) return readWorkingIndex(projectUri, null, null).index;
            if (!isArchive(projectUri)) return readLegacyProject(projectUri);
            ProjectArchive.Verified archive = readArchive(projectUri, true);
            try {
                validateIndex(archive.index);
                return copy(archive.index);
            } catch (JSONException failure) { throw problem("The ZIP contains an invalid project index", failure); }
            finally { deleteWorkFile(archive.file); }
        }
    }

    private JSONObject readLegacyProject(Uri projectUri) throws IOException {
        synchronized (LOCK) {
            try {
                Uri directory = directoryUri(projectUri);
                Map<String, Document> files = children(directory);
                JSONObject best = null;
                IOException invalid = null;
                // At equal revision prefer the normal index over recovery copies.
                for (String name : new String[] {INDEX, PENDING_INDEX, BACKUP}) {
                    Document document = files.get(name);
                    if (document == null || document.isDirectory()) continue;
                    try {
                        JSONObject candidate = readJson(document.uri);
                        validateIndex(candidate);
                        if (best == null || candidate.optLong("revision", 0) > best.optLong("revision", 0)) {
                            best = candidate;
                        }
                    } catch (ProjectJson.UnsupportedDocumentException unsupported) {
                        // Unsupported complexity is not corruption: selecting an older
                        // index could silently omit this candidate's data during migration.
                        throw unsupported;
                    } catch (IOException | JSONException | RuntimeException failure) {
                        invalid = problem("The project index is unreadable", failure);
                    }
                }
                if (best == null) {
                    if (invalid != null) throw invalid;
                    throw new IOException("This folder has no Fieldnote index.json. Select the complete project folder.");
                }
                return best;
            } catch (RuntimeException failure) {
                throw problem("Cannot access this project. Its folder may have moved or its permission may need to be renewed", failure);
            }
        }
    }

    public List<Uri> projects() {
        synchronized (PREF_LOCK) {
            List<Uri> result = new ArrayList<>();
            try {
                JSONArray saved = new JSONArray(preferences.getString("projects", "[]"));
                for (int i = 0; i < saved.length(); i++) {
                    String value = saved.optString(i, "");
                    if (!value.isEmpty()) result.add(Uri.parse(value));
                }
            } catch (JSONException ignored) {
                // A damaged bookmark list cannot damage project folders or their indexes.
            }
            return result;
        }
    }

    public void rememberProject(Uri projectUri) {
        synchronized (PREF_LOCK) {
            if (projectUri == null) return;
            List<Uri> saved = projects();
            if (!saved.contains(projectUri)) saved.add(projectUri);
            JSONArray array = new JSONArray();
            for (Uri uri : saved) array.put(uri.toString());
            preferences.edit().putString("projects", array.toString()).apply();
        }
    }

    public Uri currentProject() {
        synchronized (PREF_LOCK) { return preferenceUri("current-project"); }
    }

    /**
     * Quick capture targets the last successful creation, independently of selection.
     * A stored URI is returned even while inaccessible. Older installations without
     * this preference require read-only provider I/O, so call this off the UI thread.
     * An empty bookmark list returns null; an indeterminate latest project is an error.
     */
    public Uri lastCreatedProject() throws IOException {
        synchronized (PREF_LOCK) {
            Uri stored = persistedLastCreatedProject();
            if (stored != null) return stored;
        }
        synchronized (LOCK) {
            List<Uri> bookmarked = new ArrayList<>();
            try {
                synchronized (PREF_LOCK) {
                    // Creation may have completed while this fallback waited for I/O.
                    Uri stored = persistedLastCreatedProject();
                    if (stored != null) return stored;
                    try (JsonReader saved = new JsonReader(new StringReader(preferences.getString("projects", "[]")))) {
                        saved.setLenient(false);
                        saved.beginArray();
                        Set<String> seen = new HashSet<>();
                        while (saved.hasNext()) {
                            if (saved.peek() != JsonToken.STRING) throw new IOException("A saved project location is invalid.");
                            String value = saved.nextString();
                            if (value.trim().isEmpty()) throw new IOException("A saved project location is invalid.");
                            if (seen.add(value)) bookmarked.add(Uri.parse(value));
                        }
                        saved.endArray();
                        if (saved.peek() != JsonToken.END_DOCUMENT) throw new IOException("The saved project list has trailing content.");
                    }
                }
                Uri latest = null;
                Instant latestTime = null;
                for (Uri project : bookmarked) {
                    if (preferences.contains(CLOSED + project)) continue;
                    if (preferences.getBoolean(WORKING_FLOW, false) && !isWorkingProject(project)) continue;
                    Instant createdAt = projectCreationTime(project);
                    if (latest == null || createdAt.isAfter(latestTime)
                            || (createdAt.equals(latestTime) && project.toString().compareTo(latest.toString()) < 0)) {
                        latest = project;
                        latestTime = createdAt;
                    }
                }
                return latest;
            } catch (IOException | JSONException | RuntimeException failure) {
                throw problem("The latest created project could not be determined. Restore access to saved projects or create a new project before quick capture", failure);
            }
        }
    }

    /** Caller holds PREF_LOCK. An unusable stored value must not enable fallback. */
    private Uri persistedLastCreatedProject() throws IOException {
        try {
            if (!preferences.contains(LAST_CREATED_PROJECT)) return null;
            Uri stored = preferenceUri(LAST_CREATED_PROJECT);
            if (stored == null) throw new IOException("The last created project location is missing.");
            return stored;
        } catch (RuntimeException failure) {
            throw problem("The last created project location could not be read", failure);
        }
    }

    /** Caller holds LOCK. Discovery must never repair or rewrite a bookmarked project. */
    private Instant projectCreationTime(Uri project) throws IOException, JSONException {
        if (isWorkingProject(project)) return Instant.parse(workingFiles.read(project).getString("createdAt"));
        if (!isArchive(project)) return Instant.parse(readLegacyProject(project).getString("createdAt"));
        ProjectArchive.Verified archive = readArchive(project, false);
        try { return Instant.parse(archive.index.getString("createdAt")); }
        finally { deleteWorkFile(archive.file); }
    }

    public void setCurrentProject(Uri projectUri) {
        synchronized (PREF_LOCK) {
            if (projectUri == null) {
                setPreferenceUri("current-project", null);
                return;
            }
            Uri closed = preferenceUri(CLOSED + projectUri);
            if (closed != null && !projectUri.equals(closed)) return;
            rememberProject(projectUri);
            preferences.edit().remove(CLOSED + projectUri).putString("current-project", projectUri.toString()).apply();
        }
    }

    public Uri defaultFolder() {
        synchronized (PREF_LOCK) { return preferenceUri("default-folder"); }
    }

    public void setDefaultFolder(Uri folderUri) {
        synchronized (PREF_LOCK) { setPreferenceUri("default-folder", folderUri); }
    }

    /** One folder listing per group of controls opened together. Later loads see provider changes. */
    final class MediaBatch {
        private final Uri project;
        private Map<String, Document> originals;
        private IOException listingFailure;

        MediaBatch(Uri project) { this.project = project; }

        Uri resolve(String path) throws IOException {
            synchronized (LOCK) {
                if (!isWorkingProject(project)) return mediaUri(project, path);
                String filename = mediaFilename(path);
                if (listingFailure != null) throw listingFailure;
                if (originals == null) {
                    try { originals = workingFiles.mediaFiles(project); }
                    catch (IOException failure) { listingFailure = failure; throw failure; }
                }
                return WorkingProjectFiles.originalUri(originals, filename);
            }
        }
    }

    public Uri mediaUri(Uri projectUri, String relativePath) throws IOException {
        synchronized (LOCK) {
            if (isWorkingProject(projectUri)) return workingFiles.mediaUri(projectUri, relativePath);
            if (!isArchive(projectUri)) return legacyMediaUri(projectUri, relativePath);
            String filename = mediaFilename(relativePath);
            ProjectArchive.Verified archive = readArchive(projectUri, true);
            try (ZipFile zip = new ZipFile(archive.file)) {
                JSONObject media = findMediaByPath(archive.index, relativePath);
                if (media == null) throw new IOException("This original is not in the project index.");
                File directory = ArchiveMediaProvider.cacheDirectory(appContext);
                if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Playback cache is unavailable.");
                String cacheName = media.getString("sha256").toLowerCase(Locale.US) + extension(media.getString("kind"));
                File cached = new File(directory, cacheName);
                Digest expected = new Digest(media.getLong("bytes"), media.getString("sha256").toLowerCase(Locale.US));
                boolean matches = cached.isFile() && expected.equals(digest(new FileInputStream(cached)));
                if (!matches) {
                    File partial = new File(directory, cacheName + ".partial");
                    try {
                        try (InputStream input = zip.getInputStream(zip.getEntry(relativePath)); OutputStream output = new FileOutputStream(partial)) {
                            transferBounded(input, output, MAX_ARCHIVE_BYTES);
                        }
                        if (!expected.equals(digest(new FileInputStream(partial)))) throw new IOException("The extracted original failed its checksum.");
                        if (!partial.renameTo(cached)) throw new IOException("Could not finalize the playback cache file.");
                    } finally {
                        deleteCacheFile(partial);
                    }
                }
                return ArchiveMediaProvider.uriForFile(appContext, cached, filename);
            } catch (JSONException failure) { throw problem("The original's metadata is invalid", failure); }
            finally { deleteWorkFile(archive.file); }
        }
    }

    private Uri legacyMediaUri(Uri projectUri, String relativePath) throws IOException {
        synchronized (LOCK) {
            String filename = mediaFilename(relativePath);
            Document mediaDirectory = children(directoryUri(projectUri)).get("media");
            if (mediaDirectory == null || !mediaDirectory.isDirectory()) {
                throw new IOException("The project's media folder is missing.");
            }
            Document file = children(mediaDirectory.uri).get(filename);
            if (file == null || file.isDirectory()) throw new IOException("The original media file is missing: " + filename);
            return file.uri;
        }
    }

    public File newPendingFile(String kind) throws IOException {
        synchronized (CAPTURE_LOCK) {
            String extension = extension(kind);
            ensurePendingDirectory();
            File file = new File(pendingDirectory, "capture-" + UUID.randomUUID() + extension);
            if (!file.createNewFile()) throw new IOException("Could not reserve a recording file.");
            return file;
        }
    }

    enum WatchPending { NONE, ORIGINAL, JOURNAL_ONLY }

    WatchPending watchPending(UUID clipId) {
        synchronized (CAPTURE_LOCK) {
            File pending = watchRecordingFile(clipId);
            if (!Files.notExists(pending.toPath())) return WatchPending.ORIGINAL;
            return hasCaptureJournal(pending) ? WatchPending.JOURNAL_ONLY : WatchPending.NONE;
        }
    }

    /** Returns a previous original for verification outside the capture lock, or adopts the new one. */
    FileInputStream prepareWatchRecording(UUID clipId, File received, boolean accepted) throws IOException {
        synchronized (CAPTURE_LOCK) {
            File pending = watchRecordingFile(clipId);
            if (!Files.notExists(pending.toPath())) return new FileInputStream(pending);
            // Publication can complete while a previously accepted clip is being retransmitted.
            if (accepted && !hasCaptureJournal(pending)) return null;
            if (received == null) throw new IOException("The pending watch original is missing. Send this recording again.");
            ensurePendingDirectory();
            Files.move(received.toPath(), pending.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return null;
        }
    }

    /** A durable receipt owns this original until the project publisher clears it. */
    void publishWatchRecording(Uri project, String projectId, UUID clipId, long startedAt, long endedAt,
                               JSONObject metadata, Digest received) throws IOException {
        synchronized (CAPTURE_LOCK) {
            File pending = watchRecordingFile(clipId);
            if (pending.isFile()) {
                stageCapture(project, "watch-" + clipId, "audio", pending, startedAt, endedAt, metadata, "complete", received, projectId);
            } else if (hasCaptureJournal(pending)) {
                throw new IOException("The watch recording is still waiting for its original.");
            }
        }
    }

    private File watchRecordingFile(UUID clipId) {
        return new File(pendingDirectory, "capture-watch-" + clipId + ".m4a");
    }

    private boolean hasCaptureJournal(File original) {
        return hasJournal(journalFile(original));
    }

    private static boolean hasJournal(File journal) {
        return !Files.notExists(journal.toPath()) || !Files.notExists(new File(journal.getPath() + ".bak").toPath());
    }

    Uri beginWatchTransfer(Uri project, boolean newReceipt) throws IOException {
        synchronized (CAPTURE_LOCK) {
            Uri archived = preferenceUri(CLOSED + project);
            if (archived != null && !archived.equals(project)) {
                Uri reopened = preferenceUri(EDITABLE_COPY + archived);
                if (!isWorkingProject(reopened)) throw new IOException("Import the finished project on the phone before retrying this recording.");
                project = reopened;
            }
            requireOpenForCapture(project);
            if (newReceipt && !isWorkingProject(project)) throw new IOException("Open an editable project in Fieldnote before sending audio.");
            if (!isWorkingProject(project)) {
                try { requireOpenForCapture(routedCaptureProject(project, legacyArchiveRoutes())); }
                catch (JSONException failure) { throw problem("The watch recording destination could not be checked", failure); }
            }
            receivingWatchProject = project;
            return project;
        }
    }

    void endWatchTransfer() {
        synchronized (CAPTURE_LOCK) { receivingWatchProject = null; }
    }

    /** Caller holds CAPTURE_LOCK. Older receipts can still name the pre-import location. */
    private boolean isReceivingWatchFor(Uri project) throws IOException {
        if (project.equals(receivingWatchProject)) return true;
        if (receivingWatchProject == null || isWorkingProject(receivingWatchProject)) return false;
        try { return project.equals(routedCaptureProject(receivingWatchProject, legacyArchiveRoutes())); }
        catch (JSONException failure) { throw problem("The watch recording destination could not be checked", failure); }
    }

    private void requireOpenForCapture(Uri project) throws IOException {
        if (project != null && (project.equals(finishingProject) || preferences.contains(CLOSED + project))) {
            throw new IOException("This project has been closed or is finishing. Open an editable project before recording.");
        }
    }

    /** Caller holds CAPTURE_LOCK to serialize the check with new recordings. */
    private void requireNoCaptureFor(Uri project, boolean includePending) throws IOException {
        JSONObject routes = null;
        for (File journal : journalFiles()) {
            JSONObject record;
            try { record = readLocalJson(journal); }
            catch (JSONException failure) { throw problem("A pending recording could not be checked", failure); }
            if ((!includePending || !record.optBoolean("finalized"))
                    && !ACTIVE_CAPTURES.contains(record.optString("file"))) continue;
            String source = record.optString("projectUri");
            boolean matches = project.toString().equals(source);
            if (!matches && includePending && !source.isEmpty()) {
                if (routes == null) {
                    try { routes = legacyArchiveRoutes(); }
                    catch (JSONException failure) { throw problem("Pending recording destinations could not be checked", failure); }
                }
                matches = project.equals(routedCaptureProject(Uri.parse(source), routes));
            }
            if (matches) {
                try {
                    if (needsCaptureConfirmation(record))
                        throw new IOException("Review unsaved captures in Project storage before finishing this project.");
                } catch (JSONException invalid) {
                    throw problem("Pending recording destinations could not be checked", invalid);
                }
                throw new IOException("Wait for this project's recordings and pending saves to finish first.");
            }
        }
    }

    public void beginCapture(Uri project, String entryId, String kind, File file,
                             long startedAt, JSONObject metadata) throws IOException {
        beginCapture(project, entryId, kind, file, startedAt, metadata, knownProjectId(project));
    }

    void beginCapture(Uri project, String entryId, String kind, File file,
                      long startedAt, JSONObject metadata, String projectId) throws IOException {
        synchronized (CAPTURE_LOCK) {
            requireOpenForCapture(project);
            validateCapture(project, entryId, kind, file, startedAt, startedAt);
            try {
                JSONObject record = journal(project, entryId, kind, file, startedAt, startedAt, metadata, "recording", false);
                if (projectId != null) record.put("projectId", projectId);
                writeJournal(file, mergeCaptureJournal(file, record, null));
                ACTIVE_CAPTURES.add(file.getName());
            } catch (JSONException failure) {
                throw problem("Could not journal the recording before capture", failure);
            }
        }
    }

    /** The stable ID used by a pending original and its eventual indexed media item. */
    public static String captureIdFor(File file) {
        if (file == null) throw new IllegalArgumentException("A pending capture file is required.");
        return captureId(file);
    }

    /**
     * Journals a marker without opening the project. RecordingService supplies the
     * immutable monotonic offset and wall-clock time from the user's marker action.
     */
    public JSONObject addPendingAudioMarker(File file, String markerId, long offsetMs,
                                            String label, long markedAt) throws IOException {
        synchronized (CAPTURE_LOCK) {
            validatePendingFile(file);
            try {
                JSONObject record = readLocalJson(journalFile(file));
                validateAudioJournal(file, record);
                JSONObject marker = EntryAnnotations.marker(captureId(file), markerId, offsetMs, label, markedAt);
                JSONArray markers = record.has("markers") ? record.getJSONArray("markers") : new JSONArray();
                EntryAnnotations.validateMarkerArray(markers, captureId(file), -1);
                JSONObject existing = findMarker(markers, markerId);
                if (existing != null) {
                    requireSameMarkerIntent(existing, marker);
                    return copy(existing);
                }
                if (record.optBoolean("finalized", false)) throw new IOException("This recording has already finished; add the marker from audio playback.");
                markers.put(marker);
                EntryAnnotations.validateMarkerArray(markers, captureId(file), -1);
                record.put("markers", sortedMarkers(markers));
                writeJournal(file, record);
                return copy(marker);
            } catch (JSONException | RuntimeException failure) {
                throw problem("The audio marker could not be preserved in the recording journal", failure);
            }
        }
    }

    public JSONArray pendingAudioMarkers(File file) throws IOException {
        synchronized (CAPTURE_LOCK) {
            validatePendingFile(file);
            try {
                JSONObject record = readLocalJson(journalFile(file));
                validateAudioJournal(file, record);
                JSONArray markers = record.has("markers") ? record.getJSONArray("markers") : new JSONArray();
                EntryAnnotations.validateMarkerArray(markers, captureId(file), -1);
                return new JSONArray(sortedMarkers(markers).toString());
            } catch (JSONException | RuntimeException failure) {
                throw problem("The recording's audio markers could not be read", failure);
            }
        }
    }

    private void validateAudioJournal(File file, JSONObject record) throws IOException, JSONException {
        if (!"audio".equals(record.getString("kind")) || !captureId(file).equals(record.getString("captureId"))
                || !file.getName().equals(record.getString("file"))) {
            throw new IOException("This pending journal does not belong to the audio recording.");
        }
    }

    record OlderCapture(Uri project, String projectId, String fileName, String kind, long startedAtMs,
                        String journalSha256, Digest original, boolean alreadySaved) {}

    record CaptureReview(List<InterruptedAudio> clips, List<InterruptedCamera> cameras,
                         List<OlderCapture> older, int unavailable) {}

    CaptureReview reviewUnsavedCaptures(Uri project, String projectId) throws IOException {
        JSONObject index = requireRecoveryProject(project, projectId);
        File[] paths;
        synchronized (CAPTURE_LOCK) { paths = journalFiles(); }
        List<InterruptedAudio> clips = new ArrayList<>();
        List<InterruptedCamera> cameras = new ArrayList<>();
        List<OlderCapture> older = new ArrayList<>();
        int unavailable = 0;
        for (File path : paths) {
            checkInterrupted();
            try {
                JSONObject journal;
                synchronized (CAPTURE_LOCK) {
                    journal = readCaptureJournalFile(path);
                    if (ACTIVE_CAPTURES.contains(journal.getString("file"))) continue;
                }
                File file = new File(pendingDirectory, journal.getString("file"));
                if (reviewableOlderCapture(journal, project, projectId)) {
                    long start = journal.getLong("startedAtMs");
                    String kind = journal.getString("kind");
                    validateCapture(project, journal.getString("entryId"), kind, file, start, journal.getLong("endedAtMs"));
                    if (journal.getInt("schemaVersion") != 1)
                        throw new IOException("The older capture could not be verified.");
                    JSONObject summary = pendingMediaSummary(journal, file);
                    EntryAnnotations.validateMarkers(summary);
                    boolean saved = Files.notExists(file.toPath());
                    Digest original = saved ? verifiedPublishedOriginal(project, index, summary)
                            : digest(new FileInputStream(file));
                    if (!saved) verifyOlderDuplicate(index, summary, original);
                    if (original.bytes == 0) throw new IOException("The original is empty.");
                    verifyReceivedOriginal(journal, original);
                    WatchRecordingImporter.verifyOlderReceipt(appContext, journal, projectId, original);
                    older.add(new OlderCapture(project, projectId, file.getName(), kind, start, indexDigest(journal), original, saved));
                } else if (isInterruptedAudio(journal, project, projectId)) {
                    clips.add(InterruptedAudio.inspect(file, journal));
                } else if (isInterruptedCamera(journal, project, projectId)
                        && findMedia(index, journal.getString("captureId"), null) == null) {
                    cameras.add(InterruptedCamera.inspect(file, journal));
                }
            } catch (InterruptedIOException stopped) {
                throw stopped;
            } catch (IOException | JSONException invalid) {
                unavailable++;
            }
        }
        clips.sort((a, b) -> Long.compare(b.startedAtMs(), a.startedAtMs()));
        cameras.sort((a, b) -> Long.compare(b.startedAtMs(), a.startedAtMs()));
        older.sort((a, b) -> Long.compare(b.startedAtMs(), a.startedAtMs()));
        return new CaptureReview(clips, cameras, older, unavailable);
    }

    private boolean reviewableOlderCapture(JSONObject journal, Uri project, String projectId) throws JSONException {
        if (!Boolean.TRUE.equals(journal.opt("finalized")) || journal.has("projectId")) return false;
        Uri source = Uri.parse(journal.getString("projectUri"));
        if (isWorkingProject(source)) return source.equals(project);
        CaptureRoute route = captureRoute(source, legacyArchiveRoutes());
        return project.equals(route.project()) && needsCaptureConfirmation(journal, route)
                && (route.importedId() == null || projectId.equals(route.importedId()));
    }

    private static Digest checkedOlderMetadata(JSONObject media, JSONObject summary) throws IOException, JSONException {
        for (String field : new String[]{"kind", "path", "startedAt", "endedAt", "status", "metadata", "markers"}) {
            if (!summary.optString(field).equals(media.optString(field)))
                throw new IOException("The saved capture no longer matches the older recording.");
        }
        return new Digest(media.getLong("bytes"), media.getString("sha256").toLowerCase(Locale.US));
    }

    private void verifyOlderDuplicate(JSONObject index, JSONObject summary, Digest original) throws IOException, JSONException {
        JSONObject media = findMedia(index, summary.getString("id"), summary.getString("entryId"));
        if (media != null && !original.equals(checkedOlderMetadata(media, summary)))
            throw new IOException("The older capture differs from the indexed copy. Both originals were retained.");
    }

    private Digest verifiedPublishedOriginal(Uri project, JSONObject index, JSONObject summary)
            throws IOException, JSONException {
        JSONObject media = findMedia(index, summary.getString("id"), summary.getString("entryId"));
        if (media == null) throw new IOException("The original is missing.");
        Digest expected = checkedOlderMetadata(media, summary);
        Uri source = workingFiles.mediaUri(project, media.getString("path"));
        if (!expected.equals(digest(openInput(source), expected.bytes)))
            throw new IOException("The saved original failed its checksum.");
        return expected;
    }

    void confirmOlderCapture(OlderCapture reviewed) throws IOException {
        File file = new File(pendingDirectory, reviewed.fileName());
        validatePendingFile(file);
        try {
            JSONObject snapshot = readCaptureJournalFile(journalFile(file));
            if (!reviewed.journalSha256().equals(indexDigest(snapshot)))
                throw new IOException("This capture changed. Review it again before saving.");
            String verifiedIndex = null;
            Digest actual;
            if (reviewed.alreadySaved()) {
                JSONObject index = requireRecoveryProject(reviewed.project(), reviewed.projectId());
                actual = verifiedPublishedOriginal(reviewed.project(), index, pendingMediaSummary(snapshot, file));
                verifiedIndex = indexDigest(index);
            } else actual = digest(new FileInputStream(file), reviewed.original().bytes);
            if (!reviewed.original().equals(actual))
                throw new IOException("The original changed. Review it again before saving.");
            WatchRecordingImporter.verifyOlderReceipt(appContext, snapshot, reviewed.projectId(), actual);
            synchronized (LOCK) {
                JSONObject current = requireRecoveryProject(reviewed.project(), reviewed.projectId());
                if (verifiedIndex != null && !verifiedIndex.equals(indexDigest(current)))
                    throw new IOException("The project changed. Review this capture again.");
                if (!reviewed.alreadySaved()) verifyOlderDuplicate(current, pendingMediaSummary(snapshot, file), actual);
                synchronized (CAPTURE_LOCK) {
                    JSONObject journal = readCaptureJournalFile(journalFile(file));
                    if (ACTIVE_CAPTURES.contains(file.getName()) || !reviewableOlderCapture(journal, reviewed.project(), reviewed.projectId())
                            || !indexDigest(journal).equals(reviewed.journalSha256()))
                        throw new IOException("This capture changed. Review it again before saving.");
                    if (reviewed.alreadySaved()) {
                        if (!Files.notExists(file.toPath())) throw new IOException("The original reappeared. Review it again.");
                        new AtomicFile(journalFile(file)).delete();
                        if (hasCaptureJournal(file)) throw new IOException("The verified save is still marked as pending.");
                    } else {
                        journal.put("projectId", reviewed.projectId()).put("confirmedOlderCapture", true)
                                .put("receivedBytes", actual.bytes).put("receivedSha256", actual.hex);
                        writeJournal(file, journal);
                    }
                }
            }
        } catch (JSONException invalid) {
            throw problem("The older capture could not be verified", invalid);
        }
        scheduleCapture(!reviewed.alreadySaved());
    }

    private JSONObject requireRecoveryProject(Uri project, String projectId) throws IOException {
        synchronized (LOCK) {
            try {
                if (!isWorkingProject(project) || projectId == null || projectId.isEmpty() || !project.equals(currentProject()))
                    throw new IOException("Reopen the original project to review unsaved captures.");
                JSONObject index = workingFiles.read(project);
                if (!projectId.equals(index.optString("id")))
                    throw new IOException("This folder contains another project. Reopen the original project.");
                synchronized (CAPTURE_LOCK) { requireOpenForCapture(project); }
                return index;
            } catch (JSONException invalid) {
                throw problem("The project index could not be verified", invalid);
            }
        }
    }

    private boolean isInterruptedAudio(JSONObject journal, Uri project, String projectId) throws IOException, JSONException {
        String name = journal.getString("file");
        if (!"audio".equals(journal.getString("kind")) || name.startsWith("capture-watch-")
                || !project.toString().equals(journal.optString("projectUri"))
                || !projectId.equals(journal.optString("projectId"))
                || !Boolean.FALSE.equals(journal.opt("finalized"))
                || !"recording".equals(journal.optString("status"))) return false;
        File file = new File(pendingDirectory, name);
        long start = journal.getLong("startedAtMs");
        validateCapture(project, journal.getString("entryId"), "audio", file, start, start);
        validateAudioJournal(file, journal);
        if (journal.getInt("schemaVersion") != 1 || journal.get("endedAtMs") != JSONObject.NULL
                || !"recording".equals(journal.getJSONObject("metadata").optString("capturePhase")))
            throw new IOException("The audio journal has no confirmed recording start.");
        return true;
    }

    private boolean isInterruptedCamera(JSONObject journal, Uri project, String projectId) throws IOException, JSONException {
        String kind = journal.getString("kind");
        if (!("photo".equals(kind) || "video".equals(kind)) || !Boolean.FALSE.equals(journal.opt("finalized"))
                || !"recording".equals(journal.optString("status"))
                || !project.toString().equals(journal.optString("projectUri"))
                || !projectId.equals(journal.optString("projectId"))) return false;
        File file = new File(pendingDirectory, journal.getString("file"));
        long start = journal.getLong("startedAtMs");
        validateCapture(project, journal.getString("entryId"), kind, file, start, start);
        return journal.getInt("schemaVersion") == 1 && journal.get("endedAtMs") == JSONObject.NULL
                && "capture_request_wall_clock".equals(journal.getJSONObject("metadata").optString("timeSource"));
    }

    void recoverInterruptedCamera(InterruptedCamera reviewed) throws IOException {
        File file = new File(pendingDirectory, reviewed.fileName());
        validatePendingFile(file);
        if (!reviewed.original().equals(digest(new FileInputStream(file), reviewed.original().bytes)))
            throw new IOException("The camera original changed. Review it again before recovering.");
        synchronized (LOCK) {
            JSONObject index = requireRecoveryProject(reviewed.project(), reviewed.projectId());
            synchronized (CAPTURE_LOCK) {
                try {
                    JSONObject journal = readCaptureJournalFile(journalFile(file));
                    if (ACTIVE_CAPTURES.contains(file.getName()) || !isInterruptedCamera(journal, reviewed.project(), reviewed.projectId())
                            || !indexDigest(journal).equals(reviewed.journalSha256())
                            || findMedia(index, journal.getString("captureId"), null) != null)
                        throw new IOException("This capture changed. Review it again before recovering.");
                    stageCapture(reviewed.project(), journal.getString("entryId"), reviewed.kind(), file, reviewed.startedAtMs(),
                            Math.addExact(reviewed.startedAtMs(), reviewed.durationMs()), reviewed.recoveredMetadata(journal),
                            "interrupted", reviewed.original(), reviewed.projectId());
                } catch (JSONException failure) {
                    throw problem("The interrupted camera journal could not be verified", failure);
                }
            }
        }
    }

    void recoverInterruptedAudio(InterruptedAudio reviewed) throws IOException {
        File file = new File(pendingDirectory, reviewed.captureId() + ".m4a");
        validatePendingFile(file);
        if (!reviewed.original().equals(digest(new FileInputStream(file), reviewed.original().bytes)))
            throw new IOException("The audio original changed. Review it again before recovering.");
        synchronized (LOCK) {
            requireRecoveryProject(reviewed.project(), reviewed.projectId());
            synchronized (CAPTURE_LOCK) {
                try {
                    JSONObject journal = readCaptureJournalFile(journalFile(file));
                    if (ACTIVE_CAPTURES.contains(file.getName()) || !isInterruptedAudio(journal, reviewed.project(), reviewed.projectId())
                            || !indexDigest(journal).equals(reviewed.journalSha256()))
                        throw new IOException("This recording changed. Review it again before recovering.");
                    stageCapture(reviewed.project(), journal.getString("entryId"), "audio", file, reviewed.startedAtMs(),
                            Math.addExact(reviewed.startedAtMs(), reviewed.durationMs()), reviewed.recoveredMetadata(journal),
                            "interrupted", reviewed.original(), reviewed.projectId());
                } catch (JSONException failure) {
                    throw problem("The interrupted recording journal could not be verified", failure);
                }
            }
        }
    }

    /**
     * Durably finalizes a local original without touching the project provider or waiting
     * for ZIP publication. On success the publisher owns the retained original/journal.
     * The returned summary is explicitly pending; its checksum is computed when published.
     */
    public JSONObject stageCapture(Uri project, String entryId, String kind, File file,
                                   long startedAt, long endedAt, JSONObject metadata,
                                   String status) throws IOException {
        return stageCapture(project, entryId, kind, file, startedAt, endedAt, metadata, status, null, null);
    }

    private JSONObject stageCapture(Uri project, String entryId, String kind, File file,
                                    long startedAt, long endedAt, JSONObject metadata,
                                    String status, Digest received, String receivedProjectId) throws IOException {
        JSONObject summary;
        boolean newlyStaged;
        synchronized (CAPTURE_LOCK) {
            requireOpenForCapture(project);
            validateCapture(project, entryId, kind, file, startedAt, endedAt);
            if (!file.isFile() || file.length() == 0) throw new IOException("The finalized capture is empty or missing. It was not queued.");
            try {
                JSONObject next = journal(project, entryId, kind, file, startedAt, endedAt,
                        metadata, status == null ? "complete" : status, true);
                if (received != null) next.put("projectId", receivedProjectId);
                JSONObject record = mergeCaptureJournal(file, next, received);
                if (received != null) {
                    if (receivedProjectId != null && !receivedProjectId.equals(record.getString("projectId"))) {
                        throw new IOException("The pending recording belongs to a different project.");
                    }
                    verifyReceivedOriginal(record, received);
                    if (file.length() != received.bytes) throw new IOException("The verified recording changed before staging.");
                    record.put("receivedBytes", received.bytes).put("receivedSha256", received.hex);
                }
                summary = pendingMediaSummary(record, file);
                EntryAnnotations.validateMarkers(summary);
                newlyStaged = !record.has("stagedAt");
                // The encoder is already closed. Sync its bytes without copying, hashing,
                // truncating, or holding the archive publication monitor.
                try (FileOutputStream original = new FileOutputStream(file, true)) { original.getFD().sync(); }
                if (newlyStaged) record.put("stagedAt", iso(System.currentTimeMillis()));
                writeJournal(file, record);
                ACTIVE_CAPTURES.remove(file.getName());
                lastError = "";
            } catch (JSONException | RuntimeException failure) {
                throw problem("The finalized capture could not be preserved in local pending storage", failure);
            }
        }
        scheduleCapture(newlyStaged);
        return summary;
    }

    private void scheduleCapture(boolean newlyStaged) {
        // Scheduling cannot undo local durability or turn a successful capture into a
        // recorder failure. Startup/manual retry also discovers these finalized journals.
        try {
            if (newlyStaged) ProjectPublisher.captureStaged(appContext);
            else ProjectPublisher.kick(appContext);
        }
        catch (RuntimeException failure) { lastError = "Capture saved locally; background saving could not start. Retry pending saves."; }
    }

    /** Local pending notes for a UI overlay. No provider access, hashing, or archive LOCK. */
    public JSONArray pendingEntries(Uri project) throws IOException {
        return pendingSnapshot(project).entries();
    }

    record PendingSnapshot(Uri project, String projectId, JSONArray entries, boolean needsConfirmation) {
        boolean matches(Uri target, JSONObject index) {
            return project != null && project.equals(target)
                    && (index == null || index.optString("id").equals(projectId));
        }
    }

    PendingSnapshot pendingSnapshot(Uri project) throws IOException {
        synchronized (CAPTURE_LOCK) {
            JSONArray result = new JSONArray();
            if (project == null) return new PendingSnapshot(null, null, result, false);
            boolean needsConfirmation = false;
            String projectId = knownProjectId(project);
            Map<String, JSONObject> entries = new LinkedHashMap<>();
            try {
                JSONObject routes = legacyArchiveRoutes();
                for (File path : journalFiles()) {
                    try {
                        JSONObject record = readCaptureJournalFile(path);
                        if (!record.optBoolean("finalized", false)) continue;
                        Uri source = Uri.parse(record.getString("projectUri"));
                        CaptureRoute route = captureRoute(source, routes);
                        Uri target = route.project();
                        if (!project.equals(target) && !routes.optString(project.toString(), project.toString()).equals(target.toString())) continue;
                        String owner = route.owner(record);
                        if (projectId != null && owner != null && !projectId.equals(owner)) continue;
                        if (needsCaptureConfirmation(record, route)) {
                            needsConfirmation = true;
                            continue;
                        }
                        File original = new File(pendingDirectory, record.getString("file"));
                        validatePendingFile(original);
                        JSONObject media = pendingMediaSummary(record, original);
                        EntryAnnotations.validateMarkers(media);
                        String id = record.getString("entryId");
                        JSONObject entry = entries.get(id);
                        if (entry == null) {
                            entry = new JSONObject().put("id", id).put("createdAt", media.getString("startedAt"))
                                    .put("media", new JSONArray()).put("_pending", true);
                            entries.put(id, entry);
                        } else if (parseInstant(media.getString("startedAt")) < parseInstant(entry.getString("createdAt"))) {
                            entry.put("createdAt", media.getString("startedAt"));
                        }
                        entry.getJSONArray("media").put(media);
                    } catch (IOException | JSONException | RuntimeException ignored) {
                        // A damaged/incomplete journal remains counted for attention, but
                        // must never be rendered as a valid queued original.
                    }
                }
                for (JSONObject entry : entries.values()) result.put(entry);
                return new PendingSnapshot(project, projectId, result, needsConfirmation);
            } catch (JSONException failure) { throw problem("Pending project notes could not be read", failure); }
        }
    }

    private JSONObject pendingMediaSummary(JSONObject record, File file) throws IOException, JSONException {
        String kind = record.getString("kind");
        String id = captureId(file);
        if (!id.equals(record.getString("captureId")) || !file.getName().equals(record.getString("file"))) {
            throw new IOException("A pending original does not match its capture journal.");
        }
        long start = record.getLong("startedAtMs"), end = record.getLong("endedAtMs");
        if (start < 0 || end < start) throw new IOException("Pending capture times are inconsistent.");
        String filename = kind + "_" + FILE_STAMP.format(Instant.ofEpochMilli(start)) + "_" + id + extension(kind);
        JSONObject media = new JSONObject().put("id", id).put("entryId", record.getString("entryId"))
                .put("kind", kind).put("filename", filename).put("path", "media/" + filename)
                .put("startedAt", iso(start)).put("endedAt", iso(end)).put("durationMs", end - start)
                .put("bytes", file.length()).put("status", record.getString("status"))
                .put("metadata", copy(record.getJSONObject("metadata"))).put("_pending", true);
        if (record.has("markers")) media.put("markers", new JSONArray(sortedMarkers(record.getJSONArray("markers")).toString()));
        return media;
    }

    private static void verifyReceivedOriginal(JSONObject record, Digest actual) throws IOException, JSONException {
        if ((record.has("receivedBytes") || record.has("receivedSha256"))
                && (record.getLong("receivedBytes") != actual.bytes || !record.getString("receivedSha256").equals(actual.hex))) {
            throw new IOException("The pending original differs from the verified recording.");
        }
    }

    /** Optional derived view only. Mutations and fresh reads verify the external project. */
    public JSONObject readCachedProject(Uri project) {
        return readCachedUpdate(project, null, 0);
    }

    private record CachedRevision(File slot, String projectId, long revision) {
        boolean canUpdate(String displayedId, long displayedRevision) {
            return displayedId == null || (projectId.equals(displayedId) && revision > displayedRevision);
        }
    }

    boolean cacheNeedsRefresh(Uri project) {
        return preferences.contains(STALE_CACHE + project);
    }

    JSONObject readCachedUpdate(Uri project, String displayedId, long displayedRevision) {
        if (project == null) return null;
        synchronized (CACHE_LOCK) {
            try {
                if (cacheNeedsRefresh(project)) return null;
                File slot = projectCacheFile(project);
                if (lastCacheRead != null && slot.equals(lastCacheRead.slot())
                        && !lastCacheRead.canUpdate(displayedId, displayedRevision)) return null;
                byte[] bytes = ProjectIndexCache.read(slot);
                JSONObject cached = ProjectJson.parseObject(bytes);
                validateIndex(cached);
                String expectedId = knownProjectId(project);
                if (expectedId != null && !expectedId.equals(cached.getString("id"))) return null;
                if (isWorkingProject(project) && (expectedId == null || !preferences.contains(WORKING_NAME + project)))
                    rememberWorkingIndex(project, cached);
                lastCacheRead = new CachedRevision(slot, cached.getString("id"), cached.optLong("revision"));
                return lastCacheRead.canUpdate(displayedId, displayedRevision) ? cached : null;
            } catch (IOException | JSONException | RuntimeException ignored) { return null; }
        }
    }

    private File projectCacheFile(Uri project) throws IOException {
        return new File(projectCacheDirectory, digestText(project.toString()) + ".json");
    }

    private void cacheVerifiedProject(Uri project, JSONObject index) throws IOException {
        cacheVerifiedProject(project, ProjectJson.encode(index.toString()));
    }

    private void cacheVerifiedProject(Uri project, byte[] bytes) {
        synchronized (CACHE_LOCK) {
            try {
                if (!projectCacheDirectory.isDirectory() && !projectCacheDirectory.mkdirs())
                    throw new IOException("No directory available for the project cache.");
                if (ProjectIndexCache.update(projectCacheFile(project), bytes)) lastCacheRead = null;
                if (cacheNeedsRefresh(project)) preferences.edit().remove(STALE_CACHE + project).apply();
            } catch (IOException | RuntimeException ignored) {
                lastCacheRead = null;
                // Restoring an older notebook can leave a stale cache with a higher revision.
                if (!cacheNeedsRefresh(project)) preferences.edit().putBoolean(STALE_CACHE + project, true).apply();
            }
        }
    }

    /**
     * Commits one finalized original. On failure both its private file and journal stay
     * available for retry. The stable capture ID makes retries safe after partial success.
     */
    public JSONObject saveCapture(Uri project, String entryId, String kind, File file,
                                  long startedAt, long endedAt, JSONObject metadata,
                                  String status) throws IOException {
        synchronized (LOCK) {
            validateCapture(project, entryId, kind, file, startedAt, endedAt);
            ProjectArchive.Verified previousArchive = null;
            File nextFile = null;
            try {
                JSONObject record;
                UUID stagingId;
                synchronized (CAPTURE_LOCK) {
                    requireOpenForCapture(project);
                    record = mergeCaptureJournal(file, journal(project, entryId, kind, file, startedAt, endedAt, metadata,
                            status == null ? "complete" : status, true), null);
                    stagingId = record.has("stagingId") ? UUID.fromString(record.getString("stagingId")) : UUID.randomUUID();
                    record.put("stagingId", stagingId.toString());
                    // Markers accepted before this boundary are retained in the finalized
                    // journal. Active marker writes never wait for archive/provider I/O.
                    writeJournal(file, record);
                }
                CaptureRoute route = captureDestination(project);
                if (needsCaptureConfirmation(record, route))
                    throw new IOException("Review unsaved captures in Project storage to confirm the destination.");
                Uri target = route.project();
                boolean working = isWorkingProject(target);
                JSONObject index;
                WorkingProjectFiles.IndexCopy workingBase = null;
                if (working) {
                    completeWorkingEdit(target);
                    workingBase = workingFiles.readCopy(target);
                    index = workingBase.index;
                }
                else {
                    completePublicationIfPresent(target);
                    previousArchive = readArchive(target, true);
                    index = previousArchive.index;
                }
                String owner = route.owner(record);
                if (owner != null && !owner.equals(index.getString("id"))) {
                    throw new IOException("This folder contains a different project. Restore the original project to save the pending capture.");
                }
                JSONObject existing = findMedia(index, captureId(file), entryId);
                if (existing != null) {
                    if (record.optBoolean("confirmedOlderCapture"))
                        checkedOlderMetadata(existing, pendingMediaSummary(record, file));
                    if (!kind.equals(existing.getString("kind"))
                            || startedAt != parseInstant(existing.getString("startedAt"))
                            || endedAt != parseInstant(existing.getString("endedAt"))) {
                        throw new IOException("The indexed capture type or time changed. The pending original was retained.");
                    }
                    Digest expected = new Digest(existing.getLong("bytes"), existing.getString("sha256").toLowerCase(Locale.US));
                    verifyReceivedOriginal(record, expected);
                    if (file.isFile() && !expected.equals(digest(new FileInputStream(file)))) {
                        throw new IOException("This pending capture differs from the indexed original. Both copies were retained.");
                    }
                    if (working) {
                        workingFiles.addOriginal(target, existing, file, stagingId);
                        WorkingProjectFiles.IndexCopy verified = workingFiles.recheckCopy(target, workingBase);
                        if (verified != workingBase) {
                            throw new IOException("The project changed during recording recovery. The pending copy was retained.");
                        }
                        queueTranscript(target, index, existing);
                        recordWorkingPublication(target, verified);
                    }
                    clearPending(file);
                    lastError = "";
                    return copy(existing);
                }
                if (!file.isFile() || file.length() == 0) {
                    throw new IOException("The finalized recording is empty or missing. It has not been added to the project.");
                }
                Digest source = digest(new FileInputStream(file));
                verifyReceivedOriginal(record, source);
                String filename = kind + "_" + FILE_STAMP.format(Instant.ofEpochMilli(startedAt))
                        + "_" + captureId(file) + extension(kind);
                JSONObject media = new JSONObject();
                media.put("id", captureId(file));
                media.put("kind", kind);
                media.put("filename", filename);
                media.put("path", "media/" + filename);
                media.put("startedAt", iso(startedAt));
                media.put("endedAt", iso(endedAt));
                media.put("durationMs", endedAt - startedAt);
                media.put("attachedAt", iso(System.currentTimeMillis()));
                media.put("bytes", source.bytes);
                media.put("sha256", source.hex);
                media.put("status", record.getString("status"));
                media.put("metadata", copy(metadata == null ? new JSONObject() : metadata));
                if (working && "audio".equals(kind)) media.put("transcript", new JSONObject().put("status", "pending"));
                if (record.has("markers")) {
                    media.put("markers", sortedMarkers(record.getJSONArray("markers")));
                    EntryAnnotations.validateMarkers(media);
                }
                JSONObject next = ProjectJson.copyObject(index);
                JSONArray entries = next.getJSONArray("entries");
                JSONObject entry = null;
                for (int i = 0; i < entries.length(); i++) {
                    if (entryId.equals(entries.getJSONObject(i).getString("id"))) { entry = entries.getJSONObject(i); break; }
                }
                if (entry == null) {
                    entry = new JSONObject();
                    entry.put("id", entryId);
                    entry.put("createdAt", iso(startedAt));
                    entry.put("media", new JSONArray());
                    entries.put(entry);
                }
                entry.getJSONArray("media").put(media);
                next.put("revision", index.optLong("revision", 0) + 1);
                next.put("updatedAt", iso(System.currentTimeMillis()));
                if (working) {
                    WorkingProjectFiles.IndexCopy prepared = workingFiles.prepare(next);
                    workingFiles.addOriginal(target, media, file, stagingId);
                    publishWorkingIndex(target, workingBase, prepared);
                    queueTranscript(target, next, media);
                } else {
                    validateIndex(next);
                    nextFile = newWorkFile();
                    final String newPath = media.getString("path");
                    try (ZipFile oldZip = new ZipFile(previousArchive.file)) {
                        ProjectArchive.Verified built = ProjectArchive.build(nextFile, next, path -> {
                            if (newPath.equals(path)) return new FileInputStream(file);
                            if (oldZip.getEntry(path) == null) throw new IOException("An indexed original is missing from the previous ZIP.");
                            return oldZip.getInputStream(oldZip.getEntry(path));
                        });
                        publishArchive(target, built, previousArchive, "capture", captureId(file));
                    }
                }
                clearPending(file);
                lastError = "";
                return media;
            } catch (JSONException | RuntimeException failure) {
                throw problem("The capture is retained on this phone, but saving to the project failed", failure);
            } catch (IOException failure) {
                lastError = failure.getMessage();
                throw failure;
            } finally {
                if (previousArchive != null) deleteWorkFile(previousArchive.file);
                deleteWorkFile(nextFile);
            }
        }
    }

    private boolean queueTranscript(Uri project, JSONObject index, JSONObject media) throws IOException, JSONException {
        JSONObject transcript = media.optJSONObject("transcript");
        if (transcript != null && "pending".equals(transcript.optString("status"))) {
            // Keep the capture journal until the transcript request is durable. A retry
            // after process death follows the already-indexed capture branch above.
            AudioTranscriptionJob.enqueue(appContext, project, index.getString("id"),
                    media.getString("id"), media.getString("sha256"));
            return true;
        }
        return false;
    }

    private boolean queueProjectTranscripts(Uri project, JSONObject index) throws IOException, JSONException {
        boolean pending = false;
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) pending |= queueTranscript(project, index, media.getJSONObject(j));
        }
        return pending;
    }

    /** Bind the request under the project lock. A slow provider read must not block edits. */
    boolean copyTranscriptInput(AudioTranscriptionJob.Request request, File output) throws IOException {
        Uri source;
        long expectedBytes;
        synchronized (LOCK) {
            try {
                if (!isWorkingProject(request.project)) return false;
                WorkingProjectFiles.IndexCopy verified = workingFiles.readCopy(request.project);
                JSONObject media = pendingTranscriptMedia(request, verified.index, verified.bytes);
                if (media == null) return false;
                source = workingFiles.mediaUri(request.project, media.getString("path"));
                expectedBytes = media.getLong("bytes");
            } catch (JSONException failure) {
                throw problem("The transcript's original could not be read", failure);
            }
        }
        request.checkInputSpace(appContext, expectedBytes);
        try (InputStream original = openInput(source); OutputStream target = new FileOutputStream(output)) {
            transferBounded(original, target, expectedBytes);
        }
        Digest actual = digest(new FileInputStream(output));
        if (actual.bytes != expectedBytes || !request.sha256.equalsIgnoreCase(actual.hex)) {
            throw new IOException("The recording changed outside Fieldnote before it could be transcribed.");
        }
        return true;
    }

    /** Merge into the latest working index, keeping edits made during recognition. */
    void saveTranscript(AudioTranscriptionJob.Request request, JSONObject result) throws IOException {
        synchronized (LOCK) {
            try {
                if (!isWorkingProject(request.project)) return;
                completeWorkingEdit(request.project);
                WorkingProjectFiles.IndexCopy verified = workingFiles.readCopy(request.project);
                JSONObject next = ProjectJson.copyObject(verified.index);
                JSONObject media = pendingTranscriptMedia(request, next, verified.bytes);
                if (media == null) return;
                media.put("transcript", result);
                next.put("revision", next.getLong("revision") + 1);
                next.put("updatedAt", iso(System.currentTimeMillis()));
                WorkingProjectFiles.IndexCopy prepared;
                try { prepared = workingFiles.prepare(next); }
                catch (ProjectJson.LimitExceededException full) {
                    media.put("transcript", new JSONObject().put("status", "failed"));
                    prepared = workingFiles.prepare(next);
                }
                publishWorkingIndex(request.project, verified, prepared);
            } catch (JSONException failure) {
                throw problem("The transcript could not be saved to the project", failure);
            }
        }
    }

    private JSONObject pendingTranscriptMedia(AudioTranscriptionJob.Request request, JSONObject index, byte[] verifiedBytes)
            throws JSONException, IOException {
        if (!request.projectId.equals(index.getString("id")))
            throw new IOException("Restore the original project to resume its queued transcriptions.");
        JSONObject media = findMedia(index, request.mediaId, null);
        if (media == null || !"audio".equals(media.optString("kind"))
                || !request.sha256.equalsIgnoreCase(media.optString("sha256"))) return null;
        JSONObject transcript = media.optJSONObject("transcript");
        if (transcript == null) return null;
        if ("pending".equals(transcript.optString("status"))) return media;
        // The previous write can have committed before its verification read failed.
        cacheVerifiedProject(request.project, verifiedBytes);
        return null;
    }

    /**
     * Creates standalone text or sets text on the supplied entry. A supplied ID may be
     * absent while its audio is still recording; that later capture joins this entry.
     * Callers should retain one ID for a draft across retries after an uncertain save.
     */
    public JSONObject saveText(Uri project, String entryId, String text, JSONObject metadata) throws IOException {
        return saveText(project, entryId, text, metadata, null);
    }

    /** Optional tags are committed with the text, in the same ZIP update. */
    public JSONObject saveText(Uri project, String entryId, String text, JSONObject metadata, JSONArray tags) throws IOException {
        if (text == null || text.trim().isEmpty()) throw new IOException("Enter some text before saving.");
        return editEntry(project, entryId, null, text, metadata, tags, true, null);
    }

    /** Null fields are unchanged. Empty title clears it; text can be cleared if media remains. */
    public JSONObject updateEntry(Uri project, String entryId, String title, String text) throws IOException {
        return updateEntry(project, entryId, title, text, null, null);
    }

    /** Metadata is used only when this edit introduces text for the first time. */
    public JSONObject updateEntry(Uri project, String entryId, String title, String text, JSONObject metadata) throws IOException {
        return updateEntry(project, entryId, title, text, metadata, null);
    }

    public JSONObject updateEntry(Uri project, String entryId, String title, String text,
                                  JSONObject metadata, JSONArray tags) throws IOException {
        return editEntry(project, entryId, title, text, metadata, tags, false, null);
    }

    public JSONObject setEntryTags(Uri project, String entryId, JSONArray tags) throws IOException {
        return editEntry(project, entryId, null, null, null, tags, false, null);
    }

    public static JSONArray normalizeTags(String commaSeparated) throws IOException {
        return EntryAnnotations.normalizeTags(commaSeparated);
    }

    record NoteVersion(String title, String textDigest, String tags) {
        static NoteVersion read(JSONObject entry) throws IOException {
            JSONArray tags = entry.optJSONArray("tags");
            return of(entry.optString("title", "").trim(), entry.optString("text", ""),
                    tags == null ? null : EntryAnnotations.normalizeTags(tags));
        }

        static NoteVersion of(String title, String text, JSONArray tags) throws IOException {
            return new NoteVersion(title == null ? "" : title, text == null || text.trim().isEmpty() ? null : digestText(text),
                    tags == null ? "[]" : tags.toString());
        }

        static boolean changed(String field, String before, String current, String proposed) throws IOException {
            if (java.util.Objects.equals(before, proposed) || java.util.Objects.equals(current, proposed)) return false;
            if (!java.util.Objects.equals(before, current))
                throw new IOException("The note's " + field + " changed while it was open. Copy your draft and reopen the note to review both versions.");
            return true;
        }
    }

    record EntryOrigin(long revision, String createdAt, NoteVersion original, NoteVersion submitted) {
        EntryOrigin(long revision, String createdAt) { this(revision, createdAt, null, null); }

        boolean matches(JSONObject project, JSONObject entry) {
            return entry != null && project.optLong("revision") >= revision
                    && createdAt.equals(entry.optString("createdAt"));
        }

        NoteVersion baselineFor(NoteVersion current) {
            if (submitted == null) return original;
            return new NoteVersion(
                    current.title.equals(submitted.title) ? current.title : original.title,
                    java.util.Objects.equals(current.textDigest, submitted.textDigest) ? current.textDigest : original.textDigest,
                    current.tags.equals(submitted.tags) ? current.tags : original.tags);
        }
    }

    JSONObject editEntry(Uri project, String entryId, String title, String text, JSONObject metadata,
                         JSONArray tags, boolean createIfMissing, String expectedProjectId) throws IOException {
        return editEntry(project, entryId, title, text, metadata, tags, createIfMissing, expectedProjectId, null);
    }

    JSONObject editEntry(Uri project, String entryId, String title, String text, JSONObject metadata,
                         JSONArray tags, boolean createIfMissing, String expectedProjectId, EntryOrigin origin) throws IOException {
        synchronized (LOCK) {
            if (project == null) throw new IOException("Choose a project before saving a note.");
            if (entryId == null) {
                if (!createIfMissing) throw new IOException("Choose the entry to edit.");
                entryId = UUID.randomUUID().toString();
            }
            if (entryId.trim().isEmpty()) throw new IOException("The entry ID is missing.");
            if (title != null) {
                title = title.trim();
                if (title.length() > EntryAnnotations.TITLE_LENGTH) throw new IOException("Entry titles can contain at most 200 characters.");
            }
            if (text != null && text.length() > EntryAnnotations.TEXT_LENGTH) throw new IOException("A text note can contain at most 100,000 characters.");
            JSONArray normalizedTags = tags == null ? null : EntryAnnotations.normalizeTags(tags);
            ProjectArchive.Verified previous = null;
            try {
                CaptureRoute route = captureDestination(project);
                Uri target = route.project();
                JSONObject next;
                WorkingProjectFiles.IndexCopy workingBase = null;
                if (isWorkingProject(target)) {
                    completeWorkingEdit(target);
                    workingBase = workingFiles.readCopy(target);
                    next = ProjectJson.copyObject(workingBase.index);
                } else {
                    completePublicationIfPresent(target);
                    previous = readArchive(target, true);
                    next = ProjectJson.copyObject(previous.index);
                }
                verifyImportedProject(route.importedId(), next);
                if (expectedProjectId != null && !expectedProjectId.equals(next.getString("id"))) {
                    throw new IOException("This folder contains a different project. Restore the original project to save your note.");
                }
                JSONObject entry = findEntry(next, entryId);
                if (origin != null && entry != null && !origin.matches(next, entry))
                    throw new IOException("This note belongs to another version of the project. Copy your draft or restore the version you edited.");
                if (origin != null && origin.original != null && entry != null) {
                    NoteVersion current = NoteVersion.read(entry);
                    NoteVersion before = origin.baselineFor(current);
                    NoteVersion proposed = NoteVersion.of(title, text, normalizedTags);
                    if (title != null && !NoteVersion.changed("title", before.title, current.title, proposed.title)) title = null;
                    if (text != null && !NoteVersion.changed("text", before.textDigest, current.textDigest, proposed.textDigest)) text = null;
                    if (normalizedTags != null && !NoteVersion.changed("tags", before.tags, current.tags, proposed.tags))
                        normalizedTags = null;
                }
                boolean changed = false;
                String now = iso(System.currentTimeMillis());
                if (entry == null) {
                    if (!createIfMissing) throw new IOException("This entry no longer exists in the project.");
                    entry = new JSONObject();
                    entry.put("id", entryId);
                    entry.put("createdAt", now);
                    entry.put("media", new JSONArray());
                    next.getJSONArray("entries").put(entry);
                    changed = true;
                }
                if (title != null) {
                    if (title.isEmpty()) {
                        if (entry.has("title")) { entry.remove("title"); changed = true; }
                    } else if (!title.equals(entry.optString("title", ""))) {
                        entry.put("title", title);
                        changed = true;
                    }
                }
                if (text != null) {
                    if (text.trim().isEmpty()) {
                        if (entry.getJSONArray("media").length() == 0) throw new IOException("A standalone text note must keep some text.");
                        if (entry.has("text")) {
                            entry.remove("text");
                            entry.remove("textCreatedAt");
                            entry.remove("textUpdatedAt");
                            entry.remove("textMetadata");
                            changed = true;
                        }
                    } else if (!text.equals(entry.optString("text", ""))) {
                        if (!entry.has("text")) {
                            entry.put("textCreatedAt", now);
                            entry.put("textMetadata", copy(metadata == null ? new JSONObject() : metadata));
                        }
                        entry.put("text", text);
                        entry.put("textUpdatedAt", now);
                        changed = true;
                    }
                }
                if (normalizedTags != null) {
                    if (normalizedTags.length() == 0) {
                        if (entry.has("tags")) { entry.remove("tags"); changed = true; }
                    } else if (!entry.has("tags") || !sameJson(entry.getJSONArray("tags"), normalizedTags)) {
                        entry.put("tags", normalizedTags);
                        changed = true;
                    }
                }
                if (!changed) {
                    lastError = "";
                    return copy(entry);
                }
                entry.put("updatedAt", now);
                next.put("revision", next.optLong("revision", 0) + 1);
                next.put("updatedAt", now);
                if (workingBase != null) publishWorkingEdit(target, workingBase, next);
                else publishArchiveEdit(target, previous, next);
                lastError = "";
                return copy(entry);
            } catch (JSONException | RuntimeException failure) {
                throw problem("The note could not be saved to the project", failure);
            } catch (IOException failure) {
                lastError = failure.getMessage();
                throw failure;
            } finally { if (previous != null) deleteWorkFile(previous.file); }
        }
    }

    record MarkerTarget(Uri project, String projectId, String entryId, String mediaId, String sha256,
                        long offsetMs, String createdAt, String originalLabel, String submittedLabel) {
        MarkerTarget submitting(String label) {
            return new MarkerTarget(project, projectId, entryId, mediaId, sha256, offsetMs, createdAt,
                    originalLabel, EntryAnnotations.trimWhitespace(label));
        }

        boolean matchesOrigin(JSONObject marker) {
            return createdAt == null || (offsetMs == marker.optLong("offsetMs")
                    && mediaId.equals(marker.optString("mediaId")) && createdAt.equals(marker.optString("createdAt")));
        }
    }

    public JSONObject addAudioMarker(Uri project, String entryId, String mediaId, String markerId,
                                      long offsetMs, String label, long markedAt) throws IOException {
        JSONObject marker = EntryAnnotations.marker(mediaId, markerId, offsetMs, label, markedAt);
        return editAudioMarker(markerTarget(project, entryId, mediaId), markerId, marker, null, MarkerEdit.ADD);
    }

    private MarkerTarget markerTarget(Uri project, String entryId, String mediaId) {
        return new MarkerTarget(project, knownProjectId(project), entryId, mediaId, null, -1, null, null, null);
    }

    JSONObject saveNewMarkerDraft(MarkerTarget target, String markerId, String label) throws IOException {
        JSONObject marker = EntryAnnotations.marker(target.mediaId, markerId, target.offsetMs, label, target.createdAt);
        return editAudioMarker(target, markerId, marker, marker.optString("label"), MarkerEdit.SAVE_DRAFT);
    }

    public JSONObject updateAudioMarker(Uri project, String entryId, String mediaId,
                                         String markerId, String label) throws IOException {
        return updateAudioMarker(markerTarget(project, entryId, mediaId), markerId, label);
    }

    JSONObject updateAudioMarker(MarkerTarget target, String markerId, String label) throws IOException {
        String normalized = label == null ? "" : EntryAnnotations.trimWhitespace(label);
        if (normalized.length() > EntryAnnotations.LABEL_LENGTH) throw new IOException("Audio marker labels can contain at most 200 characters.");
        return editAudioMarker(target, markerId, null, normalized, MarkerEdit.RENAME);
    }

    /** Deleting an already-absent marker is a no-op, so a repeated request is safe. */
    public boolean deleteAudioMarker(Uri project, String entryId, String mediaId, String markerId) throws IOException {
        return deleteAudioMarker(markerTarget(project, entryId, mediaId), markerId);
    }

    boolean deleteAudioMarker(MarkerTarget target, String markerId) throws IOException {
        return editAudioMarker(target, markerId, null, null, MarkerEdit.DELETE) != null;
    }

    private enum MarkerEdit { ADD, SAVE_DRAFT, RENAME, DELETE }

    private JSONObject editAudioMarker(MarkerTarget clip, String markerId,
                                        JSONObject added, String label, MarkerEdit edit) throws IOException {
        synchronized (LOCK) {
            Uri project = clip.project;
            String entryId = clip.entryId, mediaId = clip.mediaId;
            if (project == null || entryId == null || entryId.trim().isEmpty() || mediaId == null || mediaId.trim().isEmpty()
                    || markerId == null || markerId.trim().isEmpty()) throw new IOException("Choose the audio recording and marker to edit.");
            ProjectArchive.Verified previous = null;
            try {
                CaptureRoute route = captureDestination(project);
                Uri target = route.project();
                JSONObject next;
                WorkingProjectFiles.IndexCopy workingBase = null;
                if (isWorkingProject(target)) {
                    completeWorkingEdit(target);
                    workingBase = workingFiles.readCopy(target);
                    next = ProjectJson.copyObject(workingBase.index);
                } else {
                    completePublicationIfPresent(target);
                    previous = readArchive(target, true);
                    next = ProjectJson.copyObject(previous.index);
                }
                verifyImportedProject(route.importedId(), next);
                if (clip.projectId != null && !clip.projectId.equals(next.getString("id")))
                    throw new IOException("The project in this folder has changed. Restore the original project to retry.");
                JSONObject entry = findEntry(next, entryId);
                if (entry == null) throw new IOException("This entry no longer exists in the project.");
                JSONObject audio = null;
                JSONArray media = entry.getJSONArray("media");
                for (int i = 0; i < media.length(); i++) {
                    JSONObject candidate = media.getJSONObject(i);
                    if (mediaId.equals(candidate.getString("id"))) { audio = candidate; break; }
                }
                if (audio == null || !"audio".equals(audio.getString("kind"))) throw new IOException("The marker's audio recording is not in this entry.");
                if (clip.sha256 != null && !clip.sha256.equalsIgnoreCase(audio.optString("sha256")))
                    throw new IOException("The recording in this entry has changed. Restore the original recording to retry.");
                JSONArray markers = audio.has("markers") ? audio.getJSONArray("markers") : new JSONArray();
                JSONObject existing = findMarker(markers, markerId);
                if (existing != null && !clip.matchesOrigin(existing))
                    throw new IOException("This marker was replaced. The replacement was not changed.");
                if (existing != null && (clip.originalLabel != null || clip.submittedLabel != null)) {
                    String current = existing.getString("label");
                    if (!current.equals(clip.originalLabel) && !current.equals(clip.submittedLabel) && !current.equals(label))
                        throw new IOException("This marker was renamed while it was open. Copy your label and reopen the recording.");
                }
                JSONObject result;
                String now = iso(System.currentTimeMillis());
                if (edit == MarkerEdit.ADD || (edit == MarkerEdit.SAVE_DRAFT && existing == null)) {
                    if (existing != null) {
                        requireSameMarkerIntent(existing, added);
                        lastError = "";
                        return copy(existing);
                    }
                    markers.put(added);
                    result = added;
                } else if (edit == MarkerEdit.RENAME || edit == MarkerEdit.SAVE_DRAFT) {
                    if (existing == null) throw new IOException("This audio marker no longer exists.");
                    if (label.equals(existing.getString("label"))) {
                        lastError = "";
                        return copy(existing);
                    }
                    existing.put("label", label);
                    existing.put("updatedAt", now);
                    result = existing;
                } else {
                    if (existing == null) { lastError = ""; return null; }
                    result = copy(existing);
                    for (int i = 0; i < markers.length(); i++) {
                        if (markerId.equals(markers.getJSONObject(i).getString("id"))) { markers.remove(i); break; }
                    }
                }
                if (markers.length() == 0) audio.remove("markers");
                else audio.put("markers", sortedMarkers(markers));
                EntryAnnotations.validateMarkers(audio);
                entry.put("updatedAt", now);
                next.put("revision", next.optLong("revision", 0) + 1);
                next.put("updatedAt", now);
                if (workingBase != null) publishWorkingEdit(target, workingBase, next);
                else publishArchiveEdit(target, previous, next);
                lastError = "";
                return copy(result);
            } catch (JSONException | RuntimeException failure) {
                throw problem("The audio marker could not be saved to the project", failure);
            } catch (IOException failure) {
                lastError = failure.getMessage();
                throw failure;
            } finally { if (previous != null) deleteWorkFile(previous.file); }
        }
    }

    private static JSONObject findMarker(JSONArray markers, String markerId) throws JSONException {
        for (int i = 0; i < markers.length(); i++) {
            JSONObject marker = markers.getJSONObject(i);
            if (markerId.equals(marker.getString("id"))) return marker;
        }
        return null;
    }

    private static void requireSameMarkerIntent(JSONObject existing, JSONObject requested) throws IOException, JSONException {
        if (existing.getLong("offsetMs") != requested.getLong("offsetMs")) {
            throw new IOException("This audio marker ID already identifies a different marker. The saved marker was not changed.");
        }
        for (String key : new String[] {"id", "mediaId", "label", "createdAt"}) {
            if (!sameJson(existing.get(key), requested.get(key))) {
                throw new IOException("This audio marker ID already identifies a different marker. The saved marker was not changed.");
            }
        }
    }

    private static JSONArray sortedMarkers(JSONArray markers) throws JSONException {
        List<JSONObject> ordered = new ArrayList<>();
        for (int i = 0; i < markers.length(); i++) ordered.add(markers.getJSONObject(i));
        ordered.sort((a, b) -> {
            int offset = Long.compare(a.optLong("offsetMs"), b.optLong("offsetMs"));
            return offset == 0 ? a.optString("id").compareTo(b.optString("id")) : offset;
        });
        JSONArray result = new JSONArray();
        for (JSONObject marker : ordered) result.put(marker);
        return result;
    }

    private void publishWorkingIndex(Uri target, WorkingProjectFiles.IndexCopy previous, WorkingProjectFiles.IndexCopy next)
            throws IOException, JSONException {
        workingFiles.writeIndex(target, previous, next);
        recordWorkingPublication(target, next);
    }

    private void recordWorkingPublication(Uri target, WorkingProjectFiles.IndexCopy verified) {
        if (verified.index.optString("id").equals(knownProjectId(target))) rememberWorkingIndex(target, verified.index);
        cacheVerifiedProject(target, verified.bytes);
        publishedGeneration++;
    }

    /** Rebuilds only the index; every existing original is streamed without modification. */
    private void publishArchiveEdit(Uri target, ProjectArchive.Verified previous, JSONObject next) throws IOException, JSONException {
        validateIndex(next);
        File work = newWorkFile();
        try (ZipFile originals = new ZipFile(previous.file)) {
            ProjectArchive.Verified built = ProjectArchive.build(work, next, path -> {
                if (originals.getEntry(path) == null) throw new IOException("An indexed original is missing from the project ZIP.");
                return originals.getInputStream(originals.getEntry(path));
            });
            publishArchive(target, built, previous, "entry", null);
        } finally { deleteWorkFile(work); }
    }

    private JSONObject findEntry(JSONObject index, String entryId) throws JSONException {
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            if (entryId.equals(entry.getString("id"))) return entry;
        }
        return null;
    }

    private File workingEditDirectory(Uri project) throws IOException {
        return new File(workingEditsDirectory, digestText(project.toString()));
    }

    private static boolean hasWorkingEdit(File directory) {
        return hasJournal(new File(directory, "edit.json"));
    }

    private File[] workingEditDirectories() throws IOException {
        return listRecoveryFiles(workingEditsDirectory, file -> file.isDirectory() && hasWorkingEdit(file));
    }

    static String indexDigest(JSONObject index) throws IOException {
        return digestText(index.toString());
    }

    record EditBase(String sha256, boolean exactBytes) {
        boolean matches(WorkingProjectFiles.IndexCopy copy) throws IOException {
            // Older journals hashed the parsed index, which can normalize numbers and whitespace.
            return sha256.equals(exactBytes ? digestBytes(copy.bytes) : indexDigest(copy.index));
        }
    }

    private record PreparedEdit(WorkingProjectFiles.IndexCopy previous, EditBase base,
                                WorkingProjectFiles.IndexCopy next, String nextSha256) {}

    /** Note and marker edits have no capture journal of their own. */
    private void publishWorkingEdit(Uri target, WorkingProjectFiles.IndexCopy previous, JSONObject next)
            throws IOException, JSONException {
        EditBase base = new EditBase(digestBytes(previous.bytes), true);
        WorkingProjectFiles.IndexCopy prepared = workingFiles.prepare(next);
        byte[] encoded = prepared.bytes;
        String nextSha256 = digestBytes(encoded);
        File directory = workingEditDirectory(target);
        if (hasWorkingEdit(directory)) throw new IOException("An earlier edit needs to be retried first.");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("There is no space to preserve the project edit.");
        writeDurableBytes(new File(directory, "next.json"), encoded, "Could not preserve the edited project index");
        writeAtomicJson(new File(directory, "edit.json"), new JSONObject().put("projectUri", target.toString())
                .put("previousSha256", base.sha256).put("exactBase", base.exactBytes).put("nextSha256", nextSha256));
        try {
            completeWorkingEdit(target, null, new PreparedEdit(previous, base, prepared, nextSha256));
        } catch (IOException | JSONException | RuntimeException failure) {
            String reason = failure.getMessage();
            throw new IOException("This edit was kept for retry and may still save automatically."
                    + (reason == null ? "" : " " + reason), failure);
        }
    }

    private void completeWorkingEdit(Uri project) throws IOException, JSONException {
        completeWorkingEdit(project, null);
    }

    private void completeWorkingEdit(Uri project, String finishingId) throws IOException, JSONException {
        completeWorkingEdit(project, finishingId, null);
    }

    private void completeWorkingEdit(Uri project, String finishingId, PreparedEdit prepared)
            throws IOException, JSONException {
        File directory = workingEditDirectory(project);
        if (!hasWorkingEdit(directory)) {
            if (prepared != null) throw new IOException("The saved edit journal could not be found.");
            return;
        }
        File marker = new File(directory, "edit.json");
        JSONObject record = readLocalJson(marker);
        if (!isWorkingProject(project) || !project.toString().equals(record.getString("projectUri"))) {
            throw new IOException("The retained edit does not belong to this working project.");
        }
        AtomicFile pending = new AtomicFile(new File(directory, "next.json"));
        String nextSha256 = record.getString("nextSha256");
        EditBase base = new EditBase(record.getString("previousSha256"), record.optBoolean("exactBase"));
        WorkingProjectFiles.IndexCopy edit;
        if (prepared == null) {
            // JSON number spellings can change on parsing. Verify and publish the actual staged bytes.
            byte[] encoded = readBytes(pending.openRead());
            if (!nextSha256.equals(digestBytes(encoded))) throw new IOException("The retained project edit failed verification.");
            edit = workingFiles.recoverEdit(encoded);
        } else {
            if (!nextSha256.equals(prepared.nextSha256) || !base.equals(prepared.base)
                    || !matchesBytes(pending.openRead(), prepared.next.bytes))
                throw new IOException("The retained project edit failed verification.");
            edit = prepared.next;
        }
        requireFinishIdentity(edit.index, finishingId);
        WorkingProjectFiles.IndexCopy current = prepared == null ? workingFiles.readForRetry(project, base, edit)
                : workingFiles.recheckCopy(project, prepared.previous);
        if (Arrays.equals(current.bytes, edit.bytes)) {
            recordWorkingPublication(project, current);
        } else {
            if (prepared == null ? !base.matches(current) : current != prepared.previous) {
                throw new IOException("The working project changed outside Fieldnote during a pending edit. Both copies were preserved.");
            }
            publishWorkingIndex(project, current, edit);
        }
        synchronized (CAPTURE_LOCK) {
            new AtomicFile(marker).delete();
            if (!hasWorkingEdit(directory)) {
                pending.delete();
                directory.delete();
            }
        }
    }

    /** Retries durable edits and finalized captures; unfinished recorder output is retained. */
    public int retryPending() throws IOException {
        synchronized (LOCK) {
            int saved = 0;
            IOException lastFailure = null;
            File[] edits;
            try { edits = workingEditDirectories(); }
            catch (IOException failure) { lastFailure = failure; edits = new File[0]; }
            for (File directory : edits) {
                checkInterrupted();
                try {
                    JSONObject edit = readLocalJson(new File(directory, "edit.json"));
                    Uri target = Uri.parse(edit.getString("projectUri"));
                    if (!directory.equals(workingEditDirectory(target))) throw new IOException("A working edit is stored under an unexpected location.");
                    completeWorkingEdit(target);
                    saved++;
                } catch (IOException failure) { lastFailure = failure; }
                catch (JSONException | RuntimeException failure) {
                    lastFailure = problem("A working project edit is unreadable; recovery data was retained", failure);
                }
            }
            File[] publications;
            try { publications = publicationDirectories(); }
            catch (IOException failure) { lastFailure = failure; publications = new File[0]; }
            File[] journals;
            try { journals = journalFiles(); }
            catch (IOException failure) { lastFailure = failure; journals = new File[0]; }
            Set<String> captureIds = publications.length == 0 ? java.util.Collections.emptySet() : journalCaptureIds(journals);
            for (File directory : publications) {
                checkInterrupted();
                try {
                    JSONObject publication = readLocalJson(new File(directory, "publication.json"));
                    Uri target = Uri.parse(publication.getString("projectUri"));
                    if (!directory.equals(publicationDirectory(target))) throw new IOException("A ZIP recovery journal is stored under an unexpected location.");
                    boolean hasCaptureJournal = captureIds.contains(publication.optString("captureId"));
                    completePublicationIfPresent(target);
                    if (!isLegacyFinish(publication)) {
                        rememberProject(target);
                        if (currentProject() == null) setCurrentProject(target);
                        if (!hasCaptureJournal) saved++;
                    }
                } catch (IOException failure) { lastFailure = failure; }
                catch (JSONException | RuntimeException failure) {
                    lastFailure = problem("A ZIP recovery journal is unreadable; recovery copies were retained", failure);
                }
            }
            for (File path : journals) {
                checkInterrupted();
                try {
                    JSONObject record = readCaptureJournalFile(path);
                    if (!record.optBoolean("finalized", false) || needsCaptureConfirmation(record)) continue;
                    File file = new File(pendingDirectory, record.getString("file"));
                    validatePendingFile(file);
                    saveCapture(Uri.parse(record.getString("projectUri")), record.getString("entryId"),
                            record.getString("kind"), file, record.getLong("startedAtMs"),
                            record.getLong("endedAtMs"), record.getJSONObject("metadata"), record.getString("status"));
                    saved++;
                } catch (JSONException | RuntimeException failure) {
                    lastFailure = problem("A pending capture journal is unreadable; the original has been retained", failure);
                } catch (IOException failure) {
                    lastFailure = failure;
                }
            }
            checkInterrupted();
            if (lastFailure != null) {
                lastError = saved + " pending item(s) saved; at least one pending item still needs attention. " + lastFailure.getMessage();
                throw new IOException(lastError, lastFailure);
            }
            lastError = "";
            return saved;
        }
    }

    static final class PendingCounts {
        final int pendingCount;
        final int finalizedCount;
        final boolean needsPublication;

        private PendingCounts(int pendingCount, int finalizedCount, boolean needsPublication) {
            this.pendingCount = pendingCount;
            this.finalizedCount = finalizedCount;
            this.needsPublication = needsPublication;
        }
    }

    /** Capture both counts under one lock; journal reads must stay off the main thread. */
    PendingCounts pendingCounts() { return countPending(true); }

    /** Journals plus orphan staging files, including output that cannot be safely auto-retried. */
    public int pendingCount() { return countPending(false).pendingCount; }

    public int retryablePendingCount() { return pendingCounts().finalizedCount; }

    public int unfinishedPendingCount() {
        PendingCounts counts = pendingCounts();
        return counts.pendingCount - counts.finalizedCount;
    }

    private PendingCounts countPending(boolean includeFinalized) {
        try { return readPendingCounts(includeFinalized); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private PendingCounts readPendingCounts(boolean includeFinalized) throws IOException {
        synchronized (CAPTURE_LOCK) {
            File[] captures = pendingFiles();
            File[] journals = journalFiles(captures);
            Set<String> journaled = new HashSet<>();
            int edits = workingEditDirectories().length;
            int pending = journals.length + edits;
            int finalized = edits;
            boolean unreadable = false;
            for (File journal : journals) {
                String name = journal.getName();
                journaled.add(name.substring(0, name.length() - ".json".length()));
                if (!includeFinalized) continue;
                try {
                    JSONObject record = readCaptureJournalFile(journal);
                    if (record.optBoolean("finalized") && !needsCaptureConfirmation(record)) finalized++;
                }
                catch (IOException | JSONException failure) { unreadable = true; }
            }
            for (File original : captures) {
                String name = original.getName();
                if ((name.endsWith(".m4a") || name.endsWith(".jpg") || name.endsWith(".mp4"))
                        && !journaled.contains(name)) pending++;
            }
            File[] publications = publicationDirectories();
            Set<String> captureIds = publications.length == 0 ? java.util.Collections.emptySet() : journalCaptureIds(journals);
            for (File directory : publications) {
                try {
                    JSONObject record = readLocalJson(new File(directory, "publication.json"));
                    if (captureIds.contains(record.optString("captureId"))) continue;
                    finalized++;
                } catch (IOException | JSONException failure) { unreadable = true; }
                pending++;
            }
            return new PendingCounts(pending, finalized, finalized > 0 || unreadable || publications.length > 0);
        }
    }

    void releaseStoppedCapture(File file) {
        if (file == null || !pendingDirectory.equals(file.getParentFile())) return;
        synchronized (CAPTURE_LOCK) { ACTIVE_CAPTURES.remove(file.getName()); }
    }

    /** Removes only empty captures. Nonempty failed output is retained with an honest status. */
    public void abandonCapture(File file, String reason) throws IOException {
        synchronized (CAPTURE_LOCK) {
            validatePendingFile(file);
            ACTIVE_CAPTURES.remove(file.getName());
            if (!file.exists() || file.length() == 0) {
                clearPending(file);
                return;
            }
            try {
                JSONObject record = readLocalJson(journalFile(file));
                record.put("finalized", false);
                record.put("status", "failed");
                record.put("failureReason", reason == null ? "Capture did not finalize successfully." : reason);
                record.put("failureObservedAt", iso(System.currentTimeMillis()));
                writeJournal(file, record);
            } catch (JSONException failure) {
                throw problem("Could not update the failed capture journal; the original is retained", failure);
            }
        }
    }

    public String lastError() { return lastError; }

    private Uri createArchive(Uri parentTree, String name, JSONObject index,
                              ProjectArchive.MediaSource source, String purpose) throws IOException, JSONException {
        requireArchiveFixture(parentTree);
        Uri parent = directoryUri(parentTree);
        String filename = zipName(name);
        for (String child : children(parent).keySet()) {
            if (filename.equalsIgnoreCase(child)) throw new IOException("A project ZIP with this name already exists in this folder.");
        }
        validateIndex(index);
        File work = newWorkFile();
        try {
            ProjectArchive.Verified built = ProjectArchive.build(work, index, source);
            Uri archive = createDocument(parent, "application/zip", filename);
            if (!filename.equals(document(archive).name)) {
                throw new IOException("The storage provider changed the ZIP filename. Select a location that supports normal filenames.");
            }
            publishArchive(archive, built, null, purpose, null);
            return archive;
        } finally { deleteWorkFile(work); }
    }

    private static void verifyImportedProject(String importedId, JSONObject index) throws IOException {
        if (importedId != null && !importedId.equals(index.optString("id")))
            throw new IOException("This folder contains a different project. Restore the original imported project.");
    }

    private record CaptureRoute(Uri project, String importedId) {
        String owner(JSONObject journal) { return journal.optString("projectId", importedId); }
    }

    private CaptureRoute captureDestination(Uri original) throws IOException, JSONException {
        requireOpenForCapture(original);
        if (isWorkingProject(original)) return new CaptureRoute(original, null);
        CaptureRoute route = captureRoute(original, legacyArchiveRoutes());
        Uri destination = route.project();
        if (isWorkingProject(destination)) {
            requireOpenForCapture(destination);
            return route;
        }
        if (!isArchiveFixture(destination)) throw new IOException("Import the earlier project into an editable folder to recover its pending recordings.");
        if (!isArchive(destination)) throw new IOException("Convert this older project folder to a ZIP before saving changes.");
        return route;
    }

    private JSONObject legacyArchiveRoutes() throws JSONException {
        return new JSONObject(preferences.getString("legacy-archive-routes", "{}"));
    }

    private Uri routedCaptureProject(Uri original, JSONObject routes) {
        return captureRoute(original, routes).project();
    }

    private CaptureRoute captureRoute(Uri original, JSONObject routes) {
        if (isWorkingProject(original)) return new CaptureRoute(original, null);
        // Consult a completed migration route first: the preserved source folder can move
        // after conversion without stranding a beta.1 pending recording.
        String routed = routes.optString(original.toString(), "");
        Uri destination = routed.isEmpty() ? original : Uri.parse(routed);
        Uri source = original;
        Uri editable = preferenceUri(EDITABLE_COPY + original);
        if (!isWorkingProject(editable)) {
            source = destination;
            editable = preferenceUri(EDITABLE_COPY + destination);
        }
        return isWorkingProject(editable)
                ? new CaptureRoute(editable, preferences.getString(IMPORTED_ID + source, null))
                : new CaptureRoute(destination, null);
    }

    private boolean isArchiveFixture(Uri location) {
        // Release builds and user locations never use the historical ZIP writer.
        return (appContext.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && location != null && "com.fieldnote.app.testdocuments".equals(location.getAuthority());
    }

    private void requireArchiveFixture(Uri location) throws IOException {
        if (!isArchiveFixture(location)) throw new IOException("Projects are saved in editable folders. Import the ZIP to recover its contents.");
    }

    private static String zipName(String name) {
        return name.toLowerCase(Locale.US).endsWith(".zip") ? name : name + ".zip";
    }

    private boolean preservesLegacy(JSONObject source, JSONObject destination) throws JSONException {
        if (!source.getString("id").equals(destination.getString("id"))
                || !source.getString("createdAt").equals(destination.getString("createdAt"))
                || !source.getString("name").equals(destination.getString("name"))) return false;
        JSONArray originalEntries = source.getJSONArray("entries");
        JSONArray convertedEntries = destination.getJSONArray("entries");
        for (int i = 0; i < originalEntries.length(); i++) {
            JSONObject originalEntry = originalEntries.getJSONObject(i);
            JSONObject convertedEntry = null;
            for (int j = 0; j < convertedEntries.length(); j++) {
                JSONObject candidate = convertedEntries.getJSONObject(j);
                if (originalEntry.getString("id").equals(candidate.getString("id"))) { convertedEntry = candidate; break; }
            }
            if (convertedEntry == null || !originalEntry.getString("createdAt").equals(convertedEntry.getString("createdAt"))) return false;
            JSONArray originals = originalEntry.getJSONArray("media");
            JSONArray converted = convertedEntry.getJSONArray("media");
            for (int j = 0; j < originals.length(); j++) {
                JSONObject original = originals.getJSONObject(j);
                boolean found = false;
                for (int k = 0; k < converted.length(); k++) {
                    JSONObject candidate = converted.getJSONObject(k);
                    if (original.getString("id").equals(candidate.getString("id")) && sameJson(original, candidate)) { found = true; break; }
                }
                if (!found) return false;
            }
        }
        return true;
    }

    private static boolean sameJson(Object a, Object b) throws JSONException {
        if (a instanceof JSONObject && b instanceof JSONObject) {
            JSONObject left = (JSONObject) a, right = (JSONObject) b;
            if (left.length() != right.length()) return false;
            java.util.Iterator<String> keys = left.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (!right.has(key) || !sameJson(left.get(key), right.get(key))) return false;
            }
            return true;
        }
        if (a instanceof JSONArray && b instanceof JSONArray) {
            JSONArray left = (JSONArray) a, right = (JSONArray) b;
            if (left.length() != right.length()) return false;
            for (int i = 0; i < left.length(); i++) if (!sameJson(left.get(i), right.get(i))) return false;
            return true;
        }
        return a == null ? b == null : a.equals(b);
    }

    private JSONObject findMediaByPath(JSONObject index, String path) throws JSONException {
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray media = entries.getJSONObject(i).getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                if (path.equals(item.getString("path"))) return item;
            }
        }
        return null;
    }

    private Uri documentReference(Uri uri) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("Select a project using Android's file picker.");
        try {
            if (!DocumentsContract.isTreeUri(uri)) return uri;
            String id;
            try { id = DocumentsContract.getDocumentId(uri); }
            catch (IllegalArgumentException treeOnly) { id = DocumentsContract.getTreeDocumentId(uri); }
            return DocumentsContract.buildDocumentUriUsingTree(uri, id);
        } catch (RuntimeException failure) { throw problem("The project location is invalid", failure); }
    }

    void clearInterruptedArchiveWork() {
        synchronized (LOCK) {
            if (archiveWorkDirectory.equals(checkedArchiveWorkDirectory)) return;
            clearCacheFiles(archiveWorkDirectory, Pattern.compile("project-[0-9]+\\.zip"));
            clearCacheFiles(ArchiveMediaProvider.cacheDirectory(appContext),
                    Pattern.compile("[a-f0-9]{64}\\.(m4a|jpg|mp4)\\.partial"));
            checkedArchiveWorkDirectory = archiveWorkDirectory;
        }
    }

    private static void clearCacheFiles(File directory, Pattern names) {
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        File[] files = directory.listFiles((parent, name) -> names.matcher(name).matches());
        if (files == null) {
            Log.w("Fieldnote", "Could not list temporary archive files.");
            return;
        }
        for (File file : files) deleteCacheFile(file);
    }

    private static void deleteCacheFile(File file) {
        if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.delete() && file.exists())
            Log.w("Fieldnote", "A temporary archive file could not be removed.");
    }

    private File newWorkFile() throws IOException {
        if (!archiveWorkDirectory.isDirectory() && !archiveWorkDirectory.mkdirs()) throw new IOException("There is no space to stage the project ZIP on this phone.");
        return File.createTempFile("project-", ".zip", archiveWorkDirectory);
    }

    private void deleteWorkFile(File file) {
        if (file != null && archiveWorkDirectory.equals(file.getParentFile())) deleteCacheFile(file);
    }

    private ProjectArchive.Verified readExternalArchive(Uri uri) throws IOException {
        File work = newWorkFile();
        boolean readCompleted = false;
        try {
            try (InputStream input = openInput(uri); OutputStream output = new FileOutputStream(work)) {
                transferBounded(input, output, MAX_ARCHIVE_BYTES);
            }
            readCompleted = true;
            ProjectArchive.Verified result = ProjectArchive.verify(work);
            validateIndex(result.index);
            cacheVerifiedProject(uri, result.index);
            return result;
        } catch (JSONException | RuntimeException failure) {
            deleteWorkFile(work);
            IOException invalid = problem("The selected ZIP contains an invalid project", failure);
            if (readCompleted) throw new InvalidProjectArchiveException(invalid);
            throw invalid;
        } catch (IOException failure) {
            deleteWorkFile(work);
            if (readCompleted && !(failure instanceof InterruptedIOException)
                    && !(failure instanceof ProjectJson.UnsupportedDocumentException) && !Thread.currentThread().isInterrupted())
                throw new InvalidProjectArchiveException(failure);
            throw failure;
        }
    }

    /** Only a complete provider read can establish that recovery may replace invalid bytes. */
    private static final class InvalidProjectArchiveException extends IOException {
        InvalidProjectArchiveException(IOException cause) { super(cause.getMessage(), cause); }
    }

    private ProjectArchive.Verified readArchive(Uri uri, boolean recover) throws IOException {
        try { return readExternalArchive(uri); }
        catch (InvalidProjectArchiveException originalFailure) {
            if (!recover || Thread.currentThread().isInterrupted()) throw originalFailure;
            File directory = publicationDirectory(uri);
            if (!hasPublication(directory)) throw originalFailure;
            try {
                JSONObject record = publicationRecord(directory, uri);
                if (!isLegacyFinish(record)) {
                    // Restore the last committed project without committing a capture reported pending.
                    String which = record.has("previousSha256") ? "previous" : "next";
                    ProjectArchive.Verified backup = publicationArchive(directory, record, which);
                    if (isArchiveFixture(uri)) {
                        writeAndVerify(uri, backup);
                        return readExternalArchive(uri);
                    }
                    return backup;
                }
            } catch (IOException | JSONException failure) {
                originalFailure.addSuppressed(failure);
                throw new IOException("The project ZIP needs recovery. Verified private recovery files and pending originals are retained; restore access and retry saving.", originalFailure);
            }
            throw originalFailure;
        }
    }

    private File publicationDirectory(Uri uri) throws IOException {
        return new File(publicationsDirectory, digestText(uri.toString()));
    }

    private boolean hasPublication(File directory) {
        return hasJournal(new File(directory, "publication.json"));
    }

    private JSONObject publicationRecord(File directory, Uri uri) throws IOException, JSONException {
        JSONObject record = readLocalJson(new File(directory, "publication.json"));
        if (!uri.toString().equals(record.getString("projectUri"))) throw new IOException("The ZIP recovery journal belongs to another location.");
        return record;
    }

    private static boolean isLegacyFinish(JSONObject record) { return "finish".equals(record.optString("purpose")); }

    private ProjectArchive.Verified publicationArchive(File directory, JSONObject record, String which) throws IOException, JSONException {
        ProjectArchive.Verified archive = ProjectArchive.verify(new File(directory, which + ".zip"));
        validateIndex(archive.index);
        if (!archive.sha256.equals(record.getString(which + "Sha256"))
                || archive.bytes != record.getLong(which + "Bytes")
                || !archive.index.getString("id").equals(record.getString("projectId"))) {
            throw new IOException("A ZIP recovery file no longer matches its journal. All files were retained.");
        }
        return archive;
    }

    private void publishArchive(Uri uri, ProjectArchive.Verified next, ProjectArchive.Verified previous,
                                String purpose, String captureId) throws IOException, JSONException {
        requireArchiveFixture(uri);
        File directory = publicationDirectory(uri);
        if (hasPublication(directory)) throw new IOException("An earlier ZIP update needs to be retried first.");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("There is no space for a durable ZIP recovery copy.");
        // No provider write occurs until both copies and the recovery journal are durable.
        copyDurable(next.file, new File(directory, "next.zip"), next);
        if (previous != null) copyDurable(previous.file, new File(directory, "previous.zip"), previous);
        JSONObject record = new JSONObject();
        record.put("schemaVersion", 1);
        record.put("projectUri", uri.toString());
        record.put("projectId", next.index.getString("id"));
        record.put("purpose", purpose);
        if (captureId != null) record.put("captureId", captureId);
        record.put("nextSha256", next.sha256);
        record.put("nextBytes", next.bytes);
        if (previous != null) {
            record.put("previousSha256", previous.sha256);
            record.put("previousBytes", previous.bytes);
        }
        writeAtomicJson(new File(directory, "publication.json"), record);
        completePublicationIfPresent(uri);
    }

    private boolean completePublicationIfPresent(Uri uri) throws IOException, JSONException {
        checkInterrupted();
        File directory = publicationDirectory(uri);
        if (!hasPublication(directory)) return false;
        JSONObject record = publicationRecord(directory, uri);
        if (isLegacyFinish(record)) {
            retireLegacyFinish(uri, directory, record);
            return true;
        }
        if (!isArchiveFixture(uri)) {
            Uri editable = preferenceUri(EDITABLE_COPY + uri);
            if (isWorkingProject(editable)
                    && record.getString("nextSha256").equals(preferences.getString(ADOPTED_PUBLICATION + uri, ""))) {
                JSONObject index = workingFiles.read(editable);
                if (record.getString("projectId").equals(index.getString("id"))) {
                    clearAdoptedPublication(uri, directory);
                    return true;
                }
            }
            if (alreadyPublished(uri, record)) {
                clearPublication(directory);
                return true;
            }
            rememberProject(uri);
            throw new IOException("Import the earlier ZIP into an editable folder to recover its pending save. Its recovery files are retained.");
        }
        ProjectArchive.Verified next = publicationArchive(directory, record, "next");
        ProjectArchive.Verified previous = record.has("previousSha256") ? publicationArchive(directory, record, "previous") : null;
        ProjectArchive.Verified current = null;
        try {
            try { current = readExternalArchive(uri); }
            catch (InvalidProjectArchiveException ignored) {
                // A fully read, invalid ZIP may be our interrupted write. Access or
                // provider read failures must not bypass the external-change check.
            }
            if (current != null && current.sha256.equals(next.sha256) && current.bytes == next.bytes) {
                clearPublication(directory);
                publishedGeneration++;
                return true;
            }
            if (current != null && (previous == null || !current.sha256.equals(previous.sha256) || current.bytes != previous.bytes)) {
                throw new IOException("The project ZIP changed outside Fieldnote during a pending save. The external file and private recovery copies were preserved.");
            }
            try { writeAndVerify(uri, next); }
            catch (IOException failure) {
                if (previous != null && !Thread.currentThread().isInterrupted()) {
                    try { writeAndVerify(uri, previous); }
                    catch (IOException restoreFailure) { failure.addSuppressed(restoreFailure); }
                }
                throw new IOException("Saving the project ZIP failed. The pending update and verified recovery copies are retained on this phone for retry.", failure);
            }
            clearPublication(directory);
            publishedGeneration++;
            return true;
        } finally { if (current != null) deleteWorkFile(current.file); }
    }

    private void retireLegacyFinish(Uri uri, File directory, JSONObject record) throws IOException, JSONException {
        if (alreadyPublished(uri, record)) {
            clearPublication(directory);
            return;
        }

        // Old Finish kept the working folder until the archive was verified. Preserve the
        // private snapshot and any external bytes, and remove this operation from retries.
        File retired = new File(appContext.getNoBackupFilesDir(), "retired-zip-finishes");
        if (!retired.isDirectory() && !retired.mkdirs()) throw new IOException("Could not retain the previous Finish snapshot.");
        synchronized (CAPTURE_LOCK) {
            Files.move(directory.toPath(), new File(retired, directory.getName() + "-" + UUID.randomUUID()).toPath(),
                    StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private boolean alreadyPublished(Uri uri, JSONObject record) throws IOException, JSONException {
        ProjectArchive.Verified current = null;
        try {
            current = readExternalArchive(uri);
            return current.sha256.equals(record.getString("nextSha256")) && current.bytes == record.getLong("nextBytes")
                    && current.index.getString("id").equals(record.getString("projectId"));
        } catch (InterruptedIOException stopped) { throw stopped; }
        catch (IOException unavailable) { return false; }
        finally { if (current != null) deleteWorkFile(current.file); }
    }

    private void clearAdoptedPublication(Uri source, File directory) {
        clearPublication(directory);
        if (!hasPublication(directory)) preferences.edit().remove(ADOPTED_PUBLICATION + source).apply();
    }

    private void writeAndVerify(Uri uri, ProjectArchive.Verified source) throws IOException {
        requireArchiveFixture(uri);
        checkInterrupted();
        try (InputStream input = new FileInputStream(source.file); OutputStream output = openOutput(uri)) {
            transferBounded(input, output, MAX_ARCHIVE_BYTES);
        } catch (RuntimeException failure) {
            throw problem("The storage provider interrupted the project ZIP write", failure);
        }
        ProjectArchive.Verified actual = readExternalArchive(uri);
        try {
            if (!source.sha256.equals(actual.sha256) || source.bytes != actual.bytes) {
                throw new IOException("The storage provider did not preserve the complete project ZIP.");
            }
        } finally { deleteWorkFile(actual.file); }
    }

    private void copyDurable(File source, File destination, ProjectArchive.Verified expected) throws IOException {
        try (InputStream input = new FileInputStream(source); FileOutputStream output = new FileOutputStream(destination)) {
            transferBounded(input, output, MAX_ARCHIVE_BYTES);
            output.getFD().sync();
        }
        Digest actual = digest(new FileInputStream(destination));
        if (actual.bytes != expected.bytes || !actual.hex.equals(expected.sha256)) throw new IOException("The durable ZIP recovery copy could not be verified.");
    }

    private void clearPublication(File directory) {
        // Removing the journal first makes interruption during cleanup harmless: the
        // external archive has already passed a fresh full verification.
        synchronized (CAPTURE_LOCK) {
            new AtomicFile(new File(directory, "publication.json")).delete();
            if (hasPublication(directory)) return;
        }
        new File(directory, "next.zip").delete();
        new File(directory, "previous.zip").delete();
        directory.delete();
    }

    private static Set<String> journalCaptureIds(File[] journals) {
        Set<String> ids = new HashSet<>();
        for (File journal : journals) {
            String name = journal.getName();
            ids.add(captureId(new File(name.substring(0, name.length() - ".json".length()))));
        }
        return ids;
    }

    private File[] publicationDirectories() throws IOException {
        return listRecoveryFiles(publicationsDirectory, file -> file.isDirectory() && hasPublication(file));
    }

    private void writeAtomicJson(File file, JSONObject value) throws IOException, JSONException {
        synchronized (CAPTURE_LOCK) {
            writeDurableJournal(file, value, "Could not preserve the project recovery journal");
        }
    }

    /** The caller owns journal synchronization and validates the destination. */
    private void writeDurableJournal(File file, JSONObject value, String failureMessage) throws IOException, JSONException {
        writeDurableBytes(file, ProjectJson.encode(value.toString(2)), failureMessage);
    }

    private void writeDurableBytes(File file, byte[] bytes, String failureMessage) throws IOException {
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream output = null;
        try {
            output = atomic.startWrite();
            output.write(bytes);
            atomic.finishWrite(output);
        } catch (IOException | RuntimeException failure) {
            if (output != null) atomic.failWrite(output);
            throw problem(failureMessage, failure);
        }
    }

    static void transferBounded(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            checkInterrupted();
            total += count;
            if (total > limit) throw new IOException("The project exceeds this beta's 8 GiB ZIP limit.");
            output.write(buffer, 0, count);
        }
        output.flush();
    }

    private boolean needsCaptureConfirmation(JSONObject record) throws JSONException {
        if (record.has("projectId")) return false;
        Uri source = Uri.parse(record.optString("projectUri"));
        return isWorkingProject(source) || needsCaptureConfirmation(record, captureRoute(source, legacyArchiveRoutes()));
    }

    private boolean needsCaptureConfirmation(JSONObject record, CaptureRoute route) {
        return !record.has("projectId") && isWorkingProject(route.project())
                && (route.importedId() == null || (record.optString("captureId").startsWith("capture-watch-")
                        && !record.has("receivedSha256")));
    }

    /** Caller holds CAPTURE_LOCK across this merge and the following atomic write. */
    private JSONObject mergeCaptureJournal(File file, JSONObject next, Digest received) throws IOException, JSONException {
        File path = journalFile(file);
        if (!hasJournal(path)) return next;
        JSONObject previous = readLocalJson(path);
        verifyJournalIdentity(previous, next);
        if (previous.optBoolean("finalized") && needsCaptureConfirmation(previous)) {
            if (received != null && !next.has("projectId")) return previous;
            throw new IOException("Review unsaved captures in Project storage to confirm the destination.");
        }
        next.remove("projectId");
        if (!next.getBoolean("finalized") && previous.optBoolean("finalized", false)) {
            throw new IOException("This capture has already finalized. Its pending save was retained instead of restarting its journal.");
        }
        if (previous.has("markers")) {
            if (!"audio".equals(previous.getString("kind"))) throw new IOException("Only audio recordings can contain audio markers.");
            EntryAnnotations.validateMarkerArray(previous.getJSONArray("markers"), captureId(file), -1);
        }
        // Retain markers and unknown additive fields from later journal writers.
        java.util.Iterator<String> keys = next.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            previous.put(key, next.get(key));
        }
        return previous;
    }

    private JSONObject readCaptureJournalFile(File path) throws IOException, JSONException {
        synchronized (CAPTURE_LOCK) {
            JSONObject record = readLocalJson(path);
            String name = record.getString("file");
            if (!path.getName().equals(name + ".json") || !name.endsWith(extension(record.getString("kind")))
                    || !captureId(new File(name)).equals(record.getString("captureId"))) {
                throw new IOException("The pending capture journal does not match its original file.");
            }
            return record;
        }
    }

    private JSONObject journal(Uri project, String entryId, String kind, File file, long startedAt,
                               long endedAt, JSONObject metadata, String status, boolean finalized) throws JSONException {
        JSONObject result = new JSONObject();
        result.put("schemaVersion", 1);
        result.put("captureId", captureId(file));
        result.put("projectUri", project.toString());
        result.put("projectId", knownProjectId(project));
        result.put("entryId", entryId);
        result.put("kind", kind);
        result.put("file", file.getName());
        result.put("startedAtMs", startedAt);
        result.put("endedAtMs", finalized ? endedAt : JSONObject.NULL);
        result.put("status", status);
        result.put("finalized", finalized);
        result.put("metadata", copy(metadata == null ? new JSONObject() : metadata));
        return result;
    }

    private void verifyJournalIdentity(JSONObject old, JSONObject next) throws IOException {
        for (String key : new String[] {"captureId", "projectUri", "entryId", "kind", "file"}) {
            if (!old.optString(key).equals(next.optString(key))) {
                throw new IOException("The pending capture belongs to another project or entry. It was not moved or overwritten.");
            }
        }
    }

    void validateIndex(JSONObject index) throws JSONException, IOException {
        if (index.optInt("schemaVersion", -1) != 1 || index.optString("id").isEmpty()
                || index.optString("name").isEmpty() || index.optLong("revision", 0) < 0) {
            throw new IOException("This project has an unsupported or invalid index.");
        }
        parseInstant(index.getString("createdAt"));
        JSONArray entries = index.getJSONArray("entries");
        Set<String> entryIds = new HashSet<>();
        Set<String> mediaIds = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            String entryId = entry.getString("id");
            if (entryId.isEmpty() || !entryIds.add(entryId)) throw new IOException("The project contains duplicate or missing entry IDs.");
            parseInstant(entry.getString("createdAt"));
            ProjectArchive.validateEntryContent(entry);
            JSONArray media = entry.getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                String id = item.getString("id");
                if (id.isEmpty() || !mediaIds.add(id)) throw new IOException("The project contains duplicate or missing media IDs.");
                extension(item.getString("kind"));
                String path = item.getString("path");
                if (!paths.add(path)) throw new IOException("Two media records refer to the same original file.");
                String filename = mediaFilename(path);
                if (!filename.equals(item.getString("filename"))) throw new IOException("A media filename and relative path disagree.");
                long start = parseInstant(item.getString("startedAt"));
                long end = parseInstant(item.getString("endedAt"));
                if (end < start || item.getLong("durationMs") != end - start) throw new IOException("A media item's capture times are inconsistent.");
                item.getJSONObject("metadata");
                EntryAnnotations.validateMarkers(item);
                EntryAnnotations.validateTranscript(item);
            }
        }
    }

    private JSONObject findMedia(JSONObject index, String captureId, String expectedEntryId) throws JSONException, IOException {
        JSONArray entries = index.getJSONArray("entries");
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            JSONArray media = entry.getJSONArray("media");
            for (int j = 0; j < media.length(); j++) {
                JSONObject item = media.getJSONObject(j);
                if (!captureId.equals(item.getString("id"))) continue;
                if (expectedEntryId != null && !expectedEntryId.equals(entry.getString("id"))) {
                    throw new IOException("The indexed capture belongs to another entry. The pending original was retained.");
                }
                return item;
            }
        }
        return null;
    }

    Uri directoryUri(Uri uri) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme()) || !DocumentsContract.isTreeUri(uri)) {
            throw new IOException("Choose a folder using Android's folder picker.");
        }
        try {
            String id;
            try { id = DocumentsContract.getDocumentId(uri); }
            catch (IllegalArgumentException treeOnly) { id = DocumentsContract.getTreeDocumentId(uri); }
            Uri documentUri = DocumentsContract.buildDocumentUriUsingTree(uri, id);
            if (!document(documentUri).isDirectory()) throw new IOException("The selected location is not a folder.");
            return documentUri;
        } catch (IllegalArgumentException | SecurityException failure) {
            throw problem("Folder access is unavailable. Select the folder again to renew permission", failure);
        }
    }

    Map<String, Document> children(Uri directory) throws IOException {
        try {
            String id = DocumentsContract.getDocumentId(directory);
            Uri query = DocumentsContract.buildChildDocumentsUriUsingTree(directory, id);
            Map<String, Document> result = new LinkedHashMap<>();
            try (Cursor cursor = resolver.query(query, new String[] {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                if (cursor == null) throw new IOException("The storage provider did not return the folder contents.");
                while (cursor.moveToNext()) {
                    String name = cursor.getString(1);
                    Document child = new Document(DocumentsContract.buildDocumentUriUsingTree(directory, cursor.getString(0)), name, cursor.getString(2));
                    if (result.put(name, child) != null) throw new IOException("The storage provider returned duplicate filenames: " + name);
                }
            }
            return result;
        } catch (RuntimeException failure) {
            throw problem("Cannot read the selected folder. Check its permission and availability", failure);
        }
    }

    Document document(Uri uri) throws IOException {
        try (Cursor cursor = resolver.query(uri, new String[] {
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("The selected document no longer exists.");
            return new Document(uri, cursor.getString(0), cursor.getString(1));
        } catch (RuntimeException failure) {
            throw problem("Cannot access the selected document", failure);
        }
    }

    long reportedSize(Uri uri) {
        String size = DocumentsContract.Document.COLUMN_SIZE;
        try (Cursor cursor = resolver.query(uri, new String[]{size}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return -1;
            int column = cursor.getColumnIndex(size);
            return column < 0 || cursor.isNull(column) ? -1 : cursor.getLong(column);
        }
    }

    Uri createDocument(Uri parent, String mimeType, String name) throws IOException {
        try {
            Uri created = DocumentsContract.createDocument(resolver, parent, mimeType, name);
            if (created == null) throw new IOException("The storage provider could not create " + name + ".");
            return DocumentsContract.buildDocumentUriUsingTree(parent, DocumentsContract.getDocumentId(created));
        } catch (RuntimeException failure) {
            throw problem("Cannot write to this folder. Check free space and folder permission", failure);
        }
    }

    Uri renameDocument(Uri source, String name) throws IOException {
        try {
            Uri renamed = DocumentsContract.renameDocument(resolver, source, name);
            if (renamed == null) throw new IOException("The storage provider could not finalize " + name + ".");
            return DocumentsContract.buildDocumentUriUsingTree(source, DocumentsContract.getDocumentId(renamed));
        } catch (RuntimeException failure) {
            throw problem("This storage location could not finalize the original. Check its permission and available space", failure);
        }
    }

    void discardStagedCopy(Uri staged, String expectedName) throws IOException {
        Document actual = document(staged);
        if (actual.isDirectory() || !expectedName.equals(actual.name)) return;
        try {
            if (!DocumentsContract.deleteDocument(resolver, staged)) throw new IOException("The temporary media copy remains.");
        } catch (RuntimeException failure) {
            throw problem("Could not remove the temporary media copy", failure);
        }
    }

    private JSONObject readJson(Uri uri) throws IOException, JSONException {
        return ProjectJson.parseObject(readBytes(openInput(uri)));
    }

    private JSONObject readLocalJson(File file) throws IOException, JSONException {
        try (InputStream input = new AtomicFile(file).openRead()) {
            return ProjectJson.parseObject(readBytes(input));
        }
    }

    private void writeJournal(File media, JSONObject journal) throws IOException, JSONException {
        ensurePendingDirectory();
        validatePendingFile(media);
        writeDurableJournal(journalFile(media), journal, "Could not preserve the pending capture journal");
    }

    InputStream openInput(Uri uri) throws IOException {
        try {
            InputStream input = resolver.openInputStream(uri);
            if (input == null) throw new IOException("The storage provider could not open a file for reading.");
            return input;
        } catch (RuntimeException failure) { throw problem("Cannot read a project file", failure); }
    }

    OutputStream openOutput(Uri uri) throws IOException {
        checkInterrupted();
        try {
            OutputStream output = resolver.openOutputStream(uri, "wt");
            if (output == null) throw new IOException("The storage provider could not open a file for writing.");
            return output;
        } catch (RuntimeException failure) { throw problem("Cannot write a project file", failure); }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Project saving was paused. Originals and recovery files are retained.");
    }

    static byte[] readBytes(InputStream input) throws IOException {
        return readBytes(input, null);
    }

    static byte[] readBytes(InputStream input, byte[] reference) throws IOException {
        return readBytes(input, reference, false);
    }

    static boolean matchesBytes(InputStream input, byte[] expected) throws IOException {
        return readBytes(input, expected, true) == expected;
    }

    private static byte[] readBytes(InputStream input, byte[] reference, boolean compareOnly) throws IOException {
        try (InputStream owned = input) {
            int blockSize = compareOnly ? Math.max(1, Math.min(JSON_BLOCK, reference.length)) : JSON_BLOCK;
            byte[] buffer = new byte[blockSize];
            byte[] expected = reference == null ? null : new byte[blockSize];
            int matched = 0;
            int count;
            while ((count = readBlock(owned, buffer)) > 0) {
                if (matched + count > JSON_LIMIT) throw new IOException("The JSON file exceeds this beta's 32 MB limit.");
                if (reference != null && matched + count <= reference.length) {
                    System.arraycopy(reference, matched, expected, 0, count);
                    if (count < blockSize) System.arraycopy(buffer, count, expected, count, blockSize - count);
                    if (Arrays.equals(buffer, expected)) {
                        matched += count;
                        if (count < blockSize) break;
                        continue;
                    }
                }
                if (compareOnly) return null;
                return collectBytes(owned, reference, matched, buffer, count);
            }
            if (reference == null) return new byte[0];
            if (matched == reference.length) return reference;
            return compareOnly ? null : Arrays.copyOf(reference, matched);
        }
    }

    private static int readBlock(InputStream input, byte[] buffer) throws IOException {
        int count = 0;
        while (count < buffer.length) {
            int read = input.read(buffer, count, buffer.length - count);
            checkInterrupted();
            if (read < 0) break;
            if (read == 0) throw new IOException("The project reader stopped returning data before reaching the end.");
            count += read;
        }
        return count;
    }

    private static byte[] collectBytes(InputStream input, byte[] reference, int matched, byte[] block, int count)
            throws IOException {
        if (matched == 0 && count < block.length) return Arrays.copyOf(block, count);
        List<byte[]> fullBlocks = new ArrayList<>();
        int length = matched;
        while (count == block.length) {
            fullBlocks.add(block);
            length += count;
            block = new byte[JSON_BLOCK];
            count = readBlock(input, block);
            if (length + count > JSON_LIMIT) throw new IOException("The JSON file exceeds this beta's 32 MB limit.");
        }
        if (matched == 0 && count == 0 && fullBlocks.size() == 1) return fullBlocks.get(0);
        byte[] result = new byte[length + count];
        if (matched > 0) System.arraycopy(reference, 0, result, 0, matched);
        int offset = matched;
        for (byte[] part : fullBlocks) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        System.arraycopy(block, 0, result, length, count);
        return result;
    }

    private static String digestText(String text) throws IOException {
        return digestBytes(ProjectJson.encode(text));
    }

    private static String digestBytes(byte[] input) throws IOException {
        checkInterrupted();
        byte[] result = ProjectArchive.sha256().digest(input);
        checkInterrupted();
        return ProjectArchive.hex(result);
    }

    static Digest digest(InputStream input) throws IOException {
        return digest(input, Long.MAX_VALUE);
    }

    static Digest digest(InputStream input, long limit) throws IOException {
        try (InputStream owned = input) {
            MessageDigest sha = ProjectArchive.sha256();
            byte[] buffer = new byte[64 * 1024];
            long bytes = 0;
            int count;
            while ((count = owned.read(buffer)) != -1) {
                checkInterrupted();
                if (count > limit - bytes) throw new IOException("The original is larger than its verified size.");
                sha.update(buffer, 0, count);
                bytes += count;
            }
            return new Digest(bytes, ProjectArchive.hex(sha.digest()));
        }
    }

    private void validateCapture(Uri project, String entryId, String kind, File file,
                                 long startedAt, long endedAt) throws IOException {
        if (project == null || entryId == null || entryId.trim().isEmpty()) throw new IOException("Choose a project before recording.");
        extension(kind);
        validatePendingFile(file);
        if (startedAt < 0 || endedAt < startedAt) throw new IOException("Capture start and end times are inconsistent.");
    }

    private void validatePendingFile(File file) throws IOException {
        if (file == null || !pendingDirectory.getCanonicalFile().equals(file.getCanonicalFile().getParentFile())
                || !file.getName().startsWith("capture-")) {
            throw new IOException("The capture file is outside Fieldnote's pending storage.");
        }
    }

    private void ensurePendingDirectory() throws IOException {
        if (!pendingDirectory.isDirectory() && !pendingDirectory.mkdirs()) throw new IOException("There is no space for a pending capture on this phone.");
    }

    private static File[] listRecoveryFiles(File directory, FileFilter filter) throws IOException {
        try {
            File[] files = directory.listFiles(filter);
            if (files != null) return files;
            if (Files.notExists(directory.toPath())) return new File[0];
        } catch (SecurityException denied) {
            throw new IOException("Cannot inspect " + directory.getName() + " on this phone.", denied);
        }
        throw new IOException("Cannot inspect " + directory.getName() + " on this phone.");
    }

    private File[] pendingFiles() throws IOException {
        return listRecoveryFiles(pendingDirectory, file -> file.getName().startsWith("capture-"));
    }

    private File[] journalFiles() throws IOException { return journalFiles(pendingFiles()); }

    private File[] journalFiles(File[] files) {
        Map<String, File> bases = new LinkedHashMap<>();
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(".json") && !name.endsWith(".json.bak")) continue;
            if (name.endsWith(".bak")) name = name.substring(0, name.length() - 4);
            bases.put(name, new File(pendingDirectory, name));
        }
        return bases.values().toArray(new File[0]);
    }

    private File journalFile(File media) { return new File(pendingDirectory, media.getName() + ".json"); }

    private void clearPending(File media) {
        synchronized (CAPTURE_LOCK) {
            ACTIVE_CAPTURES.remove(media.getName());
            // Destination and index have already been verified, or this capture is empty.
            if (media.exists() && !media.delete()) {
                lastError = "The project is saved, but an extra temporary copy remains on this phone.";
                return;
            }
            new AtomicFile(journalFile(media)).delete();
        }
    }

    private Uri preferenceUri(String key) {
        String value = preferences.getString(key, null);
        return value == null || value.isEmpty() ? null : Uri.parse(value);
    }

    private void setPreferenceUri(String key, Uri uri) {
        SharedPreferences.Editor editor = preferences.edit();
        if (uri == null) editor.remove(key); else editor.putString(key, uri.toString());
        editor.apply();
    }

    private IOException problem(String message, Throwable cause) {
        lastError = message + ".";
        return new IOException(lastError, cause);
    }

    private static String folderName(String name) throws IOException {
        if (name == null) throw new IOException("Enter a project name.");
        String clean = name.trim();
        if (clean.isEmpty() || clean.length() > MAX_PROJECT_NAME || clean.equals(".") || clean.equals("..")
                || clean.matches(".*[\\\\/:*?\"<>|\\p{Cntrl}].*") || clean.endsWith(".")) {
            throw new IOException("Use a project name of 1–100 characters without slashes or filename punctuation.");
        }
        return clean;
    }

    static String mediaFilename(String path) throws IOException {
        if (path == null || !path.startsWith("media/")) throw new IOException("Media paths must be relative to the project's media folder.");
        String name = path.substring(6);
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("/") || name.contains("\\")
                || name.indexOf('\0') >= 0) throw new IOException("An unsafe relative media path was rejected.");
        return name;
    }

    private static String captureId(File file) {
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String extension(String kind) throws IOException {
        if ("audio".equals(kind)) return ".m4a";
        if ("photo".equals(kind)) return ".jpg";
        if ("video".equals(kind)) return ".mp4";
        throw new IOException("Unsupported media type.");
    }

    private static String iso(long milliseconds) { return Instant.ofEpochMilli(milliseconds).toString(); }

    private static long parseInstant(String value) throws IOException {
        try { return ProjectTime.parse(value).toEpochMilli(); }
        catch (RuntimeException invalid) { throw new IOException("The project contains an invalid capture timestamp.", invalid); }
    }

    private static JSONObject copy(JSONObject object) throws JSONException { return new JSONObject(object.toString()); }

    static final class Document {
        final Uri uri;
        final String name;
        final String mime;
        Document(Uri uri, String name, String mime) { this.uri = uri; this.name = name; this.mime = mime; }
        boolean isDirectory() { return DocumentsContract.Document.MIME_TYPE_DIR.equals(mime); }
    }

    static final class Digest {
        final long bytes;
        final String hex;
        Digest(long bytes, String hex) { this.bytes = bytes; this.hex = hex; }
        @Override public boolean equals(Object object) {
            return object instanceof Digest && bytes == ((Digest) object).bytes && hex.equals(((Digest) object).hex);
        }
        @Override public int hashCode() { return Long.hashCode(bytes) * 31 + hex.hashCode(); }
    }
}

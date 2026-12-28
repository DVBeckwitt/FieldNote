import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createInitialState, createProject, addCapture, getProject, projectManifest,
  formatFilename, restoreState, readSavedState, keepsCaptures, folderPreview,
} from './model.js';

const now = new Date('2026-11-05T16:00:00.000Z');
function emptyState() {
  const state = createInitialState(now);
  state.currentProjectId = state.projects[1].id;
  return state;
}

test('each hold/release creates a separate timestamped capture and entry', () => {
  const state = emptyState();
  const first = addCapture(state, {
    kind: 'audio', startedAt: '2026-11-05T16:00:00.100Z', endedAt: '2026-11-05T16:00:01.200Z',
  });
  const second = addCapture(state, {
    kind: 'audio', startedAt: '2026-11-05T16:00:01.300Z', endedAt: '2026-11-05T16:00:04.000Z',
  });
  assert.equal(getProject(state).entries.length, 2);
  assert.notEqual(first.entry.id, second.entry.id);
  assert.notEqual(first.media.filename, second.media.filename);
  assert.equal(first.media.durationMs, 1100);
  assert.equal(first.media.startedAt, '2026-11-05T16:00:00.100Z');
  assert.equal(second.media.endedAt, '2026-11-05T16:00:04.000Z');
});

test('attaching narration preserves the original photo time and original file', () => {
  const state = emptyState();
  const photo = addCapture(state, { kind: 'photo', startedAt: '2026-11-05T16:00:00Z' });
  const originalPhoto = structuredClone(photo.media);
  const recording = addCapture(state, {
    kind: 'audio', startedAt: '2026-11-05T17:10:00Z', endedAt: '2026-11-05T17:10:18Z',
    entryId: photo.entry.id,
  });
  assert.equal(getProject(state).entries.length, 1);
  assert.equal(photo.entry.media.length, 2);
  assert.deepEqual(photo.entry.media[0], originalPhoto);
  assert.equal(recording.entry.createdAt, '2026-11-05T16:00:00.000Z');
  assert.equal(recording.media.startedAt, '2026-11-05T17:10:00.000Z');
});

test('captures and attachments remain isolated to the selected project', () => {
  const state = createInitialState(now);
  const original = structuredClone(getProject(state));
  const next = createProject(state, { name: 'New study', folder: 'SD card/Research', now });
  assert.equal(next.folder, 'SD card/Research/New study');
  assert.equal(state.defaultFolder, 'Documents/Fieldnote');
  addCapture(state, { kind: 'video', startedAt: now });
  assert.equal(next.entries.length, 1);
  assert.deepEqual(state.projects[0], original);
  assert.throws(() => addCapture(state, {
    kind: 'audio', startedAt: now, entryId: original.entries[0].id,
  }), /current project/);
});

test('same-millisecond captures have unique names and encode UTC start time', () => {
  const state = emptyState();
  const filenames = Array.from({ length: 30 }, () => addCapture(state, {
    kind: 'audio', startedAt: now, endedAt: now,
  }).media.filename);
  assert.equal(new Set(filenames).size, 30);
  assert.match(filenames[0], /^audio_20261105T160000-000Z_/);
  assert.match(formatFilename('photo', now, 'media-one'), /\.jpg$/);
  assert.throws(() => formatFilename('unknown', now, 'media-one'), /Unsupported/);
});

test('restoration round-trips state and safely recovers from invalid saved data', () => {
  const state = createInitialState(now);
  assert.deepEqual(restoreState(JSON.stringify(state)), state);
  assert.deepEqual(readSavedState(JSON.stringify(state)), state);
  assert.notEqual(restoreState(state), state);
  for (const invalid of [null, '{bad json', '{}', '{"schemaVersion":99}', { projects: null }]) {
    assert.equal(readSavedState(invalid), null);
    assert.equal(restoreState(invalid).schemaVersion, 1);
    assert.equal(restoreState(invalid).projects.length, 2);
  }
  const broken = structuredClone(state);
  broken.projects[0].entries[0].media[0].durationMs = -1;
  assert.notEqual(restoreState(broken).projects[0].id, broken.projects[0].id);
});

test('refresh accepts new captures but detects a concurrent replacement of a project, entry or attachment', () => {
  const local = createInitialState(now);
  const next = structuredClone(local);
  const entryId = getProject(local).entries[0].id;
  addCapture(next, { kind: 'photo', startedAt: now });
  addCapture(next, { kind: 'audio', startedAt: now, entryId });
  createProject(next, { name: 'Observations', now });
  assert.equal(keepsCaptures(next, local), true);
  assert.equal(keepsCaptures(local, next), false);
  const concurrent = structuredClone(local);
  addCapture(concurrent, { kind: 'audio', startedAt: now, entryId });
  assert.equal(keepsCaptures(next, concurrent), false);
  const replacement = structuredClone(local);
  replacement.projects[0].entries[0].id = 'another-entry';
  assert.equal(keepsCaptures(replacement, local), false);
  assert.equal(keepsCaptures(createInitialState(now), local), false);
});

test('capture and restoration reject malformed media kinds and non-text entry titles', () => {
  const state = createInitialState(now);
  assert.throws(() => formatFilename(['audio'], now, 'one'), /Unsupported media kind/);
  assert.throws(() => addCapture(state, { kind: ['audio'], startedAt: now }), /Unsupported media kind/);
  assert.equal(getProject(state).entries.length, 3);
  const entry = getProject(state).entries[0];
  entry.media[0].kind = ['audio'];
  assert.equal(readSavedState(state), null);
  entry.media[0].kind = 'audio';
  entry.title = { toString: null };
  assert.equal(readSavedState(state), null);
});

test('a damaged optional storage label does not lose an otherwise valid notebook', () => {
  const state = createInitialState(now);
  const project = getProject(state);
  const folder = project.storageRoot;
  project.storageRoot = { invalid: true };
  for (const input of [state, JSON.stringify(state)]) {
    const restored = getProject(restoreState(input));
    assert.equal(restored.storageRoot, folder);
    assert.equal(restored.id, project.id);
    assert.deepEqual(restored.entries, project.entries);
    assert.notEqual(restored.entries[0], project.entries[0]);
  }
  assert.deepEqual(project.storageRoot, { invalid: true });
});

test('a root folder stays consistent with the project path after restoration', () => {
  const state = emptyState();
  const root = createProject(state, { name: 'Survey', folder: '/', now });
  assert.equal(root.folder, '/Survey');
  assert.equal(root.storageRoot, '/');
  assert.throws(() => createProject(state, { name: 'Survey', folder: '///', now }), /already/);
  root.storageRoot = '';
  assert.equal(getProject(restoreState(JSON.stringify(state))).storageRoot, '/');
});

test('manifest is portable, preserves links and declares missing simulated binaries', () => {
  const state = createInitialState(now);
  const project = getProject(state);
  const manifest = projectManifest(project);
  assert.equal(manifest.prototype, true);
  assert.equal(manifest.entries[1].media.length, 2);
  assert.ok(manifest.entries.every((entry) => entry.media.every((media) =>
    media.path.startsWith('media/') && media.simulated && !media.metadata.binaryAvailable)));
  assert.equal(JSON.stringify(manifest).includes('Documents/Fieldnote'), false);
  manifest.entries[0].media[0].metadata.location.status = 'changed';
  assert.equal(project.entries[0].media[0].metadata.location.status, 'simulated');
});

test('the folder preview counts linked media and keeps the newest four in stable capture order', () => {
  const state = emptyState();
  const project = getProject(state);
  assert.deepEqual(folderPreview(project), { count: 0, recent: [] });
  for (const [i, minute] of [5, 2, 7, 7, 3, 9, 1, 7, 8].entries()) {
    addCapture(state, {
      kind: 'photo', startedAt: new Date(now.getTime() + minute * 60_000),
      entryId: i % 2 ? project.entries[0].id : null,
    });
  }
  const before = structuredClone(project);
  const files = project.entries.flatMap(entry => entry.media);
  const sorted = files.sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt));
  assert.deepEqual(folderPreview(project), { count: files.length, recent: sorted.slice(0, 4) });
  assert.deepEqual(project, before);
});

test('invalid times, duplicate folders, and empty names do not mutate state', () => {
  const state = emptyState();
  const before = structuredClone(state);
  assert.throws(() => addCapture(state, {
    kind: 'audio', startedAt: '2026-11-05T16:00:00Z', endedAt: '2026-11-05T15:59:59Z',
  }), /before/);
  assert.throws(() => createProject(state, { name: '', now }), /name/);
  assert.throws(() => createProject(state, { name: 'Optical bench', now }), /already/);
  assert.deepEqual(state, before);
});

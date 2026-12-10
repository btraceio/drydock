package app.drydock.tasks;

import app.drydock.domain.RepositoryId;
import app.drydock.process.OwnerOnlyFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Acceptance fixtures for the single-writer {@link TaskStore}'s mutation
 * semantics (T05c, D2/D6/P1): the real production behavior over real files
 * under {@code @TempDir} -- no mocking framework, no faked state. Covers
 * lossless round-trips, external-edit freshness, failed-write and
 * guard-conflict refusals, listener unsubscribe, the distinct
 * missing/duplicate/broken refusals, and publish-only-committed. The
 * concurrency half of the matrix (concurrent creates, two instances on one
 * root, queue timeout, flush/close) lives in
 * {@link TaskStoreConcurrencyTest}; test-local guards are hand-written
 * implementations of the {@code UnsavedContentGuard} seam, not mocks.
 */
class TaskStoreTest {

    private static final String REPO_A = "11111111-1111-1111-1111-111111111111";
    private static final String REPO_B = "22222222-2222-2222-2222-222222222222";

    @TempDir
    Path root;

    private TaskStore store() {
        return new TaskStore(root);
    }

    private void writeTask(String repo, String stem, String text) throws IOException {
        Files.createDirectories(root.resolve(repo));
        Files.writeString(root.resolve(repo).resolve(stem + ".md"), text, StandardCharsets.UTF_8);
    }

    private String readTask(String repo, String stem) throws IOException {
        return Files.readString(root.resolve(repo).resolve(stem + ".md"), StandardCharsets.UTF_8);
    }

    private TaskDocument parse(String repo, TaskId id) throws IOException, TaskFormatException {
        return TaskFileReader.parse(id, RepositoryId.of(repo), readTask(repo, id.text()), null).document();
    }

    /** A status-only update; every other Updates field stays null (unchanged). */
    private static TaskFilePatch.Updates status(TaskStatus status) {
        return new TaskFilePatch.Updates(null, status, null, null, null, null);
    }

    private static String validTask(String title) {
        return "---\ntitle: \"" + title + "\"\nstatus: open\ndone_by: human\nafter: []\nsessions: []\n---\nBody.\n";
    }

    /** A create with a priority stores it named; Unprioritized stores as unset. */
    @Test
    void createStoresNamedPriorityAndTreatsUnprioritizedAsUnset() throws Exception {
        TaskStore store = store();
        RepositoryId repo = RepositoryId.of(REPO_A);
        TaskDocument named = store.create(repo, "Prioritized work", List.of(), Optional.of(TaskPriority.HIGH));
        assertEquals(Optional.of(TaskPriority.HIGH), parse(REPO_A, named.id()).priority());
        assertTrue(readTask(REPO_A, named.id().text()).contains("priority: High\n"),
                "the front matter carries the Jira name verbatim");

        TaskDocument unprioritized = store.create(repo, "Unprioritized work", List.of(),
                Optional.of(TaskPriority.UNPRIORITIZED));
        assertEquals(Optional.empty(), parse(REPO_A, unprioritized.id()).priority());
        assertFalse(readTask(REPO_A, unprioritized.id().text()).contains("priority"),
                "the canonical new file never stores the explicit Unprioritized");
    }

    @Test
    void movingToDoneStampsDoneAtAndOtherUpdatesLeaveIt() throws Exception {
        writeTask(REPO_A, "stamp-task", validTask("Stamp task"));
        TaskId id = TaskId.of("stamp-task");
        TaskStore store = store();

        store.update(id, status(TaskStatus.REVIEW));
        assertEquals(Optional.empty(), parse(REPO_A, id).doneAt(), "review is not done");

        Instant before = Instant.now();
        store.update(id, status(TaskStatus.DONE));
        Instant after = Instant.now();
        Instant stamped = parse(REPO_A, id).doneAt().orElseThrow();
        assertFalse(stamped.isBefore(before) || stamped.isAfter(after), "stamped with the update's instant");

        store.update(id, new TaskFilePatch.Updates("Renamed", TaskStatus.DONE, null, null, null, null));
        assertEquals(Optional.of(stamped), parse(REPO_A, id).doneAt(), "already done: no new date");

        store.update(id, status(TaskStatus.OPEN));
        assertEquals(Optional.of(stamped), parse(REPO_A, id).doneAt(), "reopening keeps the old date");
        store.close();
    }

    @Test
    void stampDoneKeepsACallerSuppliedDate() {
        TaskDocument open = new TaskDocument(TaskId.of("t"), RepositoryId.of(REPO_A), "T", TaskStatus.OPEN,
                DoneBy.HUMAN, Optional.empty(), List.of(), List.of(), "", "");
        Instant now = Instant.parse("2026-11-13T12:00:00Z");
        Instant own = Instant.parse("2026-11-01T08:00:00Z");
        assertEquals(now, TaskStore.stampDone(open, status(TaskStatus.DONE), now).doneAt());
        assertEquals(own, TaskStore.stampDone(open, status(TaskStatus.DONE).withDoneAt(own), now).doneAt());
        assertEquals(null, TaskStore.stampDone(open, status(TaskStatus.REVIEW), now).doneAt());
    }

    /** 2: status+note round-trip keeps unknown metadata byte for byte. */
    @Test
    void updateAndNoteRoundTripPreserveUnknownMetadata() throws Exception {
        String unknown = "extra:\n  nested: {a: 1, b: [x, y]}";
        writeTask(REPO_A, "round-trip-one", "---\ntitle: \"Round trip task\"\n# front matter comment\n"
                + "status: open\ndone_by: human\ncreated: 2026-10-30T10:00:00Z\nafter: []\n"
                + "sessions: [\"sess-alpha\"]\n" + unknown + "\n---\nBody line one.\n\n## Session notes\n");
        TaskId id = TaskId.of("round-trip-one");
        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());
        TaskDocument updated = store.update(id, status(TaskStatus.REVIEW));
        store.appendNote(id, "Marked for review");
        TaskDocument reread = parse(REPO_A, id);
        assertEquals(TaskStatus.REVIEW, updated.status());
        assertEquals(TaskStatus.REVIEW, reread.status());
        assertTrue(reread.rawBody().contains("Marked for review"));
        assertTrue(reread.rawFrontMatter().contains(unknown), "unknown nested key byte-identical");
        assertTrue(reread.rawFrontMatter().contains("# front matter comment"));
        assertEquals("Round trip task", reread.title());
        assertTrue(publishes.get() >= 2, "both committed mutations published");
        store.close();
    }

    /** 3: an edit made between mutations is applied to the fresh disk bytes. */
    @Test
    void externalEditIsAppliedToFreshBytes() throws Exception {
        TaskStore store = store();
        TaskDocument created = store.create(RepositoryId.of(REPO_A), "Original title", List.of());
        writeTask(REPO_A, created.id().text(), "---\ntitle: \"Externally edited title\"\nstatus: open\n"
                + "done_by: human\nafter: []\nsessions: []\nexternal_key: keep me\n"
                + "---\nEdited body externally.\n");
        store.update(created.id(), status(TaskStatus.DONE));
        TaskDocument fresh = parse(REPO_A, created.id());
        assertEquals(TaskStatus.DONE, fresh.status());
        assertEquals("Externally edited title", fresh.title(), "fresh disk bytes, not a cached parse");
        assertTrue(fresh.rawFrontMatter().contains("external_key: keep me"));
        store.close();
    }

    /** 4: a write that fails leaves the file untouched and publishes nothing. */
    @Test
    void failedWriteIntoReadOnlyDirectoryPublishesNothing() throws Exception {
        writeTask(REPO_A, "read-only-task", validTask("Read only task"));
        TaskId id = TaskId.of("read-only-task");
        String before = readTask(REPO_A, id.text());
        Path repoDir = root.resolve(REPO_A);
        assumeTrue(OwnerOnlyFiles.posix(repoDir), "makes a directory read-only through POSIX permissions");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(repoDir);
        Set<PosixFilePermission> readOnly = new HashSet<>(original);
        assertTrue(readOnly.remove(PosixFilePermission.OWNER_WRITE));
        Files.setPosixFilePermissions(repoDir, readOnly);
        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());
        try {
            assertThrows(TaskStore.TaskStoreException.class, () -> store.update(id, status(TaskStatus.DONE)));
            assertEquals(before, readTask(REPO_A, id.text()), "the failed write touched nothing");
            assertEquals(0, publishes.get(), "a failed write publishes no snapshot");
        } finally {
            Files.setPosixFilePermissions(repoDir, original);
            store.close();
        }
    }

    /** 5: a conflicting test-local guard blocks update and create, publishes nothing. */
    @Test
    void guardConflictBlocksMutationsVisibly() throws Exception {
        writeTask(REPO_A, "conflict-task", validTask("Conflict task"));
        TaskId id = TaskId.of("conflict-task");
        String before = readTask(REPO_A, id.text());
        TaskStore store = new TaskStore(root, file -> file.getFileName().toString().contains("conflict-task"));
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());
        TaskStore.TaskStoreException updateFailure = assertThrows(TaskStore.TaskStoreException.class,
                () -> store.update(id, status(TaskStatus.DONE)));
        assertTrue(updateFailure.getMessage().contains("unsaved changes"));
        TaskStore.TaskStoreException createFailure = assertThrows(TaskStore.TaskStoreException.class,
                () -> store.create(RepositoryId.of(REPO_A), "Conflict task", List.of()));
        assertTrue(createFailure.getMessage().contains("unsaved changes"));
        assertEquals(before, readTask(REPO_A, id.text()), "the conflicted update touched no file");
        assertEquals(0, publishes.get(), "a conflicted mutation publishes no snapshot");
        store.close();
    }

    /** 8: an unsubscribed listener receives no further committed snapshots. */
    @Test
    void unsubscribedListenerStopsReceivingSnapshots() throws Exception {
        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        Runnable unsubscribe = store.addListener(snapshot -> publishes.incrementAndGet());
        store.create(RepositoryId.of(REPO_A), "First task", List.of());
        unsubscribe.run();
        TaskDocument second = store.create(RepositoryId.of(REPO_A), "Second task", List.of());
        store.appendNote(second.id(), "still committed, unheard");
        assertEquals(1, publishes.get(), "nothing published after unsubscribe");
        assertEquals(2, TaskFiles.scan(root).byId().size(), "the store kept committing regardless");
        store.close();
    }

    /** 9: missing, duplicate and broken ids refuse with their own distinct messages. */
    @Test
    void missingDuplicateAndBrokenIdsRefuseDistinctly() throws Exception {
        writeTask(REPO_A, "dup-task", validTask("Duplicate task"));
        writeTask(REPO_B, "dup-task", validTask("Duplicate task"));
        writeTask(REPO_A, "broken-one", "---\ntitle: \"Broken task\"\nstatus: no-such-status\n---\nBody.\n");
        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());
        TaskStore.TaskStoreException missing = assertThrows(TaskStore.TaskStoreException.class,
                () -> store.update(TaskId.of("no-such-task"), status(TaskStatus.DONE)));
        assertTrue(missing.getMessage().contains("No task with id 'no-such-task'"));
        TaskStore.TaskStoreException duplicate = assertThrows(TaskStore.TaskStoreException.class,
                () -> store.update(TaskId.of("dup-task"), status(TaskStatus.DONE)));
        assertTrue(duplicate.getMessage().contains("claimed by more than one file"));
        TaskStore.TaskStoreException broken = assertThrows(TaskStore.TaskStoreException.class,
                () -> store.update(TaskId.of("broken-one"), status(TaskStatus.DONE)));
        assertTrue(broken.getMessage().contains("cannot be read"));
        assertEquals(0, publishes.get(), "a refused mutation publishes no snapshot");
        store.close();
    }

    /** 10: listeners see exactly the committed snapshots; failures publish nothing. */
    @Test
    void onlyCommittedSnapshotsArePublished() throws Exception {
        TaskStore store = store();
        List<TaskSnapshot> received = Collections.synchronizedList(new ArrayList<>());
        store.addListener(received::add);
        TaskDocument task = store.create(RepositoryId.of(REPO_A), "Publish task", List.of());
        assertThrows(TaskStore.TaskStoreException.class,
                () -> store.update(TaskId.of("missing-id"), status(TaskStatus.DONE)));
        store.update(task.id(), status(TaskStatus.STARTED));
        store.appendNote(task.id(), "one committed note");
        assertEquals(3, received.size(), "one publish per committed mutation, none for the failure");
        for (TaskSnapshot snapshot : received) {
            assertEquals(TaskFiles.scan(root).byId().keySet(), snapshot.byId().keySet(),
                    "every published snapshot is a full committed scan");
        }
        TaskDocument last = received.get(2).byId().get(task.id());
        assertEquals(TaskStatus.STARTED, last.status());
        assertTrue(last.rawBody().contains("one committed note"));
        store.close();
    }

    @Test
    void addMirrorAppendsOnceAndKeepsEveryOtherByte() throws Exception {
        String source = "---\ntitle: Mirror me\nstatus: open   # note\nextra: keep\n---\nBody stays.\n";
        writeTask(REPO_A, "mirror-me-a1b2", source);
        TaskId id = TaskId.of("mirror-me-a1b2");
        String github = "https://github.com/o/r/issues/12";
        String jira = "https://acme.atlassian.net/browse/PROJ-7";
        try (TaskStore store = store()) {
            assertEquals(List.of(github), store.addMirror(id, github).mirrors());
            assertEquals(List.of(github, jira), store.addMirror(id, jira).mirrors());
            assertEquals(List.of(github, jira), store.addMirror(id, github).mirrors(), "a known address is not added twice");
            assertThrows(IllegalArgumentException.class, () -> store.addMirror(id, " "));
        }
        assertEquals(source.replace("extra: keep\n", "extra: keep\nmirrors: [\"" + github + "\", \"" + jira + "\"]\n"),
                readTask(REPO_A, "mirror-me-a1b2"));
    }

    /** 11: a move relocates the file, keeps every byte, and publishes the moved snapshot. */
    @Test
    void moveRelocatesTheFileKeepingEveryByte() throws Exception {
        String source = "---\ntitle: Moved task\nstatus: open\nextra: keep\nsessions: []\n---\nBody stays.\n";
        writeTask(REPO_A, "moved-task-a1b2", source);
        TaskId id = TaskId.of("moved-task-a1b2");
        TaskStore store = store();
        List<TaskSnapshot> received = Collections.synchronizedList(new ArrayList<>());
        store.addListener(received::add);

        TaskDocument moved = store.move(id, RepositoryId.of(REPO_B));

        assertEquals(RepositoryId.of(REPO_B), moved.repository());
        assertEquals("Moved task", moved.title());
        assertEquals(source, readTask(REPO_B, "moved-task-a1b2"), "the move carried every byte");
        assertFalse(Files.exists(root.resolve(REPO_A).resolve("moved-task-a1b2.md")),
                "the move left no copy behind");
        assertEquals(1, received.size(), "a committed move publishes one snapshot");
        assertEquals(RepositoryId.of(REPO_B), received.get(0).byId().get(id).repository());
        assertEquals(RepositoryId.of(REPO_B), TaskFiles.scan(root).byId().get(id).repository());
        store.close();
    }

    /** 12: a move to the task's own repository is a no-op publishing nothing. */
    @Test
    void moveWithinTheSameRepositoryChangesNothing() throws Exception {
        writeTask(REPO_A, "stay-put-a1b2", validTask("Stay put"));
        TaskId id = TaskId.of("stay-put-a1b2");
        String before = readTask(REPO_A, "stay-put-a1b2");
        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());

        assertEquals(RepositoryId.of(REPO_A), store.move(id, RepositoryId.of(REPO_A)).repository());

        assertEquals(before, readTask(REPO_A, "stay-put-a1b2"), "the no-op touched no file");
        assertEquals(0, publishes.get(), "a no-op publishes no snapshot");
        store.close();
    }

    /** 13: a move refuses visibly on an unsaved source and on a missing id -- publishing
      * nothing and moving nothing. An occupied target cannot arise through a healthy
      * store's own scan (a same-stem file in the target directory makes the locate
      * refusal fire first), so the move's own existence check is a defensive backstop
      * no fixture reaches; it stays in production for a file placed between the
      * in-lock scan and the move by something outside the store's writer protocol. */
    @Test
    void moveRefusalsAreVisibleAndTouchNothing() throws Exception {
        writeTask(REPO_A, "guarded-task-a1b2", validTask("Guarded task"));
        TaskId guarded = TaskId.of("guarded-task-a1b2");
        TaskStore guardedStore = new TaskStore(root,
                file -> file.getFileName().toString().startsWith("guarded-task"));
        TaskStore.TaskStoreException sourceConflict = assertThrows(TaskStore.TaskStoreException.class,
                () -> guardedStore.move(guarded, RepositoryId.of(REPO_B)));
        assertTrue(sourceConflict.getMessage().contains("unsaved changes"));
        guardedStore.close();

        TaskStore store = store();
        AtomicInteger publishes = new AtomicInteger();
        store.addListener(snapshot -> publishes.incrementAndGet());
        assertThrows(TaskStore.TaskStoreException.class,
                () -> store.move(TaskId.of("no-such-task"), RepositoryId.of(REPO_B)));
        assertEquals(0, publishes.get(), "a refused move publishes no snapshot");
        try (var entries = Files.list(root.resolve(REPO_A))) {
            assertEquals(1, entries.count(), "the refused move moved nothing");
        }
        store.close();
    }
}

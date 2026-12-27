package in.CodeSentinel.CodeSentinel_AI.indexing;

import in.CodeSentinel.CodeSentinel_AI.github.GitHubCompareFile;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Part 11: which files an incremental re-index touches. */
class IncrementalPlanTest {

    static GitHubCompareFile f(String name, String status, String previous) {
        return new GitHubCompareFile(name, status, previous, "sha-" + name);
    }

    @Test
    void onlyChangedIndexableFilesAreIndexedAndDeletedOrRenamedPathsAreRemoved() {
        // AI/RAG fix issue 2: "indexable" is the shared IndexableFiles policy (was: .java only). A .png is not
        // indexable, so it plays the role README.md played before.
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(
                f("src/A.java", "modified", null),
                f("src/B.java", "added", null),
                f("src/C.java", "removed", null),
                f("src/New.java", "renamed", "src/Old.java"),
                f("src/Kept.java", "renamed", "src/Kept.txt"),
                f("src/Gone.txt", "renamed", "src/Gone.java"),
                f("docs/logo.png", "modified", null),
                f("src/D.java", "unchanged", null),
                f("src/E.java", "copied", null)));
        assertEquals(List.of("src/A.java", "src/B.java", "src/New.java", "src/Kept.java", "src/E.java"),
                p.toIndex().stream().map(GitHubCompareFile::filename).toList());
        assertEquals(List.of("src/A.java", "src/B.java", "src/C.java", "src/Old.java", "src/New.java", "src/Kept.java",
                "src/Gone.java", "src/E.java"), p.touchedPaths());
    }

    @Test
    void nonIndexableChangesTouchNothing() {
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(f("docs/x.png", "modified", null),
                f("package-lock.json", "modified", null), f(".env", "modified", null),
                f("src/test/java/ATest.java", "modified", null)));
        assertTrue(p.toIndex().isEmpty() && p.touchedPaths().isEmpty());
    }

    @Test
    void docsBuildAndConfigChangesAreIndexedToo() {
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(f("docs/x.md", "modified", null),
                f("pom.xml", "modified", null), f("src/main/resources/application.yml", "added", null),
                f("README.md", "removed", null)));
        assertEquals(List.of("docs/x.md", "pom.xml", "src/main/resources/application.yml"),
                p.toIndex().stream().map(GitHubCompareFile::filename).toList());
        assertEquals(List.of("docs/x.md", "pom.xml", "src/main/resources/application.yml", "README.md"),
                p.touchedPaths());
    }

    @Test
    void testSourcesFollowIncludeTests() {
        List<GitHubCompareFile> changed = List.of(f("src/test/java/ATest.java", "modified", null));
        assertTrue(IncrementalIndexer.plan(changed, new IndexableFiles(false, 1000)).toIndex().isEmpty());
        assertEquals(List.of("src/test/java/ATest.java"),
                IncrementalIndexer.plan(changed, new IndexableFiles(true, 1000)).touchedPaths());
    }

    @Test
    void webhookJobsAreIncrementalUntilTheyFallBack() {
        IndexJob manual = new IndexJob(1L, 7L);
        assertFalse(manual.isIncremental());
        assertFalse(manual.isWebhookTriggered());
        assertEquals(IndexJob.MODE_FULL, manual.getMode());
        IndexJob hook = IndexJob.incremental(1L, 7L, "a".repeat(40));
        assertTrue(hook.isIncremental() && hook.isWebhookTriggered());
        assertEquals("a".repeat(40), hook.getBaseSha());
        hook.switchToFull();
        assertFalse(hook.isIncremental());
        assertTrue(hook.isWebhookTriggered(), "still a webhook job: the repository must stay READY on failure");
        hook.setRemovedFiles(-3);
        assertEquals(0, hook.getRemovedFiles());
    }

    @Test
    void changedStatusIsIndexedAndRemovedNonIndexableFilesAreIgnored() {
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(
                f("src/F.java", "changed", null),
                f("docs/old.png", "removed", null)));
        assertEquals(List.of("src/F.java"), p.toIndex().stream().map(GitHubCompareFile::filename).toList());
        assertEquals(List.of("src/F.java"), p.touchedPaths());
    }

    @Test
    void aRenameWithoutItsPreviousFilenameIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("src/New.java", "renamed", null))));
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("src/New.java", "renamed", "  "))));
        // Even a non-Java rename must say where it came from: the old path might have been Java.
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("notes.txt", "renamed", null))));
    }

    @Test
    void unknownOrMissingStatusesAndEntriesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("src/A.java", "mystery", null))));
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("README.md", "mystery", null))), "unknown even for non-Java");
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(f("src/A.java", null, null))));
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(Arrays.asList(f("src/A.java", "modified", null), null)));
        assertThrows(IllegalArgumentException.class, () -> IncrementalIndexer.plan(null));
    }

    @Test
    void aChangedFileWithoutAFilenameIsRejectedButUnchangedEntriesAreSkipped() {
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(new GitHubCompareFile(null, "modified", null, "s"))));
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(new GitHubCompareFile(" ", "added", null, "s"))));
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(new GitHubCompareFile(null, "unchanged", null, null)));
        assertTrue(p.toIndex().isEmpty() && p.touchedPaths().isEmpty());
    }

    @Test
    void aJavaFileToIndexMustHaveABlobSha() {
        for (String status : List.of("added", "modified", "changed", "copied")) {
            assertThrows(IllegalArgumentException.class,
                    () -> IncrementalIndexer.plan(List.of(new GitHubCompareFile("src/A.java", status, null, null))), status);
            assertThrows(IllegalArgumentException.class,
                    () -> IncrementalIndexer.plan(List.of(new GitHubCompareFile("src/A.java", status, null, " "))), status);
        }
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalIndexer.plan(List.of(new GitHubCompareFile("src/New.java", "renamed", "src/Old.java", null))));

        // Nothing is fetched for removed files, indexable files renamed away, or non-indexable files, so no SHA is
        // needed.
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(
                new GitHubCompareFile("src/C.java", "removed", null, null),
                new GitHubCompareFile("src/Gone.txt", "renamed", "src/Gone.java", null),
                new GitHubCompareFile("docs/logo.png", "modified", null, null)));
        assertTrue(p.toIndex().isEmpty());
        assertEquals(List.of("src/C.java", "src/Gone.java"), p.touchedPaths());
    }

    @Test
    void duplicatePathsAreIndexedAndTouchedOnceKeepingTheFirstEntry() {
        GitHubCompareFile first = new GitHubCompareFile("src/A.java", "modified", null, "sha-1");
        IncrementalIndexer.Plan twice = IncrementalIndexer.plan(List.of(
                first, new GitHubCompareFile("src/A.java", "modified", null, "sha-2")));
        assertEquals(List.of(first), twice.toIndex());
        assertEquals(List.of("src/A.java"), twice.touchedPaths());

        GitHubCompareFile rename = new GitHubCompareFile("src/New.java", "renamed", "src/Old.java", "sha-r");
        IncrementalIndexer.Plan renamedThenModified = IncrementalIndexer.plan(List.of(
                rename, new GitHubCompareFile("src/New.java", "modified", null, "sha-m")));
        assertEquals(List.of(rename), renamedThenModified.toIndex());
        assertEquals(List.of("src/Old.java", "src/New.java"), renamedThenModified.touchedPaths());

        // Removed and re-added at the same path: removed from the index, then indexed again.
        IncrementalIndexer.Plan readded = IncrementalIndexer.plan(List.of(
                f("src/B.java", "removed", null), f("src/B.java", "added", null)));
        assertEquals(List.of("src/B.java"), readded.toIndex().stream().map(GitHubCompareFile::filename).toList());
        assertEquals(List.of("src/B.java"), readded.touchedPaths());
    }

    @Test
    void thePlanCannotBeModifiedAfterwards() {
        IncrementalIndexer.Plan p = IncrementalIndexer.plan(List.of(f("src/A.java", "modified", null)));
        assertThrows(UnsupportedOperationException.class, () -> p.toIndex().clear());
        assertThrows(UnsupportedOperationException.class, () -> p.touchedPaths().clear());
    }
}

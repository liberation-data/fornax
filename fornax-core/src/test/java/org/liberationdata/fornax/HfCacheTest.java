package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet.Source;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class HfCacheTest {
    @TempDir Path root;

    Path link(String repo, String commit, String file, String blob) throws Exception {
        Path dir = root.resolve("models--" + repo.replace("/", "--"));
        Path b = dir.resolve("blobs").resolve(blob);
        Files.createDirectories(b.getParent());
        if (!Files.exists(b)) Files.writeString(b, blob);
        Path snap = dir.resolve("snapshots").resolve(commit).resolve(file);
        Files.createDirectories(snap.getParent());
        Files.createSymbolicLink(snap, snap.getParent().relativize(b));
        return snap;
    }

    @Test
    void listsReposAndTheirFiles() throws Exception {
        Path old = link("org/Model-GGUF", "c1", "a.gguf", "old");
        Path main = link("org/Model-GGUF", "c2", "a.gguf", "new");
        link("org/Model-GGUF", "c1", "sub/b.json", "b");
        Path dangling = root.resolve("models--org--Model-GGUF/snapshots/c2/partial.gguf");
        Files.createSymbolicLink(dangling, Path.of("../../blobs/not-there"));
        Files.writeString(root.resolve("models--org--Model-GGUF/snapshots/c2/c.gguf.copying"), "half");   // a copy not yet whole
        Files.createDirectories(root.resolve("models--org--Model-GGUF/refs"));
        Files.writeString(root.resolve("models--org--Model-GGUF/refs/main"), "c2");
        link("another/one", "c", "x.bin", "x");
        Files.createDirectories(root.resolve("datasets--org--data"));
        Files.createDirectories(root.resolve(".locks/models--org--Model-GGUF"));

        assertEquals(List.of("another/one", "org/Model-GGUF"), HfCache.repos(root));
        var files = HfCache.files(root, "org/Model-GGUF");
        assertEquals(List.of("a.gguf", "sub/b.json"), List.copyOf(files.keySet()));
        assertEquals(main, files.get("a.gguf"), "refs/main's snapshot first");
        assertNotEquals(old, files.get("a.gguf"));
        assertEquals(Map.of("a.gguf", main), HfCache.snapshotFiles(root.resolve("models--org--Model-GGUF/snapshots/c2")),
                "one snapshot's: not the dangling link, nor the copy not yet whole");
        assertTrue(HfCache.files(root, "no/such").isEmpty());
        assertTrue(HfCache.repos(root.resolve("missing")).isEmpty());
    }

    /** A catalogue file is the one it is pinned to (as FornaxHub's status has it), so an engine loads that and no other. */
    @Test
    void aCatalogueFileIsThePinnedOneNotAnotherVersionAtItsPath() throws Exception {
        Source pinned = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        String repo = pinned.repo(), file = pinned.file();
        link(repo, "0".repeat(40), file, "another-version");   // the repo's file at that path, at another commit
        assertEquals(Optional.empty(), HfCache.find(root, repo, file), "another version of the file isn't it");

        Path earlier = link(repo, "1".repeat(40), file, pinned.sha256());   // the repo moved on, the file didn't
        assertEquals(Optional.of(earlier), HfCache.find(root, repo, file));
        Path atPin = link(repo, pinned.revision(), file, pinned.sha256());
        assertEquals(Optional.of(atPin), HfCache.find(root, repo, file), "the pinned commit's own snapshot first");
    }

    @Test
    void theDownloadCommandForACatalogueFileFetchesItsPinnedCommit() {
        Source pinned = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        assertEquals("hf download " + pinned.repo() + " " + pinned.file() + " --revision " + pinned.revision(),
                HfCache.downloadCommand(pinned.repo(), pinned.file()), "main may have another version at that path");
        assertEquals("hf download org/Model-GGUF a.gguf", HfCache.downloadCommand("org/Model-GGUF", "a.gguf"));
    }

    @Test
    void aFileOutsideTheCatalogueIsInAnySnapshotRefsMainFirst() throws Exception {
        link("org/Model-GGUF", "c1", "a.gguf", "old");
        Path main = link("org/Model-GGUF", "c2", "a.gguf", "new");
        Files.createDirectories(root.resolve("models--org--Model-GGUF/refs"));
        Files.writeString(root.resolve("models--org--Model-GGUF/refs/main"), "c2");

        assertEquals(Optional.of(main), HfCache.find(root, "org/Model-GGUF", "a.gguf"));
        assertEquals(Optional.empty(), HfCache.find(root, "org/Model-GGUF", "missing.gguf"));
        assertEquals(Optional.empty(), HfCache.find(root, "no/such", "a.gguf"));
    }

    @Test
    void aRepoOrPathThatIsNotOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> HfCache.find(root, "no-org", "a.gguf"));
        assertThrows(IllegalArgumentException.class, () -> HfCache.find(root, "org/Model-GGUF", "../../outside.gguf"));
    }
}

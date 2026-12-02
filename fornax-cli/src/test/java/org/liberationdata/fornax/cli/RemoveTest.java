package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax rm} with ACE-Step downloaded, in a cache made in a temporary folder: ace-step-turbo's files are all
 * ace-step's, so removing ace-step would break it. No network, no models.
 */
class RemoveTest {
    static final String ACE = "Serveurperso/ACE-Step-1.5-GGUF";

    @TempDir Path root;
    FornaxHub hub;
    ByteArrayOutputStream out = new ByteArrayOutputStream();

    @BeforeEach
    void cache() throws Exception {
        Path cache = root.resolve("hub");
        for (var p : ModelCatalog.require("ace-step").parts()) ModelsTest.put(cache, p.primary().repo(), p.primary().file());
        hub = FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).offline(true).build();
    }

    int rm(String answer, boolean interactive, String... argv) throws Exception {
        Args a = Args.parse(List.of(argv), Set.of(), Remove.FLAGS);
        return Remove.run(a, hub, new PrintStream(out, true, StandardCharsets.UTF_8),
                new BufferedReader(new StringReader(answer)), interactive);
    }

    boolean available(String id) { return hub.status(ModelCatalog.require(id)).available(); }

    String said() { return out.toString(StandardCharsets.UTF_8); }

    @Test
    void removingTheLargerModelWithoutATerminalNamesTheSmallerAndRefuses() {
        var e = assertThrows(Main.Failure.class, () -> rm("", false, "ace-step"));
        assertTrue(e.getMessage().contains("ace-step-turbo"), e.getMessage());
        assertTrue(e.getMessage().contains("--dry-run") && e.getMessage().contains("--yes"), e.getMessage());
        assertTrue(available("ace-step") && available("ace-step-turbo"), "nothing deleted");
    }

    @Test
    void removingTheLargerModelOnATerminalAsksAndNoKeepsEverything() throws Exception {
        assertEquals(1, rm("\n", true, "ace-step"));
        assertTrue(said().contains("ace-step-turbo") && said().contains("[y/N]"), said());
        assertTrue(said().contains("Nothing removed"), said());
        assertTrue(available("ace-step") && available("ace-step-turbo"));

        assertEquals(0, rm("y\n", true, "ace-step"));
        assertFalse(available("ace-step"));
        assertFalse(available("ace-step-turbo"));
    }

    @Test
    void anyAnswerButYesKeepsEverythingAndYesInAnyCaseRemoves() throws Exception {
        assertEquals(1, rm("maybe\n", true, "ace-step"));
        assertEquals(1, rm("", true, "ace-step"));   // stdin closed before an answer
        assertTrue(available("ace-step") && available("ace-step-turbo"));

        assertEquals(0, rm(" YES \n", true, "ace-step"));
        assertFalse(available("ace-step"));
    }

    @Test
    void dryRunListsEachFileAndTheBrokenModelAndDeletesNothing() throws Exception {
        assertEquals(0, rm("", false, "ace-step", "--dry-run"));
        for (var p : ModelCatalog.require("ace-step").parts()) assertTrue(said().contains(p.primary().fileName()), said());
        assertTrue(said().contains("would break") && said().contains("ace-step-turbo"), said());
        assertTrue(available("ace-step") && available("ace-step-turbo"));
    }

    @Test
    void yesRemovesWithoutAsking() throws Exception {
        assertEquals(0, rm("", false, "ace-step", "--yes"));
        assertFalse(said().contains("[y/N]"), said());
        assertTrue(said().contains("ace-step-turbo will need pulling again"), said());
        assertFalse(available("ace-step"));
        assertFalse(available("ace-step-turbo"));
    }

    @Test
    void twoBrokenModelsAreBothNamed() throws Exception {
        var turbo = ModelCatalog.require("ace-step-turbo");
        var copy = new ModelSet("ace-step-turbo-copy", turbo.kind(), turbo.title(), turbo.engine(), turbo.parts(),
                turbo.license(), turbo.gated(), List.of());
        List<ModelSet> catalogue = new ArrayList<>(ModelCatalog.all());
        catalogue.add(copy);
        hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).modelFolders(ModelFolders.none()).offline(true)
                .catalogue(catalogue).build();
        var e = assertThrows(Main.Failure.class, () -> rm("", false, "ace-step"));
        assertTrue(e.getMessage().contains("ace-step-turbo, ace-step-turbo-copy need, so they would"), e.getMessage());
    }

    @Test
    void removingTheSmallerModelKeepsTheLargerModelsFilesWithoutAsking() throws Exception {
        assertEquals(0, rm("", false, "ace-step-turbo"));
        assertTrue(said().contains("kept"), said());
        assertTrue(available("ace-step"));
    }
}

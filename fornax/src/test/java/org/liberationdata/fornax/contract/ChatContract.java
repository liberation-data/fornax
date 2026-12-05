package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Embedder;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Model;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a {@link Chat} does wherever its model runs: one suite, run in-process ({@link InProcessChatIT}) and on a
 * Fornax4j Server ({@link RemoteChatIT}), so the two can't come to answer, cancel or fail differently.
 */
abstract class ChatContract {

    /** The Fornax the model runs through, opened once for the class. */
    abstract Fornax fornax();

    Chat chat() { return fornax().chat(Sides.CHAT); }

    static final List<Message> SUM = List.of(Message.user("What is 2+2? Answer with the number only."));

    @Test
    void answers() {
        Reply r = chat().chat(SUM);
        assertTrue(r.text().contains("4"), r.text());
        assertEquals("stop", r.finishReason());
        assertTrue(r.promptTokens() > 0 && r.completionTokens() > 0, r.toString());
    }

    @Test
    void answersOffTheCallingThread() throws Exception {
        Reply r = chat().chatAsync(SUM).get(5, TimeUnit.MINUTES);
        assertTrue(r.text().contains("4"), r.text());
        assertEquals("stop", r.finishReason());
    }

    @Test
    void cancellingTheFutureStopsTheAnswerAndFreesTheModel() throws Exception {
        var counting = chat().chatAsync(List.of(Message.user("Count from 1 to 2000, one number per line.")));
        Thread.sleep(500);   // under way, or about to be
        assertTrue(counting.cancel(true));
        assertTrue(counting.isCancelled());
        // the model takes one request at a time: this answers soon only if the count stopped
        Reply next = chat().chatAsync(SUM).get(60, TimeUnit.SECONDS);
        assertTrue(next.text().contains("4"), next.text());
    }

    @Test
    void aPromptLongerThanTheContextIsABadRequest() {
        String tooLong = "kiln ".repeat(20_000);   // past the 8192 tokens both load a model with
        assertThrows(IllegalArgumentException.class, () -> chat().chat(List.of(Message.user(tooLong))));
        var async = assertThrows(ExecutionException.class,
                () -> chat().chatAsync(List.of(Message.user(tooLong))).get(5, TimeUnit.MINUTES));
        assertInstanceOf(IllegalArgumentException.class, async.getCause(), "off the calling thread too");
    }

    /**
     * A model whose computation fails part-way (the test build's throw, as a GPU failing) is fornax-api's
     * {@link ModelFailedException}, with the one fixed message on both sides and no device lost, sync and async; the
     * next call, on a fresh open, loads it again and answers. Skipped unless the library is a test build.
     */
    @Test
    void aModelThatFailsPartWayIsToldTheSameWayAndLoadedAgain() throws Exception {
        LlamaTestBuild.assumeTestBuild();
        chat().chat(SUM);   // loaded, so that the throw is the call's, not the load's
        LlamaTestBuild.throwAt(1);
        try {
            var e = assertThrows(ModelFailedException.class, () -> chat().chat(SUM));
            assertEquals(ModelFailedException.FAILED, e.getMessage());
            assertFalse(e.deviceLost());
        } finally { LlamaTestBuild.throwAt(0); }
        assertTrue(chat().chat(SUM).text().contains("4"), "loaded again");

        LlamaTestBuild.throwAt(1);
        try {
            var async = assertThrows(ExecutionException.class, () -> chat().chatAsync(SUM).get(5, TimeUnit.MINUTES));
            assertInstanceOf(ModelFailedException.class, async.getCause(), "off the calling thread too");
            assertEquals(ModelFailedException.FAILED, async.getCause().getMessage());
        } finally { LlamaTestBuild.throwAt(0); }
        assertTrue(chat().chatAsync(SUM).get(5, TimeUnit.MINUTES).text().contains("4"), "loaded again");
    }

    @Test
    void refusesNoMessages() {
        assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> chat().chat(List.of())).getMessage());
    }

    /** Listed by the name it was opened with, and with the traits it opens with, wherever it runs. */
    @Test
    void isListedAsItOpens() {
        assertTrue(fornax().models(Capability.CHAT).contains(new ModelInfo(Sides.CHAT, Set.of(Capability.CHAT))),
                fornax().models().toString());
        assertEquals(Set.of(Capability.CHAT), fornax().open(Sides.CHAT).capabilities());
    }

    @Test
    void isAChatModelAndNoMore() {
        Model m = fornax().open(Sides.CHAT);
        assertTrue(m.is(Chat.class));
        assertFalse(m.is(Embedder.class));
        assertThrows(UnsupportedCapabilityException.class, () -> m.as(Embedder.class));
    }
}

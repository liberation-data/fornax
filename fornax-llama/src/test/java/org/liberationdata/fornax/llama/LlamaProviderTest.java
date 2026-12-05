package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Chat;
import org.liberationdata.fornax.api.Embedder;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.Message;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;
import org.liberationdata.fornax.api.internal.Json;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelFolders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** fornax-llama's provider without a model or the native library: what it opens, refuses and reads. */
class LlamaProviderTest {
    @TempDir Path dir;
    /** The state a Fornax would give its providers, closed after them. */
    final SharedState shared = new SharedState();

    @AfterEach
    void closeShared() { shared.close(); }

    LlamaProvider provider() {
        return new LlamaProvider(shared,
                FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none()).offline(true).token(null).build());
    }

    String gguf(String name, Object... header) throws Exception {
        return Files.write(dir.resolve(name), GgufHeaderTest.gguf(header)).toString();
    }

    @Test
    void isFoundThroughServiceLoader() {
        assertTrue(ServiceLoader.load(LocalProvider.Factory.class).stream().anyMatch(p -> p.type() == LlamaProvider.Factory.class));
    }

    @Test
    void fornaxChatsAndEmbedsHereAndSaysWhatToAddForTheRest() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(Set.of(Capability.CHAT), fornax.chat("qwen3-4b").capabilities());
            assertEquals(Set.of(Capability.EMBEDDING), fornax.embedder("qwen3-embedding-0.6b").capabilities());
            var unknown = assertThrows(IllegalArgumentException.class, () -> fornax.open("no-such-model"));
            assertEquals("no model no-such-model here (models() lists them)", unknown.getMessage());
            var whisper = assertThrows(IllegalStateException.class, () -> fornax.transcriber("whisper-base.en"));
            assertTrue(whisper.getMessage().startsWith("No local provider for TRANSCRIPTION: add org.fornax4j:fornax-whisper"),
                    whisper.getMessage());
        }
    }

    @Test
    void aModelsTraitsAreWhatItIsFor() throws Exception {
        try (var p = provider()) {
            assertEquals(Set.of(Capability.CHAT, Capability.VISION, Capability.EMBEDDING), p.capabilities());
            assertEquals(Set.of(Capability.CHAT, Capability.VISION), p.open("qwen3-vl-4b").capabilities());
            assertEquals(Set.of(Capability.CHAT), p.open(gguf("chat.gguf", "general.architecture", "qwen3")).capabilities());
            assertEquals(Set.of(Capability.EMBEDDING),
                    p.open(gguf("bge-m3.gguf", "general.architecture", "bert", "bert.pooling_type", 2L)).capabilities());
            assertEquals(Set.of(Capability.EMBEDDING), p.open("unsloth/Qwen3-Embedding-0.6B-GGUF:Q8_0").capabilities(),
                    "a reference not downloaded: its name says embeddings");
            assertNull(p.open("whisper-base.en"));
            assertNull(p.open("kokoro"));
        }
    }

    @Test
    void refusesARequestBeforeLoadingAnything() throws Exception {
        try (var p = provider()) {
            // no native library here: a call that got as far as loading would fail with UnsatisfiedLinkError
            Chat chat = p.open(gguf("chat.gguf", "general.architecture", "qwen3")).as(Chat.class);
            assertEquals("messages can't be empty", assertThrows(IllegalArgumentException.class, () -> chat.chat(List.of())).getMessage());
            assertThrows(IllegalArgumentException.class, () -> chat.chatAsync(List.of()));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Embedder) chat).embed(List.of("a brick kiln")));
            Embedder e = p.open(gguf("e5-embed.gguf", "general.architecture", "bert", "bert.pooling_type", 2L)).as(Embedder.class);
            assertThrows(IllegalArgumentException.class, () -> e.embed(List.of()));
            assertThrows(IllegalArgumentException.class, () -> e.embed(List.of("")));
            assertThrows(UnsupportedCapabilityException.class, () -> ((Chat) e).chat(List.of(Message.user("hi"))));
        }
    }

    @Test
    void asksTheEngineWhatTheServerWould() {
        Object r = Json.parse(LlamaProvider.request(List.of(Message.system("Be brief."), Message.user("Why is the sky blue?"))));
        assertEquals(1, Json.map(r).size(), "only the messages: the engine's defaults, as on a server");
        assertEquals("system", Json.get(r, "messages", 0, "role"));
        assertEquals("Be brief.", Json.get(r, "messages", 0, "content"));
        assertEquals("user", Json.get(r, "messages", 1, "role"));
    }

    @Test
    void readsTheEnginesReplyAsTheServerDoes() {
        assertEquals(new Reply("4", "stop", 12, 2), LlamaProvider.reply(
                "{\"message\": {\"role\": \"assistant\", \"content\": \"4\"}, \"finish_reason\": \"stop\", "
                        + "\"usage\": {\"prompt_tokens\": 12, \"completion_tokens\": 2}}"));
        assertEquals(new Reply("", "length", 0, 0), LlamaProvider.reply("{\"message\": {\"content\": null}, \"finish_reason\": \"length\"}"));
    }

    @Test
    void aFailureTheRequestCausedIsABadRequest() {
        var tooLong = LlamaProvider.chatError(new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192"));
        assertInstanceOf(IllegalArgumentException.class, tooLong);
        assertEquals("prompt (9000 tokens) exceeds context 8192", tooLong.getMessage());
        assertInstanceOf(IllegalArgumentException.class, LlamaProvider.chatError(new IllegalStateException("llama chat failed (rc=6): bad schema")));
        var engine = new IllegalStateException("llama chat failed (rc=1): out of memory");
        assertSame(engine, LlamaProvider.chatError(engine));
    }

    /** An embedding's failure is the request's, with the message a server's 400 gives: without the engine's code. */
    @Test
    void anEmbeddingsFailureIsABadRequestWithTheServersMessage() {
        var tooLong = new IllegalStateException("llama embed failed (rc=2): input is too long for the context");
        var e = LlamaProvider.embedError(tooLong);
        assertInstanceOf(IllegalArgumentException.class, e);
        assertEquals("input is too long for the context", e.getMessage());
        assertSame(tooLong, e.getCause());
    }

    @Test
    void aModelThatFailedIsNotABadRequest() {
        var failed = new org.liberationdata.fornax.ModelFailedException("llama embed failed (rc=-3): the GPU stopped answering");
        assertSame(failed, LlamaProvider.embedError(failed));
        assertSame(failed, LlamaProvider.chatError(failed));
    }
}

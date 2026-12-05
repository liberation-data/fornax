package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The one rule for a chat model's slots and their KV cache, which the server and the provider share: no engine. */
class ChatSlotsTest {
    final List<String> asked = new CopyOnWriteArrayList<>();
    final ChatSlots slots = new ChatSlots(4096, 3, (gguf, tokens) -> {
        asked.add(gguf + "@" + tokens);
        return 10L * tokens;
    });

    static Found found(String id, Capability use, Map<String, Path> files) {
        return new Found(use + ":" + id, id, use, files, ModelCatalog.byName(id).orElse(null));
    }

    @Test
    void aChatModelHasParallelSlotsAndTheRestOne() {
        assertEquals(3, slots.slots(found("qwen3-4b", Capability.CHAT, Map.of())));
        assertEquals(3, slots.slots(found("/m/chat.gguf", Capability.CHAT, Map.of())), "a file: no set, so not vision");
        assertEquals(1, slots.slots(found("qwen3-vl-4b", Capability.CHAT, Map.of())), "a model with slots takes no images");
        assertEquals(1, slots.slots(found("/m/e.gguf", Capability.EMBEDDING, Map.of())));
    }

    /** Each slot's context, from the GGUF's header once a model; nothing for one slot, without asking the engine. */
    @Test
    void theKvCacheIsEachSlotsContextReadOnce() {
        var f = found("/m/chat.gguf", Capability.CHAT, Map.of("gguf", Path.of("/m/chat.gguf")));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3));
        assertEquals(List.of(Path.of("/m/chat.gguf") + "@" + 4096 * 3), asked);
        assertEquals(0, slots.kvBytes(f, 1));
        assertEquals(0, slots.kvBytes(found("qwen3-vl-4b", Capability.CHAT, Map.of()), 1), "no file needed for one slot");
        assertEquals(1, asked.size());
    }
}

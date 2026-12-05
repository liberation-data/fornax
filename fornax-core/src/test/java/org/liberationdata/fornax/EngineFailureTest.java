package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class EngineFailureTest {

    @Test
    void readsTheCodeAnEngineGives() {
        var tooLong = new IllegalStateException("llama chat failed (rc=2): prompt (9000 tokens) exceeds context 8192");
        assertEquals(OptionalInt.of(EngineFailure.CONTEXT_EXCEEDED), EngineFailure.code(tooLong));
        assertTrue(EngineFailure.byRequest(tooLong));
        assertEquals("prompt (9000 tokens) exceeds context 8192", EngineFailure.withoutCode(tooLong));
    }

    @Test
    void onlySomeCodesAreTheRequestsFault() {
        assertTrue(EngineFailure.byRequest(new IllegalStateException("llama chat failed (rc=6): bad schema")));
        assertTrue(EngineFailure.byRequest(new IllegalStateException("jitllm (rc=7): no model for this file")));
        assertFalse(EngineFailure.byRequest(new IllegalStateException("llama chat failed (rc=1): out of memory")));
    }

    @Test
    void aFailureWithNoCodeIsTheEnginesAndKeepsItsMessage() {
        var e = new IllegalStateException("fornax_llama_create: no such file");
        assertEquals(OptionalInt.empty(), EngineFailure.code(e));
        assertFalse(EngineFailure.byRequest(e));
        assertEquals("fornax_llama_create: no such file", EngineFailure.withoutCode(e));
        assertFalse(EngineFailure.byRequest(new IllegalStateException()));   // no message at all
    }
}

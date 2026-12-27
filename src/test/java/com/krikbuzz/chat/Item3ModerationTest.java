package com.krikbuzz.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.krikbuzz.ai.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class Item3ModerationTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void allowsNeighbouringWordFalsePositivesAndBlocksSpacedAndMaskedAbuse() {
        LlmClient off = new LlmClient() {
            @Override public boolean isConfigured() { return false; }
            @Override public Optional<String> generate(String f, String s, String u, int t, int m) { return Optional.empty(); }
        };
        ChatModerationService mod = new ChatModerationService(off, mapper);

        // Must ALLOW clean messages that used to collide when all words were joined
        assertFalse(mod.isAbusive("What a grand innings!"));
        assertFalse(mod.isAbusive("I love this hit"));
        assertFalse(mod.isAbusive("full up delivery"));
        assertFalse(mod.isAbusive("applaud all of them"));
        assertFalse(mod.isAbusive("kill it out there!"));
        assertFalse(mod.isAbusive("smashed him for a boundary"));

        // Must BLOCK direct, spaced single-letter, and masked/symbol-swapped abuse
        assertTrue(mod.isAbusive("f u c k"));
        assertTrue(mod.isAbusive("f**k"));
        assertTrue(mod.isAbusive("s**t"));
        assertTrue(mod.isAbusive("b@stard"));
        assertTrue(mod.isAbusive("m a d a r c h o d"));
        assertTrue(mod.isAbusive("chut1ya"));
    }

    @Test
    void doesNotCacheMessageAsCleanWhenLlmFailsOrTimesOut() {
        AtomicInteger calls = new AtomicInteger();
        LlmClient flaky = new LlmClient() {
            @Override public boolean isConfigured() { return true; }
            @Override
            public Optional<String> generate(String f, String s, String u, int t, int m) {
                int c = calls.incrementAndGet();
                if (c == 1) {
                    return Optional.empty(); // Simulate timeout / error
                }
                return Optional.of("{\"abusive\":true}");
            }
        };
        ChatModerationService mod = new ChatModerationService(flaky, mapper);

        // First call: LLM timed out -> allowed locally, MUST NOT be cached
        assertFalse(mod.isAbusive("subtle veiled insult"));
        assertEquals(1, calls.get());

        // Second call: must retry LLM (was not cached!) and now block it
        assertTrue(mod.isAbusive("subtle veiled insult"));
        assertEquals(2, calls.get());

        // Third call: real verdict WAS cached, so LLM is not called again
        assertTrue(mod.isAbusive("subtle veiled insult"));
        assertEquals(2, calls.get());
    }
}

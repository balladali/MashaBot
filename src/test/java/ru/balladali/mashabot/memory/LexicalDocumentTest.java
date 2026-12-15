package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.time.Instant;

class LexicalDocumentTest {
    @Test
    void springBindsExplicitPilotSettings() {
        var source =
                new org.springframework.boot.context.properties.source
                        .MapConfigurationPropertySource(
                        java.util.Map.of(
                                "memory.episodic.enabled",
                                "true",
                                "memory.episodic.indexing-enabled",
                                "true",
                                "memory.episodic.allowed-chats",
                                "-100123,42"));
        var properties =
                new org.springframework.boot.context.properties.bind.Binder(source)
                        .bind("memory", MemoryProperties.class)
                        .get();
        assertTrue(properties.getEpisodic().isEnabled());
        assertTrue(properties.getEpisodic().isIndexingEnabled());
        assertEquals(MemoryProperties.Scope.CURRENT_THREAD, properties.getEpisodic().getScope());
        assertTrue(properties.allowsEpisodic(-100123));
        assertTrue(properties.allowsEpisodic(42));
        assertFalse(properties.allowsEpisodic(43));
    }

    @Test
    void documentIsStableAndSkipsCommandsAndEmptyMedia() {
        assertEquals("семен test_bot ежик в java", LexicalDocument.content(message("Ёжик в JAVA")));
        for (String text : new String[] {null, " ", " /memory_off"})
            assertEquals("", LexicalDocument.content(message(text)));
    }

    private ChatMessage message(String text) {
        return new ChatMessage(
                1,
                2,
                null,
                3L,
                "Test_Bot",
                "Семён",
                false,
                "INCOMING",
                null,
                "TEXT",
                text,
                Instant.EPOCH,
                null);
    }

    @Test
    void queryLimits() {
        for (String text : new String[] {null, " ", "a".repeat(513), "\0"})
            assertThrows(
                    IllegalArgumentException.class, () -> new MemorySearchService.Query(text, 1));
        for (int limit : new int[] {0, -1, 31})
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new MemorySearchService.Query("test", limit));
    }

    @Test
    void disabledByDefaultAndFailClosedOnDatabaseFailure() throws Exception {
        var memory = mock(ChatMemoryService.class);
        var p = new MemoryProperties();
        var search = new LexicalMemorySearch(memory, p);
        var current = mock(Message.class);
        when(current.getChatId()).thenReturn(1L);
        var query = new MemorySearchService.Query("test", 1);
        assertEquals(MemorySearchService.Status.DISABLED, search.search(current, query).status());
        p.getEpisodic().setEnabled(true);
        assertEquals(MemorySearchService.Status.DISABLED, search.search(current, query).status());
        verifyNoInteractions(memory);
        p.getEpisodic().setAllowedChats(java.util.Set.of(1L));
        when(memory.scoped(1)).thenThrow(new java.sql.SQLException("unavailable"));
        assertEquals(
                MemorySearchService.Status.UNAVAILABLE, search.search(current, query).status());
    }
}

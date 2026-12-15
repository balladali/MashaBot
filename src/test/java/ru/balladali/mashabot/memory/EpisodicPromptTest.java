package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import ru.balladali.mashabot.core.clients.gpt.ChatGptClient;
import ru.balladali.mashabot.memory.ChatContextBuilder.WorkingContext;
import ru.balladali.mashabot.memory.MemorySearchService.*;

import java.time.Instant;
import java.util.*;

class EpisodicPromptTest {
    private final MemoryProperties p = new MemoryProperties();
    private final MemorySearchService search = mock(MemorySearchService.class);
    private final EpisodicPrompt prompt = new EpisodicPrompt(search, p);
    private final Message current = mock(Message.class);
    private final WorkingContext working =
            new WorkingContext(
                    List.of(new ChatGptClient.ChatMessage("user", "текущий вопрос")),
                    Set.of(5L, 6L),
                    0);

    @BeforeEach
    void setup() {
        p.getEpisodic().setAllowedChats(Set.of(1L));
        p.getEpisodic().setEnabled(true);
        when(current.getChatId()).thenReturn(1L);
        when(current.getMessageId()).thenReturn(6);
        when(current.getMessageThreadId()).thenReturn(null);
        when(current.getDate()).thenReturn(1000);
    }

    private ChatMessage row(long chat, long id, Long topic, String text) {
        return new ChatMessage(
                chat,
                id,
                topic,
                42L,
                "test",
                "Оля",
                false,
                "INCOMING",
                null,
                "TEXT",
                text,
                Instant.EPOCH,
                null);
    }

    private Result found(ChatMessage... messages) {
        return new Result(
                Status.HYBRID,
                List.of(new Hit(messages[0], 1L, null, 0.5f)),
                List.of(new Fragment(List.of(messages))));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Привет!",
                "Как дела?",
                "Какой курс был вчера?",
                "Что нового?",
                "Напомни завтра про школу",
                "Напомни мне в 18:00 вынести мусор",
                "Напомни через 10 минут",
                "Помнишь?",
                "Мы обсуждали кино.",
                "",
                "Как запомнить пароль?"
            })
    void ordinaryMessagesDoNotSearch(String request) {
        p.getEpisodic().setLlmEnabled(true);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        verifyNoInteractions(search);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Ты помнишь, куда я собирался летом?",
                "О чём мы договаривались?",
                "Мы же обсуждали встречу?",
                "напомни мне, пожалуйста, адрес",
                "Что Оля говорила про поездку?",
                "Где мы встречались в прошлый раз?",
                "Кто писал про билеты?",
                "Когда мы решили уехать",
                "А на когда перенесли релиз?",
                "вспомни наш разговор про кино"
            })
    void oneScopedLookupPerQuestion(String request) {
        p.getEpisodic().setLlmEnabled(true);
        when(search.search(any(), any())).thenReturn(new Result(Status.LEXICAL, List.of()));
        var result = prompt.prepare(current, request, working, 0);
        verify(search)
                .search(
                        same(current),
                        argThat(q -> q.workingIds().equals(Set.of(5L, 6L)) && q.limit() == 8));
        verifyNoMoreInteractions(search);
        assertEquals(1, result.size());
        assertEquals("system", result.getFirst().role());
        assertTrue(result.getFirst().content().contains("Не придумывай"));
    }

    @Test
    void extractionAndLengthBounds() {
        assertEquals("билеты?", RecallIntent.query("Что мы решили про билеты?").orElseThrow());
        assertEquals(
                "куда я собирался летом?",
                RecallIntent.query("Ты помнишь, куда я собирался летом?").orElseThrow());
        assertTrue(RecallIntent.query("вспомни " + "я".repeat(512)).isEmpty());
        assertTrue(RecallIntent.query("вспомни \0").isEmpty());
    }

    @Test
    void delayedRequestIsLastOnlyForRecall() throws Exception {
        var db = mock(ChatMemoryService.class);
        when(current.getText()).thenReturn("Маша, помнишь кино?");
        when(current.hasText()).thenReturn(true);
        var newer =
                new ChatMessage(
                        1,
                        8,
                        null,
                        42L,
                        "test",
                        "Оля",
                        false,
                        "INCOMING",
                        null,
                        "TEXT",
                        "позднее",
                        Instant.ofEpochSecond(1200),
                        null);
        when(db.recent(1L, null, 30)).thenReturn(List.of(newer));
        var context = new ChatContextBuilder(db, p).buildWithIds(current);
        assertTrue(context.messages().getLast().content().contains("позднее"));
        assertTrue(context.forRecall().getLast().content().endsWith("Маша, помнишь кино?"));
        assertEquals(Set.of(6L, 8L), context.messageIds());
    }

    @Test
    void optInAndAccessPrecedence() {
        String request = "Помнишь кино?";
        var e = p.getEpisodic();
        assertFalse(e.isLlmEnabled());
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        e.setLlmEnabled(true);
        assertTrue(
                prompt.prepare(current, request, working, p.getContext().getMaxCharacters())
                        .isEmpty());
        e.setEnabled(false);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        e.setEnabled(true);
        e.setAllowedChats(Set.of(2L));
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        e.setAllowedChats(Set.of(1L));
        p.getCapture().setEnabled(false);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        p.getCapture().setEnabled(true);
        p.setEnabled(false);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        p.setEnabled(true);
        e.setLexicalEnabled(false);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        verifyNoInteractions(search);
    }

    @Test
    void wholeFragmentsWithinSerializedBudget() {
        p.getEpisodic().setLlmEnabled(true);
        var msg = row(1, 1, null, "кавычки " + "\"".repeat(200));
        when(search.search(any(), any())).thenReturn(found(msg));
        String request = "Помнишь кино?";
        var full = prompt.prepare(current, request, working, 0);
        assertEquals(2, full.size());
        int required =
                full.stream().mapToInt(m -> m.content().length()).sum()
                        + working.messages().getFirst().content().length();
        p.getContext().setMaxCharacters(required);
        assertEquals(full, prompt.prepare(current, request, working, 0));
        p.getContext().setMaxCharacters(required - 1);
        assertEquals(1, prompt.prepare(current, request, working, 0).size());
        p.getContext().setMaxCharacters(30000);
        p.getEpisodic().getRetrieval().setTotalCharacters(256);
        assertEquals(1, prompt.prepare(current, request, working, 0).size());
        p.getContext().setMaxMessages(1);
        assertTrue(prompt.prepare(current, request, working, 0).isEmpty());
        verify(search, times(4)).search(any(), any());
    }

    @Test
    void untrustedScopeOrStaleContextCannotBeInjected() {
        p.getEpisodic().setLlmEnabled(true);
        for (var invalid :
                List.of(
                        row(2, 1, null, "секрет"),
                        row(1, 1, 7L, "секрет"),
                        row(1, 5, null, "секрет"),
                        row(1, 6, null, "секрет"))) {
            when(search.search(any(), any())).thenReturn(found(invalid));
            assertEquals(1, prompt.prepare(current, "Вспомни другой чат", working, 0).size());
        }
    }

    @Test
    void errorsAndMissingEvidenceAreNotForwarded() {
        p.getEpisodic().setLlmEnabled(true);
        when(search.search(any(), any()))
                .thenReturn(
                        new Result(Status.DISABLED, List.of()),
                        new Result(Status.UNAVAILABLE, List.of()))
                .thenThrow(new IllegalStateException("private"));
        assertTrue(prompt.prepare(current, "Помнишь кино?", working, 0).isEmpty());
        for (int i = 0; i < 2; i++) {
            var result = prompt.prepare(current, "Помнишь кино?", working, 0);
            assertEquals(1, result.size());
            assertEquals("system", result.getFirst().role());
            assertFalse(result.getFirst().content().contains("private"));
        }
    }
}

package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

/** Explicit CPU smoke only: -Psemantic -Dtest=LocalE5IT -De5.dir=... test */
class LocalE5IT extends MemoryDatabaseFixture {
    @Test
    void localRussianRetrieval() throws Exception {
        var e = p.getEpisodic();
        e.setEnabled(true);
        e.setAllowedChats(Set.of(1L));
        e.setIndexingEnabled(false);
        e.getSemantic().setEnabled(true);
        e.getSemantic().setIndexingEnabled(true);
        memory.setCapture(1, true);
        memory.save(msg(1, 1, null, "Ключи оставила под ковриком", null));
        memory.save(msg(1, 2, null, "Прод выкатим в пятницу", null));
        Class.forName("ru.balladali.mashabot.memory.BackfillMain")
                .getMethod("main", String[].class)
                .invoke(
                        null,
                        (Object)
                                new String[] {
                                    "--backfill.chat=1",
                                    "--backfill.after=0",
                                    "--memory.url=" + url,
                                    "--memory.username=masha_app",
                                    "--memory.password=test-runtime-only",
                                    "--memory.episodic.indexing-enabled=true",
                                    "--memory.episodic.allowed-chats=1",
                                    "--memory.episodic.semantic.indexing-enabled=true"
                                });
        e.setIndexingEnabled(true);
        p.getEpisodic().getSemantic().setModelDirectory(System.getProperty("e5.dir"));
        var type = Class.forName("ru.balladali.mashabot.memory.LocalE5");
        try (var provider =
                        (EmbeddingProvider)
                                type.getConstructor(MemoryProperties.class).newInstance(p);
                var runtime = new EmbeddingRuntime(Optional.of(provider), p)) {
            var docs =
                    List.of(
                            "Ветеринар в среду в 12",
                            "Сервер Ромашка упал",
                            "Ключи оставила под ковриком",
                            "Прод выкатим в пятницу",
                            "Заберу цветы",
                            "Бронь на фамилию Сорокина",
                            "Кино в субботу, идёшь?",
                            "Длинный текст ".repeat(200));
            var encoded = runtime.documents(docs);
            var query = runtime.query("Где ключи?");
            double best = -2;
            int winner = -1;
            for (int i = 0; i < docs.size(); i++) {
                double score = cosine(query, encoded.get(i));
                if (score > best) {
                    best = score;
                    winner = i;
                }
            }
            assertEquals(2, winner);
            assertTrue(
                    cosine(encoded.get(2), runtime.documents(List.of(docs.get(2))).getFirst())
                            > 0.97);
            assertEquals(2, new EmbeddingIndex(memory, p, runtime).process(1, true));
            var search =
                    new SemanticMemorySearch(
                            memory, p, runtime, new LexicalMemorySearch(memory, p));
            var current =
                    org.mockito.Mockito.mock(
                            org.telegram.telegrambots.meta.api.objects.message.Message.class);
            org.mockito.Mockito.when(current.getChatId()).thenReturn(1L);
            org.mockito.Mockito.when(current.getMessageThreadId()).thenReturn(null);
            org.mockito.Mockito.when(current.getDate()).thenReturn(500);
            org.mockito.Mockito.when(current.getMessageId()).thenReturn(10);
            var result = search.search(current, new MemorySearchService.Query("Где ключи?", 1));
            assertEquals(MemorySearchService.Status.SEMANTIC, result.status());
            assertEquals(1, result.hits().getFirst().message().messageId());
            e.setLlmEnabled(true);
            p.getContext().setRecentLimit(1);
            org.mockito.Mockito.when(current.getText()).thenReturn("Маша, помнишь, где ключи?");
            org.mockito.Mockito.when(current.hasText()).thenReturn(true);
            var working = new ChatContextBuilder(memory, p).buildWithIds(current);
            try (var hybrid =
                    new HybridMemorySearch(
                            new LexicalMemorySearch(memory, p),
                            search,
                            new MemoryEvidenceBuilder(memory, p),
                            p)) {
                var additions =
                        new EpisodicPrompt(hybrid, p)
                                .prepare(current, "помнишь, где ключи?", working, 100);
                assertEquals(2, additions.size());
                assertEquals("user", additions.getLast().role());
                assertTrue(additions.getLast().content().contains("под ковриком"));
                assertFalse(additions.getLast().content().contains("пятницу"));
            }
        }
    }

    private double cosine(String a, String b) {
        var x = a.substring(1, a.length() - 1).split(", ");
        var y = b.substring(1, b.length() - 1).split(", ");
        double sum = 0;
        for (int i = 0; i < x.length; i++)
            sum += Double.parseDouble(x[i]) * Double.parseDouble(y[i]);
        return sum;
    }
}

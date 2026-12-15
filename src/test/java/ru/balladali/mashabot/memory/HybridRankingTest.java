package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import ru.balladali.mashabot.memory.MemorySearchService.*;

import java.time.Instant;
import java.util.*;

class HybridRankingTest {
    private final MemoryProperties p = new MemoryProperties();
    private final MemoryProperties.Episodic config = p.getEpisodic();
    private final Query query = new Query("Москва", 8);

    Hit hit(long id, float score) {
        return new Hit(
                new ChatMessage(
                        1,
                        id,
                        null,
                        1L,
                        null,
                        "Иван",
                        false,
                        "INCOMING",
                        null,
                        "TEXT",
                        "Москва",
                        Instant.EPOCH,
                        null),
                id,
                null,
                score);
    }

    List<Hit> rank(List<Hit> a, List<Hit> b) {
        return HybridRanking.rank(1, null, config, query, a, b);
    }

    @Test
    void ranksOverlapWithoutCountingDuplicateVotes() {
        var a = hit(1, 1);
        var b = hit(2, 1);
        var c = hit(3, 1);
        config.getRetrieval().setRrfK(10);
        var result = rank(List.of(a, a, b), List.of(c, b));
        assertEquals(
                List.of(2L, 3L, 1L), result.stream().map(h -> h.message().messageId()).toList());
        assertEquals(2.0 / 12, result.getFirst().score(), 1e-6);
        assertEquals(1.0 / 11, result.getLast().score(), 1e-6);
        assertEquals(result, rank(List.of(a, b), List.of(c, b)));
    }

    @Test
    void gatesWeakNeighborsAndIgnoresMismatchedRevisions() {
        var weak = hit(1, 0.7f);
        assertTrue(rank(List.of(), List.of(weak)).isEmpty());
        assertEquals(1, rank(List.of(weak), List.of()).size());
        assertTrue(rank(List.of(weak), List.of(new Hit(weak.message(), 1, 2L, 1))).isEmpty());
        assertTrue(rank(List.of(weak), List.of(new Hit(weak.message(), 2, null, 1))).isEmpty());
        assertTrue(rank(List.of(), List.of()).isEmpty());
        assertTrue(HybridRanking.rank(2, null, config, query, List.of(weak), List.of()).isEmpty());
        assertTrue(HybridRanking.rank(1, 7L, config, query, List.of(weak), List.of()).isEmpty());
        config.getRetrieval().setResultLimit(1);
        assertEquals(1, rank(List.of(hit(1, 1), hit(2, 1)), List.of()).size());
    }

    @Test
    void mergesBridgedWindowsAndHonorsBothBudgets() {
        var groups = new ArrayList<LinkedHashMap<Long, ChatMessage>>();
        for (var ids : List.of(List.of(1L, 2L), List.of(3L, 4L), List.of(2L, 3L), List.of(5L))) {
            var group = new LinkedHashMap<Long, ChatMessage>();
            for (long id : ids) group.put(id, hit(id, 1).message());
            MemoryEvidenceBuilder.merge(groups, group);
        }
        assertEquals(2, groups.size());
        assertEquals(4, groups.getFirst().size());
        int cost = hit(1, 1).message().formatted().length();
        var limits = config.getRetrieval();
        limits.setFragmentCharacters(cost * 2 + 1);
        limits.setTotalCharacters(cost * 3 + 2);
        var packed =
                MemoryEvidenceBuilder.pack(
                        Status.HYBRID, List.of(hit(1, 1), hit(3, 1), hit(5, 1)), groups, limits);
        assertEquals(1, packed.fragments().size());
        assertEquals(1, packed.hits().size());
        assertEquals(cost * 2 + 1, packed.fragments().getFirst().text().length());
        limits.setTotalCharacters(cost * 3 + 3);
        assertEquals(
                2,
                MemoryEvidenceBuilder.pack(
                                Status.HYBRID, List.of(hit(1, 1), hit(5, 1)), groups, limits)
                        .fragments()
                        .size());
    }

    @Test
    void validatesBudgetsAndCosine() {
        config.getRetrieval().setMinCosine(Double.NaN);
        assertThrows(IllegalArgumentException.class, p::validate);
        config.getRetrieval().setMinCosine(0.9);
        config.getRetrieval().setRrfK(0);
        assertThrows(IllegalArgumentException.class, p::validate);
        config.getRetrieval().setRrfK(60);
        config.getRetrieval().setTotalCharacters(128);
        assertThrows(IllegalArgumentException.class, p::validate);
    }

    @Test
    void deadlineAndDisabledSearch() throws Exception {
        var current = mock(Message.class);
        when(current.getChatId()).thenReturn(1L);
        var lex = mock(LexicalMemorySearch.class);
        var sem = mock(SemanticMemorySearch.class);
        config.setAllowedChats(Set.of(1L));
        config.getRetrieval().setTimeoutMillis(100);
        try (var hybrid = new HybridMemorySearch(lex, sem, null, p)) {
            assertEquals(Status.DISABLED, hybrid.search(current, query).status());
            verifyNoInteractions(lex, sem);
            config.setEnabled(true);
            when(lex.search(any(), any()))
                    .thenAnswer(
                            call -> {
                                Thread.sleep(4000);
                                return new Result(Status.LEXICAL, List.of());
                            });
            long start = System.nanoTime();
            assertEquals(Status.UNAVAILABLE, hybrid.search(current, query).status());
            assertTrue(System.nanoTime() - start < 2_000_000_000L);
        }
    }
}

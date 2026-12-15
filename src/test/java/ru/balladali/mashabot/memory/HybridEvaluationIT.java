package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import ru.balladali.mashabot.memory.MemorySearchService.*;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Opt-in CPU evaluation. No Telegram, LLM or production history. */
class HybridEvaluationIT extends MemoryDatabaseFixture {
    @Test
    void evaluate() throws Exception {
        var config = p.getEpisodic();
        config.setEnabled(true);
        config.setIndexingEnabled(true);
        config.setAllowedChats(Set.of(1L, 2L));
        config.getSemantic().setEnabled(true);
        config.getSemantic().setIndexingEnabled(true);
        config.getSemantic().setModelDirectory(System.getProperty("e5.dir"));
        memory = new ChatMemoryService(p);
        var cases = new ArrayList<String[]>();
        for (String line : Files.readAllLines(Path.of("docs/research/cases.txt"))) {
            if (line.isBlank() || line.startsWith("#")) continue;
            var fields = line.split("\\|", -1);
            if (fields.length == 7) {
                cases.add(fields);
                continue;
            }
            long id = Long.parseLong(fields[0]);
            Long parent = fields[4].isEmpty() ? null : Long.valueOf(fields[4]);
            // Synthetic chronology: separate conversations 10 min apart, replies 30 seconds later.
            memory.save(
                    new ChatMessage(
                            Long.parseLong(fields[1]),
                            id,
                            fields[2].isEmpty() ? null : Long.valueOf(fields[2]),
                            null,
                            null,
                            fields[3],
                            false,
                            "INCOMING",
                            parent,
                            "TEXT",
                            fields[5],
                            Instant.ofEpochSecond(parent == null ? id * 600 : parent * 600 + 30),
                            null));
        }
        var type = Class.forName("ru.balladali.mashabot.memory.LocalE5");
        try (var provider =
                        (EmbeddingProvider)
                                type.getConstructor(MemoryProperties.class).newInstance(p);
                var runtime = new EmbeddingRuntime(Optional.of(provider), p)) {
            var index = new EmbeddingIndex(memory, p, runtime);
            int total = 0;
            for (long chat : config.getAllowedChats())
                for (int i = 0; i < 5; i++) {
                    int n = index.process(chat, false);
                    if (n == 0) break;
                    total += n;
                }
            assertEquals(31, total);
            var lexical = new LexicalMemorySearch(memory, p);
            var semantic = new SemanticMemorySearch(memory, p, runtime, lexical);
            try (var hybrid =
                    new HybridMemorySearch(
                            lexical, semantic, new MemoryEvidenceBuilder(memory, p), p)) {
                for (var f : cases) {
                    var current = mock(Message.class);
                    when(current.getChatId()).thenReturn(Long.valueOf(f[2]));
                    when(current.getMessageThreadId())
                            .thenReturn(f[3].isEmpty() ? null : Integer.valueOf(f[3]));
                    when(current.getMessageId()).thenReturn(100);
                    when(current.getDate()).thenReturn(30000);
                    var q = new Query(f[4], 8);
                    long before = System.nanoTime();
                    var limits = config.getRetrieval();
                    var l = lexical.search(current, new Query(f[4], limits.getLexicalCandidates()));
                    long middle = System.nanoTime();
                    var s =
                            semantic.search(
                                    current, new Query(f[4], limits.getSemanticCandidates()));
                    long after = System.nanoTime();
                    assertEquals(Status.LEXICAL, l.status());
                    assertEquals(Status.SEMANTIC, s.status());
                    long start = System.nanoTime();
                    var h = hybrid.search(current, q);
                    long millis = (System.nanoTime() - start) / 1000000;
                    assertEquals(Status.HYBRID, h.status());
                    long target = Long.parseLong(f[5]);
                    List<Long> evidence =
                            h.fragments().stream()
                                    .flatMap(g -> g.messages().stream())
                                    .map(
                                            m -> {
                                                assertEquals(current.getChatId(), m.chatId());
                                                assertEquals(
                                                        f[3].isEmpty() ? null : Long.valueOf(f[3]),
                                                        m.threadId());
                                                return m.messageId();
                                            })
                                    .toList();
                    assertEquals(evidence.size(), new HashSet<>(evidence).size());
                    boolean complete = false;
                    if (target != 0) {
                        var expected = Arrays.stream(f[6].split(",")).map(Long::valueOf).toList();
                        for (var fragment : h.fragments()) {
                            var ids =
                                    fragment.messages().stream()
                                            .map(ChatMessage::messageId)
                                            .toList();
                            if (ids.containsAll(expected)) complete = true;
                        }
                    }
                    if (target == 0) assertTrue(evidence.isEmpty(), f[1]);
                    double original = limits.getMinCosine();
                    try {
                        for (double threshold : new double[] {0.83, 0.84, 0.85}) {
                            limits.setMinCosine(threshold);
                            var ranked =
                                    HybridRanking.rank(
                                            current.getChatId(),
                                            f[3].isEmpty() ? null : Long.valueOf(f[3]),
                                            config,
                                            q,
                                            l.hits(),
                                            s.hits());
                            System.out.printf(
                                    "GATE %s %s %d %d %d%n",
                                    f[0],
                                    threshold,
                                    target,
                                    rank(new Result(Status.HYBRID, ranked), target),
                                    ranked.size());
                        }
                    } finally {
                        limits.setMinCosine(original);
                    }
                    System.out.printf(
                            "TIME %d %d %d%n",
                            (middle - before) / 1000000, (after - middle) / 1000000, millis);
                    System.out.printf(
                            "EVAL %s %s %d %d %d %d %b %d %d %d %d %d %s%n",
                            f[0],
                            f[1],
                            target,
                            rank(l, target),
                            rank(s, target),
                            rank(h, target),
                            complete,
                            l.hits().size(),
                            s.hits().size(),
                            h.hits().size(),
                            String.join("\n\n", h.fragments().stream().map(Fragment::text).toList())
                                    .length(),
                            millis,
                            evidence);
                }
            }
        }
    }

    private int rank(Result r, long id) {
        return r.hits().stream().limit(8).map(h -> h.message().messageId()).toList().indexOf(id)
                + 1;
    }
}

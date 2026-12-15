package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import ru.balladali.mashabot.core.services.KeyedTaskExecutor;
import ru.balladali.mashabot.memory.MemorySearchService.*;
import ru.balladali.mashabot.telegram.Bot;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

class SemanticIntegrationTest extends MemoryDatabaseFixture {
    final Fake fake = new Fake();
    EmbeddingRuntime runtime;
    EmbeddingIndex index;
    SemanticMemorySearch search;

    static class Fake implements EmbeddingProvider {
        String version = "1";
        boolean broken;
        volatile CountDownLatch started, release;

        public Model model() {
            return new Model("fake", version, DIMENSIONS);
        }

        public float[] embedQuery(String text) {
            if (broken) throw new IllegalStateException();
            var v = new float[DIMENSIONS];
            v[text.contains("кино") ? 0 : 1] = 2;
            return v;
        }

        public List<float[]> embedDocuments(List<String> batch) throws Exception {
            if (started != null) {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new TimeoutException();
            }
            return batch.stream().map(this::embedQuery).toList();
        }
    }

    @BeforeEach
    void init() {
        var e = p.getEpisodic();
        e.setEnabled(true);
        e.setIndexingEnabled(true);
        e.setAllowedChats(Set.of(1L, 2L));
        e.getSemantic().setEnabled(true);
        e.getSemantic().setIndexingEnabled(true);
        memory = new ChatMemoryService(p);
        runtime = new EmbeddingRuntime(Optional.of(fake), p);
        index = new EmbeddingIndex(memory, p, runtime);
        search = new SemanticMemorySearch(memory, p, runtime, new LexicalMemorySearch(memory, p));
    }

    @AfterEach
    void close() throws Exception {
        runtime.close();
    }

    Message current(Integer topic) {
        var current = mock(Message.class);
        when(current.getChatId()).thenReturn(1L);
        when(current.getMessageThreadId()).thenReturn(topic);
        when(current.getDate()).thenReturn(1000);
        when(current.getMessageId()).thenReturn(500);
        return current;
    }

    MemorySearchService.Result query(Integer topic) {
        return search.search(current(topic), new MemorySearchService.Query("кино", 5));
    }

    private void save(long id, Long topic, Long reply, String text, long time) throws Exception {
        memory.save(
                new ChatMessage(
                        1,
                        id,
                        topic,
                        42L,
                        "test",
                        "Оля",
                        false,
                        "INCOMING",
                        reply,
                        "TEXT",
                        text,
                        Instant.ofEpochSecond(time),
                        null));
    }

    private HybridMemorySearch hybrid() {
        return new HybridMemorySearch(
                new LexicalMemorySearch(memory, p),
                search,
                new MemoryEvidenceBuilder(memory, p),
                p);
    }

    @Test
    void hybridReconstructsScopedConversationAndOmitsWorkingMessages() throws Exception {
        save(1, null, null, "Встречаемся?", 100);
        save(2, null, 1L, "Куда пойдём?", 110);
        save(3, null, 2L, "кино", 120);
        save(4, 7L, 3L, "Чужой топик", 121);
        save(5, null, null, "В шесть", 125);
        save(6, null, null, "далёкое сообщение", 500);
        save(7, null, 3L, "Отмена", 850);
        save(8, null, 3L, "Из будущего", 1100);
        memory.save(msg(2, 3, null, "кино секрет", null));
        index.process(1, false);
        index.process(2, false);
        try (var hybrid = hybrid()) {
            var current = current(null);
            var first = hybrid.search(current, new Query("кино", 1));
            assertEquals(7, first.hits().getFirst().message().messageId());
            assertEquals(
                    List.of(2L, 3L, 7L),
                    first.fragments().getFirst().messages().stream()
                            .map(ChatMessage::messageId)
                            .toList());
            var result = hybrid.search(current, new Query("кино", 2));
            assertEquals(Status.HYBRID, result.status());
            assertFalse(result.degraded());
            assertEquals(1, result.fragments().size());
            var f = result.fragments().getFirst();
            assertEquals(
                    List.of(1L, 2L, 3L, 5L, 7L),
                    f.messages().stream().map(ChatMessage::messageId).toList());
            assertTrue(f.text().contains("Оля"));
            assertTrue(f.text().contains("1970-01-01"));
            assertFalse(f.text().contains("секрет"));
            var reduced = hybrid.search(current, new Query("кино", 2, Set.of(1L, 5L)));
            assertEquals(
                    List.of(2L, 3L, 7L),
                    reduced.fragments().getFirst().messages().stream()
                            .map(ChatMessage::messageId)
                            .toList());
            fake.broken = true;
            var fallback = hybrid.search(current, new Query("кино", 2));
            assertEquals(Status.LEXICAL_FALLBACK, fallback.status());
            assertTrue(fallback.degraded());
            assertEquals(f, fallback.fragments().getFirst());
            p.getEpisodic().getRetrieval().setFragmentCharacters(128);
            assertTrue(hybrid.search(current, new Query("кино", 2)).fragments().isEmpty());
            memory.setCapture(1, false);
            assertEquals(Status.DISABLED, hybrid.search(current, new Query("кино", 1)).status());
        }
    }

    @Test
    void hybridRespectsTopicEvenInChatScopeAndDeduplicates() throws Exception {
        save(1, 7L, null, "кино", 101);
        save(2, null, 1L, "кино", 102);
        save(3, 7L, 1L, "кино", 103);
        var q = new Query("кино", 8);
        try (var hybrid = hybrid()) {
            // No vector coverage yet.
            assertEquals(1, hybrid.search(current(null), q).hits().size());
            p.getEpisodic().setScope(MemoryProperties.Scope.CURRENT_CHAT);
            var all = hybrid.search(current(null), q);
            assertEquals(3, all.hits().size());
            assertEquals(2, all.fragments().size());
            for (var f : all.fragments())
                assertEquals(
                        1, f.messages().stream().map(ChatMessage::threadId).distinct().count());
            assertEquals(3, all.fragments().stream().mapToInt(f -> f.messages().size()).sum());
            p.getEpisodic().getSemantic().setEnabled(false);
            assertEquals(Status.LEXICAL, hybrid.search(current(null), q).status());
            assertTrue(
                    hybrid.search(current(null), new Query("кино", 8, Set.of(1L, 2L, 3L)))
                            .fragments()
                            .isEmpty());
            p.getEpisodic().getSemantic().setEnabled(true);
            p.getEpisodic().setLexicalEnabled(false);
            index.process(1, false);
            assertEquals(Status.SEMANTIC, hybrid.search(current(null), q).status());
            assertTrue(hybrid.search(current(null), new Query("музыка", 8)).fragments().isEmpty());
        }
    }

    @Test
    void staleCandidatesFailClosedWhenParentOrSourceChanges() throws Exception {
        save(1, null, null, "кино", 100);
        save(2, null, 1L, "да", 102);
        var current = current(null);
        var q = new Query("кино", 8);
        var lexical = new LexicalMemorySearch(memory, p);
        var old = lexical.search(current, q);
        assertEquals(2, old.hits().size());
        var builder = new MemoryEvidenceBuilder(memory, p);
        memory.save(msg(1, 1, null, "театр", Instant.ofEpochSecond(400)));
        assertTrue(
                builder.build(
                                current,
                                q,
                                Status.LEXICAL,
                                old.hits(),
                                System.nanoTime() + 3_000_000_000L)
                        .fragments()
                        .isEmpty());
        var fresh = lexical.search(current, new Query("театр", 8));
        sql("DELETE FROM chat_messages WHERE chat_id=1");
        assertTrue(
                builder.build(
                                current,
                                q,
                                Status.LEXICAL,
                                fresh.hits(),
                                System.nanoTime() + 3_000_000_000L)
                        .fragments()
                        .isEmpty());
    }

    List<Long> ids() {
        var result = query(null);
        assertEquals(MemorySearchService.Status.SEMANTIC, result.status());
        return result.hits().stream().map(h -> h.message().messageId()).toList();
    }

    void sql(String statement) throws Exception {
        try (var c = java.sql.DriverManager.getConnection(url, user, password);
                var s = c.createStatement()) {
            s.execute(statement);
        }
    }

    String state(long id) throws Exception {
        try (var c = memory.scoped(1);
                var q =
                        c.prepareStatement(
                                "SELECT state FROM chat_embeddings WHERE message_id=?")) {
            q.setLong(1, id);
            try (var r = q.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    @Test
    void scopeRankingRlsAndFallback() throws Exception {
        memory.save(msg(1, 1, null, "кино", null));
        memory.save(msg(2, 1, null, "кино секрет", null));
        memory.save(msg(2, 22, null, "кино секрет", null));
        memory.save(msg(1, 2, null, "спорт", null));
        memory.save(msg(1, 3, 7L, "кино", null));
        memory.save(msg(1, 4, null, "спорт", null));
        memory.save(msg(1, 500, null, "кино", null));
        memory.save(msg(1, 5, null, "кино", Instant.ofEpochSecond(1001)));
        assertEquals(6, index.process(1, false));
        assertEquals(2, index.process(2, false));
        assertNull(state(22));
        try (var c = memory.scoped(1);
                var s = c.createStatement()) {
            assertEquals(
                    0, s.executeUpdate("UPDATE chat_embeddings SET attempts=7 WHERE chat_id=2"));
            var denied =
                    assertThrows(
                            java.sql.SQLException.class,
                            () ->
                                    s.executeUpdate(
                                            "INSERT INTO"
                                                + " chat_embeddings(chat_id,message_id,historical)"
                                                + " VALUES(2,22,false)"));
            assertEquals("42501", denied.getSQLState());
        }
        assertEquals(List.of(1L, 4L, 2L), ids());
        assertEquals(1, query(null).hits().getFirst().message().chatId());
        assertEquals(1, query(7).hits().size());
        assertEquals(3L, query(7).hits().getFirst().message().messageId());
        p.getEpisodic().setScope(MemoryProperties.Scope.CURRENT_CHAT);
        assertEquals(List.of(3L, 1L, 4L, 2L), ids());
        fake.broken = true;
        assertEquals(MemorySearchService.Status.LEXICAL_FALLBACK, query(null).status());
        memory.setCapture(1, false);
        assertEquals(MemorySearchService.Status.DISABLED, query(null).status());
        assertThrows(IllegalStateException.class, () -> index.backfill(1, 0));
    }

    @Test
    void disabledAndForeignParentNeverReachInference() throws Exception {
        memory.save(msg(1, 1, 7L, "кино", null));
        memory.save(
                new ChatMessage(
                        1,
                        2,
                        null,
                        1L,
                        null,
                        "Вася",
                        false,
                        "INCOMING",
                        1L,
                        "TEXT",
                        "да",
                        Instant.ofEpochSecond(102),
                        null));
        assertEquals(2, index.process(1, false));
        var hit = query(null).hits().getFirst();
        assertEquals(2L, hit.message().messageId());
        assertNull(hit.parentRevision());
        assertEquals(0f, hit.score(), 1e-5);
        p.getEpisodic().setAllowedChats(Set.of(2L));
        assertEquals(MemorySearchService.Status.DISABLED, query(null).status());
        assertEquals(0, index.process(1, false));
        assertThrows(IllegalStateException.class, () -> index.backfill(1, 0));
        p.getEpisodic().setAllowedChats(Set.of(1L));
        p.setEnabled(false);
        assertEquals(MemorySearchService.Status.DISABLED, query(null).status());
    }

    @Test
    void actualWorkerStartsAndStops() throws Exception {
        memory.save(msg(1, 1, null, "кино", null));
        var worker = new EmbeddingWorker(index, p);
        try {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!"INDEXED".equals(state(1)) && System.nanoTime() < deadline) Thread.sleep(100);
            assertEquals("INDEXED", state(1));
        } finally {
            worker.stop();
        }
    }

    @Test
    void parentVersionsAndCascade() throws Exception {
        memory.save(
                new ChatMessage(
                        1,
                        2,
                        null,
                        1L,
                        null,
                        "Вася",
                        false,
                        "INCOMING",
                        1L,
                        "TEXT",
                        "да",
                        Instant.ofEpochSecond(102),
                        null));
        assertEquals(1, index.process(1, false));
        memory.save(msg(1, 1, null, "кино", null));
        assertTrue(ids().isEmpty());
        assertEquals(2, index.process(1, false));
        assertEquals(List.of(2L, 1L), ids());
        assertNotNull(query(null).hits().getFirst().parentRevision());
        memory.save(msg(1, 1, null, "бассейн", Instant.ofEpochSecond(200)));
        assertTrue(ids().isEmpty());
        assertEquals(2, index.process(1, false));
        sql("DELETE FROM chat_messages WHERE message_id=1");
        assertNull(state(1));
        assertEquals("PENDING", state(2));
        assertTrue(ids().isEmpty());
        assertEquals(1, index.process(1, false));
        sql("DELETE FROM chat_messages WHERE chat_id=1");
        assertNull(state(2));
    }

    @Test
    void backfillPagesIdempotenceAndVersionSwitch() throws Exception {
        p.getEpisodic().setIndexingEnabled(false);
        for (int i = 1; i <= 3; i++) memory.save(msg(1, i, null, "старое", null));
        memory.save(msg(1, 4, null, "/memory_on", null));
        p.getEpisodic().setIndexingEnabled(true);
        p.getEpisodic().getSemantic().setBatchSize(2);
        var page = index.backfill(1, 0);
        assertEquals(2, page.scheduled());
        assertEquals(1, index.backfill(1, page.cursor()).scheduled());
        assertNull(state(4));
        memory.save(msg(1, 5, null, "кино", null));
        memory.save(msg(1, 5, null, "дубль", null));
        assertEquals(2, index.process(1, false));
        assertEquals("INDEXED", state(5));
        assertEquals(2, index.process(1, true));
        assertEquals(0, index.backfill(1, 0).scheduled());
        fake.version = "2";
        assertTrue(ids().isEmpty());
        assertEquals(2, index.backfill(1, 0).scheduled());
        assertEquals(2, index.process(1, true));
        assertEquals(2, ids().size());
    }

    @Test
    void restartRetryAndLease() throws Exception {
        memory.save(msg(1, 1, null, "кино", null));
        sql(
                "UPDATE chat_embeddings SET"
                    + " state='PROCESSING',claim=gen_random_uuid(),available_at=now()+interval '1"
                    + " minute'");
        assertEquals(0, index.process(1, false));
        fake.broken = true;
        for (int i = 0; i < 3; i++) {
            sql("UPDATE chat_embeddings SET available_at=now()-interval '1 second'");
            assertEquals(0, new EmbeddingIndex(memory, p, runtime).process(1, false));
        }
        assertEquals("FAILED", state(1));
        fake.broken = false;
        assertEquals(0, index.process(1, false));
        assertEquals(1, index.backfill(1, 0).scheduled());
        assertEquals(1, index.process(1, false));
    }

    @Test
    void telemetryDoesNotIncludeQueryOrSource() throws Exception {
        var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(EmbeddingIndex.class.getPackageName());
        var capture =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        try (var hybrid = hybrid()) {
            save(12345678, null, null, "кино SECRETCONTENT", 100);
            assertEquals(1, index.process(1, false));
            var result = hybrid.search(current(null), new Query("кино SECRETQUERY", 1));
            assertFalse(result.fragments().isEmpty());
            fake.broken = true;
            assertTrue(hybrid.search(current(null), new Query("кино SECRETQUERY", 1)).degraded());
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
        var logs =
                capture.list.stream()
                        .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                        .collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(logs.contains("event=memory_search status=HYBRID"));
        assertTrue(logs.contains("degraded=true"));
        assertTrue(logs.contains("event=memory_embedding operation=query size=1 success=false"));
        assertFalse(
                logs.contains("SECRET")
                        || logs.contains("12345678")
                        || logs.contains("chat_id")
                        || logs.contains("user_id"));
    }

    @Test
    void queueAgeSurvivesRetryAndResetsOnRebuild() throws Exception {
        memory.save(msg(1, 1, null, "first", null));
        memory.save(msg(2, 2, null, "foreign", null));
        sql("UPDATE chat_embeddings SET queued_at=now()-interval '1 hour'");
        fake.broken = true;
        index.process(1, false);
        var stats = index.stats(1).orElseThrow();
        assertEquals(1, stats.pending());
        assertTrue(stats.oldestSeconds() >= 3600);
        fake.broken = false;
        sql("UPDATE chat_embeddings SET available_at=now()");
        assertEquals(1, index.process(1, false));
        assertEquals(1, index.stats(1).orElseThrow().current());
        fake.version = "2";
        assertEquals(1, index.stats(1).orElseThrow().stale());
        assertEquals(1, index.backfill(1, 0).scheduled());
        stats = index.stats(1).orElseThrow();
        assertTrue(stats.oldestSeconds() < 60);
        assertEquals(1, stats.historyRemaining());
        memory.setCapture(1, false);
        assertTrue(index.stats(1).isEmpty());
        p.getEpisodic().setAllowedChats(Set.of(1L));
        assertTrue(index.stats(2).isEmpty());
    }

    @Test
    void rollbackKeepsHistoryAndInvalidatesEdits() throws Exception {
        memory.save(msg(1, 1, null, "first", null));
        assertEquals(1, index.process(1, false));
        var e = p.getEpisodic();
        e.setEnabled(false);
        e.setIndexingEnabled(false);
        e.getSemantic().setEnabled(false);
        e.getSemantic().setIndexingEnabled(false);
        memory.save(msg(1, 1, null, "updated", Instant.ofEpochSecond(200)));
        memory.save(msg(1, 2, null, "new", null));
        assertEquals("updated", memory.find(1, 1).orElseThrow().text());
        assertEquals(2, memory.recent(1, null, 10).size());
        assertNull(state(1));
        assertNull(state(2));
        assertEquals(0, index.process(1, false));
        assertEquals(Status.DISABLED, query(null).status());
    }

    @Test
    void pollingPersistsAndDispatchesDuringInferenceAndParentEditCancelsBatch() throws Exception {
        var messages = mock(KeyedTaskExecutor.class);
        when(messages.submit(anyString(), any())).thenReturn(true);
        var bot = new Bot(null, List.of(), "", messages, null, null, null);
        ReflectionTestUtils.setField(bot, "memory", memory);
        var m = current(null);
        when(m.hasText()).thenReturn(true);
        when(m.getText()).thenReturn("new message");
        var update = new Update();
        update.setMessage(m);
        save(1, null, null, "parent", 100);
        save(2, null, 1L, "child", 101);
        fake.started = new CountDownLatch(1);
        fake.release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(() -> index.process(1, false));
            try {
                assertTrue(fake.started.await(3, TimeUnit.SECONDS));
                pool.submit(() -> bot.consume(List.of(update))).get(2, TimeUnit.SECONDS);
                verify(messages).submit(eq("1:unknown"), any());
                assertEquals("PENDING", state(500));
                assertEquals(2, index.stats(1).orElseThrow().processing());
                memory.save(msg(1, 1, null, "edited", Instant.ofEpochSecond(200)));
                assertEquals("PENDING", state(2));
            } finally {
                fake.release.countDown();
            }
            assertEquals(0, pending.get(4, TimeUnit.SECONDS));
            assertEquals(3, index.process(1, false));
        }
    }

    @Test
    void concurrentWorkersEditsDeletionAndDisable() throws Exception {
        memory.save(msg(1, 1, null, "кино", null));
        memory.save(msg(1, 2, null, "кино", null));
        fake.started = new CountDownLatch(1);
        fake.release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var pending = pool.submit(() -> index.process(1, false));
            try {
                assertTrue(fake.started.await(3, TimeUnit.SECONDS));
                assertEquals(0, new EmbeddingIndex(memory, p, runtime).process(1, false));
                memory.save(msg(1, 1, null, "спорт", Instant.ofEpochSecond(200)));
                sql("DELETE FROM chat_messages WHERE message_id=2");
            } finally {
                fake.release.countDown();
            }
            assertEquals(0, pending.get(4, TimeUnit.SECONDS));
            assertNull(state(2));
            assertEquals("PENDING", state(1));
            assertTrue(ids().isEmpty());
            fake.started = new CountDownLatch(1);
            fake.release = new CountDownLatch(1);
            var next = pool.submit(() -> index.process(1, false));
            try {
                assertTrue(fake.started.await(3, TimeUnit.SECONDS));
                memory.setCapture(1, false);
            } finally {
                fake.release.countDown();
            }
            assertEquals(0, next.get(4, TimeUnit.SECONDS));
            assertNotEquals("INDEXED", state(1));
        }
    }
}

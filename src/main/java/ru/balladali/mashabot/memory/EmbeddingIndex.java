package ru.balladali.mashabot.memory;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.util.*;

@Service
public class EmbeddingIndex {
    private final ChatMemoryService memory;
    private final MemoryProperties p;
    private final EmbeddingRuntime runtime;

    public EmbeddingIndex(ChatMemoryService memory, MemoryProperties p, EmbeddingRuntime runtime) {
        this.memory = memory;
        this.p = p;
        this.runtime = runtime;
    }

    static boolean enqueue(Connection c, ChatMessage m, boolean historical) throws SQLException {
        try (var q =
                c.prepareStatement(
                        """
INSERT INTO chat_embeddings(chat_id,message_id,historical)
SELECT chat_id,message_id,? FROM chat_search_documents WHERE chat_id=? AND message_id=?
ON CONFLICT DO NOTHING
""")) {
            q.setBoolean(1, historical);
            q.setLong(2, m.chatId());
            q.setLong(3, m.messageId());
            return q.executeUpdate() == 1;
        }
    }

    record QueueStats(
            long pending,
            long processing,
            long failed,
            long current,
            long stale,
            long oldestSeconds,
            long historyRemaining) {}

    Optional<QueueStats> stats(long chat) throws SQLException {
        if (!p.semanticIndexing(chat)) return Optional.empty();
        try (var c = memory.scoped(chat)) {
            if (!memory.capture(c, chat)) return Optional.empty();
            var model = runtime.model();
            try (var q =
                    c.prepareStatement(
                            """
SELECT count(*) FILTER (WHERE state='PENDING'),
       count(*) FILTER (WHERE state='PROCESSING'),
       count(*) FILTER (WHERE state='FAILED'),
       count(*) FILTER (WHERE state='INDEXED' AND model_name=? AND model_version=?),
       count(*) FILTER (WHERE state='INDEXED'),
       greatest(0,floor(extract(epoch FROM now() -
           min(queued_at) FILTER (WHERE state IN ('PENDING','PROCESSING')))))::bigint,
       count(*) FILTER (WHERE historical AND state IN ('PENDING','PROCESSING'))
FROM chat_embeddings WHERE chat_id=?
""")) {
                q.setString(1, model.name());
                q.setString(2, model.version());
                q.setLong(3, chat);
                try (var r = q.executeQuery()) {
                    r.next();
                    return Optional.of(
                            new QueueStats(
                                    r.getLong(1),
                                    r.getLong(2),
                                    r.getLong(3),
                                    r.getLong(4),
                                    r.getLong(5) - r.getLong(4),
                                    r.getLong(6),
                                    r.getLong(7)));
                }
            }
        }
    }

    public record Progress(long cursor, int scanned, int scheduled, boolean finished) {}

    /** One explicitly requested page. The caller retains the last committed cursor. */
    public Progress backfill(long chat, long cursor) throws SQLException {
        if (!p.semanticIndexing(chat)) throw new IllegalStateException("Indexing disabled");
        var model = runtime.model();
        int limit = p.getEpisodic().getSemantic().getBatchSize();
        int scanned = 0, scheduled = 0;
        try (var c = memory.scoped(chat)) {
            memory.lock(c, chat);
            if (!memory.capture(c, chat)) throw new IllegalStateException("Capture disabled");
            try (var page =
                            c.prepareStatement(
                                    """
SELECT * FROM chat_messages WHERE chat_id=? AND id>? ORDER BY id LIMIT ?
""");
                    var reset =
                            c.prepareStatement(
                                    """
UPDATE chat_embeddings SET state='PENDING',attempts=0,available_at=now(),
    embedding=NULL,indexed_at=NULL,historical=true
WHERE chat_id=? AND message_id=? AND (state='FAILED' OR
    (state='INDEXED' AND (model_name<>? OR model_version<>?)))
""")) {
                page.setLong(1, chat);
                page.setLong(2, cursor);
                page.setInt(3, limit);
                try (var r = page.executeQuery()) {
                    while (r.next()) {
                        scanned++;
                        cursor = r.getLong("id");
                        var m = ChatMemoryService.row(r);
                        LexicalDocument.insert(c, m);
                        if (enqueue(c, m, true)) scheduled++;
                        else {
                            reset.setLong(1, chat);
                            reset.setLong(2, m.messageId());
                            reset.setString(3, model.name());
                            reset.setString(4, model.version());
                            scheduled += reset.executeUpdate();
                        }
                    }
                }
            }
            c.commit();
            LoggerFactory.getLogger(getClass())
                    .info(
                            "event=memory_backfill scanned={} scheduled={} finished={}",
                            scanned,
                            scheduled,
                            scanned < limit);
            return new Progress(cursor, scanned, scheduled, scanned < limit);
        }
    }

    private record Work(long id, long revision, Long parent, String text) {}

    private List<Work> claim(long chat, UUID token, boolean preferHistory) throws SQLException {
        try (var c = memory.scoped(chat)) {
            if (!memory.capture(c, chat)) return List.of();
            // Exhausted leases must not spin forever if a worker repeatedly crashes.
            try (var expired =
                    c.prepareStatement(
                            """
UPDATE chat_embeddings SET state='FAILED',claim=NULL
WHERE chat_id=? AND state='PROCESSING' AND attempts>=3 AND available_at<=now()
""")) {
                expired.setLong(1, chat);
                expired.executeUpdate();
            }
            try (var q =
                    c.prepareStatement(
                            """
WITH picked AS (
    SELECT chat_id,message_id FROM chat_embeddings
    WHERE chat_id=? AND state IN ('PENDING','PROCESSING') AND attempts<3 AND available_at<=now()
    ORDER BY historical<>?,available_at,message_id LIMIT ? FOR UPDATE SKIP LOCKED
), leased AS (
    UPDATE chat_embeddings e SET state='PROCESSING',claim=?,
        attempts=attempts+1,available_at=now()+interval '60 seconds'
    FROM picked a WHERE e.chat_id=a.chat_id AND e.message_id=a.message_id
    RETURNING e.chat_id,e.message_id
)
SELECT m.*,d.revision,pd.revision AS parent_revision,
       parent.sender_display_name AS parent_author,parent.text_content AS parent_text
FROM leased JOIN chat_messages m USING(chat_id,message_id)
JOIN chat_search_documents d USING(chat_id,message_id)
LEFT JOIN chat_messages parent ON parent.chat_id=m.chat_id
    AND parent.message_id=m.reply_to_message_id
    AND parent.thread_id IS NOT DISTINCT FROM m.thread_id
    AND (parent.telegram_date,parent.message_id)<(m.telegram_date,m.message_id)
LEFT JOIN chat_search_documents pd ON pd.chat_id=parent.chat_id
    AND pd.message_id=parent.message_id
ORDER BY m.message_id
""")) {
                q.setLong(1, chat);
                q.setBoolean(2, preferHistory);
                q.setInt(3, p.getEpisodic().getSemantic().getBatchSize());
                q.setObject(4, token);
                List<Work> batch = new ArrayList<>();
                try (var r = q.executeQuery()) {
                    while (r.next()) {
                        var m = ChatMemoryService.row(r);
                        Long parent = (Long) r.getObject("parent_revision");
                        String text = LexicalDocument.content(m);
                        if (parent != null)
                            text +=
                                    "\n"
                                            + Objects.toString(r.getString("parent_author"), "")
                                            + ": "
                                            + r.getString("parent_text");
                        batch.add(new Work(m.messageId(), r.getLong("revision"), parent, text));
                    }
                }
                c.commit();
                return batch;
            }
        }
    }

    int process(long chat, boolean preferHistory) throws SQLException {
        if (!p.semanticIndexing(chat)) return 0;
        var model = runtime.model();
        UUID token = UUID.randomUUID();
        var batch = claim(chat, token, preferHistory);
        if (batch.isEmpty()) return 0;
        long start = System.nanoTime();
        List<String> encoded;
        try {
            encoded = runtime.documents(batch.stream().map(Work::text).toList());
        } catch (Exception failure) {
            fail(chat, token);
            LoggerFactory.getLogger(getClass())
                    .warn(
                            "event=embedding_batch_error type={} size={} duration_ms={}",
                            failure.getClass().getSimpleName(),
                            batch.size(),
                            (System.nanoTime() - start) / 1000000);
            return 0;
        }
        try (var c = memory.scoped(chat)) {
            memory.lock(c, chat);
            if (!p.semanticIndexing(chat) || !memory.capture(c, chat)) return 0;
            int count = 0;
            try (var q =
                    c.prepareStatement(
                            """
UPDATE chat_embeddings e SET state='INDEXED',claim=NULL,embedding=?::vector,
    model_name=?,model_version=?,revision=?,parent_revision=?,indexed_at=now(),attempts=0
FROM chat_messages m JOIN chat_search_documents d USING(chat_id,message_id)
LEFT JOIN chat_messages parent ON parent.chat_id=m.chat_id
    AND parent.message_id=m.reply_to_message_id
    AND parent.thread_id IS NOT DISTINCT FROM m.thread_id
    AND (parent.telegram_date,parent.message_id)<(m.telegram_date,m.message_id)
LEFT JOIN chat_search_documents pd ON pd.chat_id=parent.chat_id
    AND pd.message_id=parent.message_id
WHERE e.chat_id=? AND e.message_id=? AND e.claim=? AND e.state='PROCESSING'
    AND m.chat_id=e.chat_id AND m.message_id=e.message_id
    AND d.revision=? AND pd.revision IS NOT DISTINCT FROM ?::bigint
""")) {
                for (int i = 0; i < batch.size(); i++) {
                    var work = batch.get(i);
                    q.setString(1, encoded.get(i));
                    q.setString(2, model.name());
                    q.setString(3, model.version());
                    q.setLong(4, work.revision());
                    q.setObject(5, work.parent(), Types.BIGINT);
                    q.setLong(6, chat);
                    q.setLong(7, work.id());
                    q.setObject(8, token);
                    q.setLong(9, work.revision());
                    q.setObject(10, work.parent(), Types.BIGINT);
                    count += q.executeUpdate();
                }
            }
            c.commit();
            LoggerFactory.getLogger(getClass())
                    .info(
                            "event=embedding_batch_done indexed={} size={} duration_ms={}",
                            count,
                            batch.size(),
                            (System.nanoTime() - start) / 1000000);
            return count;
        }
    }

    private void fail(long chat, UUID token) throws SQLException {
        try (var c = memory.scoped(chat);
                var q =
                        c.prepareStatement(
                                """
                                UPDATE chat_embeddings SET claim=NULL,
                                    state=CASE WHEN attempts>=3 THEN 'FAILED' ELSE 'PENDING' END,
                                    available_at=now()+interval '5 seconds'*least(attempts,3)
                                WHERE chat_id=? AND claim=?
                                """)) {
            q.setLong(1, chat);
            q.setObject(2, token);
            q.executeUpdate();
            c.commit();
        }
    }
}

package ru.balladali.mashabot.memory;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.sql.*;
import java.time.Instant;
import java.util.*;

@Service
public class SemanticMemorySearch implements MemorySearchService {
    private final ChatMemoryService memory;
    private final MemoryProperties p;
    private final EmbeddingRuntime runtime;
    private final LexicalMemorySearch lexical;

    public SemanticMemorySearch(
            ChatMemoryService memory,
            MemoryProperties p,
            EmbeddingRuntime runtime,
            LexicalMemorySearch lexical) {
        this.memory = memory;
        this.p = p;
        this.runtime = runtime;
        this.lexical = lexical;
    }

    @Override
    public Result search(Message current, Query query) {
        return candidates(current, query, Integer.MAX_VALUE, true);
    }

    Result candidates(Message current, Query query, int budgetMillis, boolean fallback) {
        long chat = current.getChatId();
        var config = p.getEpisodic();
        if (!config.isEnabled() || !config.getSemantic().isEnabled() || !p.allowsEpisodic(chat))
            return new Result(Status.DISABLED, List.of());
        try {
            try (var c = memory.scoped(chat)) {
                if (!memory.capture(c, chat)) return new Result(Status.DISABLED, List.of());
            }
            var model = runtime.model();
            String vector = runtime.query(query.text(), budgetMillis);
            var cutoff = Timestamp.from(Instant.ofEpochSecond(current.getDate()));
            try (var c = memory.scoped(chat);
                    var q =
                            c.prepareStatement(
                                    """
SELECT m.*,e.revision,e.parent_revision,1-(e.embedding <=> ?::vector) AS score
FROM chat_embeddings e JOIN chat_messages m USING(chat_id,message_id)
JOIN chat_search_documents d USING(chat_id,message_id)
LEFT JOIN chat_messages parent ON parent.chat_id=m.chat_id
    AND parent.message_id=m.reply_to_message_id
    AND parent.thread_id IS NOT DISTINCT FROM m.thread_id
    AND (parent.telegram_date,parent.message_id)<(m.telegram_date,m.message_id)
LEFT JOIN chat_search_documents pd ON pd.chat_id=parent.chat_id
    AND pd.message_id=parent.message_id
WHERE e.chat_id=? AND e.state='INDEXED' AND e.model_name=? AND e.model_version=?
    AND e.revision=d.revision AND e.parent_revision IS NOT DISTINCT FROM pd.revision
    AND (? OR m.thread_id IS NOT DISTINCT FROM ?)
    AND (m.telegram_date,m.message_id)<(?,?) AND m.message_id<>?
    AND (m.edited_at IS NULL OR m.edited_at<?)
    AND (pd.revision IS NULL OR parent.edited_at IS NULL OR parent.edited_at<?)
    AND coalesce((SELECT capture_enabled FROM chat_memory_settings WHERE chat_id=?),?)
ORDER BY score DESC, m.telegram_date DESC, m.message_id DESC LIMIT ?
""")) {
                q.setString(1, vector);
                q.setLong(2, chat);
                q.setString(3, model.name());
                q.setString(4, model.version());
                q.setBoolean(5, config.getScope() == MemoryProperties.Scope.CURRENT_CHAT);
                q.setObject(6, current.getMessageThreadId(), Types.BIGINT);
                q.setTimestamp(7, cutoff);
                q.setLong(8, current.getMessageId());
                q.setLong(9, current.getMessageId());
                q.setTimestamp(10, cutoff);
                q.setTimestamp(11, cutoff);
                q.setLong(12, chat);
                q.setBoolean(13, p.getCapture().isDefaultChatEnabled());
                q.setInt(14, query.limit());
                List<Hit> hits = new ArrayList<>();
                try (var r = q.executeQuery()) {
                    while (r.next())
                        hits.add(
                                new Hit(
                                        ChatMemoryService.row(r),
                                        r.getLong("revision"),
                                        (Long) r.getObject("parent_revision"),
                                        r.getFloat("score")));
                }
                return new Result(Status.SEMANTIC, hits);
            }
        } catch (Exception failure) {
            LoggerFactory.getLogger(getClass())
                    .warn(
                            "event=semantic_search_error type={}",
                            failure.getClass().getSimpleName());
            if (!fallback || !config.isLexicalEnabled())
                return new Result(Status.UNAVAILABLE, List.of());
            var result = lexical.search(current, query);
            return result.status() == Status.LEXICAL
                    ? new Result(Status.LEXICAL_FALLBACK, result.hits())
                    : result;
        }
    }
}

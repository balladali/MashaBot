package ru.balladali.mashabot.memory;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Service
public class LexicalMemorySearch implements MemorySearchService {
    private final ChatMemoryService memory;
    private final MemoryProperties properties;

    public LexicalMemorySearch(ChatMemoryService memory, MemoryProperties properties) {
        this.memory = memory;
        this.properties = properties;
    }

    // Only the candidate pass relaxes AND to OR, so query terms can span two messages.
    // The operator substitution is on PostgreSQL's parsed plain query, never on user SQL.
    private static final String SEARCH =
            """
WITH q AS (
    SELECT plainto_tsquery('russian', ?) AS ru, plainto_tsquery('simple', ?) AS exact
), visible AS NOT MATERIALIZED (
    SELECT m.* FROM chat_messages m
    WHERE m.chat_id=? AND (? OR m.thread_id IS NOT DISTINCT FROM ?)
      AND (m.telegram_date,m.message_id)<(?,?) AND m.message_id<>?
      AND (m.edited_at IS NULL OR m.edited_at < ?)
      AND coalesce((SELECT capture_enabled FROM chat_memory_settings WHERE chat_id=?),?)
), matching AS (
    SELECT d.chat_id, d.message_id, m.thread_id
    FROM chat_search_documents d JOIN visible m USING (chat_id,message_id) CROSS JOIN q
    WHERE d.terms @@ (replace(q.ru::text, ' & ', ' | ')::tsquery
                    || replace(q.exact::text, ' & ', ' | ')::tsquery)
), candidates AS (
    SELECT chat_id, message_id FROM matching
    UNION
    SELECT m.chat_id, m.message_id FROM matching a
    JOIN visible m ON m.chat_id=a.chat_id AND m.reply_to_message_id=a.message_id
        AND m.thread_id IS NOT DISTINCT FROM a.thread_id
), scoped AS (
    SELECT m.*, d.revision, pd.revision AS parent_revision,
           setweight(d.terms,'A') || coalesce(pd.terms,''::tsvector) AS document
    FROM candidates a
    JOIN visible m USING (chat_id,message_id)
    JOIN chat_search_documents d USING (chat_id,message_id)
    LEFT JOIN visible p ON p.chat_id=m.chat_id AND p.message_id=m.reply_to_message_id
        AND p.thread_id IS NOT DISTINCT FROM m.thread_id
        AND (p.telegram_date,p.message_id)<(m.telegram_date,m.message_id)
    LEFT JOIN chat_search_documents pd ON pd.chat_id=p.chat_id AND pd.message_id=p.message_id
)
SELECT scoped.*,
       greatest(ts_rank_cd(document,q.ru),ts_rank_cd(document,q.exact)) AS score
FROM scoped CROSS JOIN q
WHERE document @@ q.ru OR document @@ q.exact
ORDER BY score DESC, telegram_date DESC, message_id DESC LIMIT ?
""";

    @Override
    public Result search(Message current, Query query) {
        long chat = current.getChatId();
        var config = properties.getEpisodic();
        if (!config.isEnabled() || !config.isLexicalEnabled() || !properties.allowsEpisodic(chat))
            return new Result(Status.DISABLED, List.of());
        var cutoff = Timestamp.from(Instant.ofEpochSecond(current.getDate()));
        String text = LexicalDocument.normalize(query.text());
        try (var c = memory.scoped(chat)) {
            if (!memory.capture(c, chat)) return new Result(Status.DISABLED, List.of());
            try (var q = c.prepareStatement(SEARCH)) {
                q.setString(1, text);
                q.setString(2, text);
                q.setLong(3, chat);
                q.setBoolean(4, config.getScope() == MemoryProperties.Scope.CURRENT_CHAT);
                q.setObject(5, current.getMessageThreadId(), java.sql.Types.BIGINT);
                q.setTimestamp(6, cutoff);
                q.setLong(7, current.getMessageId());
                q.setLong(8, current.getMessageId());
                q.setTimestamp(9, cutoff);
                q.setLong(10, chat);
                q.setBoolean(11, properties.getCapture().isDefaultChatEnabled());
                q.setInt(12, query.limit());
                var hits = new ArrayList<Hit>();
                try (var rows = q.executeQuery()) {
                    while (rows.next())
                        hits.add(
                                new Hit(
                                        ChatMemoryService.row(rows),
                                        rows.getLong("revision"),
                                        (Long) rows.getObject("parent_revision"),
                                        rows.getFloat("score")));
                }
                return new Result(Status.LEXICAL, hits);
            }
        } catch (SQLException failure) {
            LoggerFactory.getLogger(getClass())
                    .warn("event=lexical_search_error state={}", failure.getSQLState());
            return new Result(Status.UNAVAILABLE, List.of());
        }
    }
}

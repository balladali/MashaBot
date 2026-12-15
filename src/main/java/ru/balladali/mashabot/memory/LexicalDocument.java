package ru.balladali.mashabot.memory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Objects;

/**
 * The immutable part of a document. The direct parent's current revision is joined at read time.
 */
final class LexicalDocument {
    private LexicalDocument() {}

    static String normalize(String text) {
        return text.strip().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    static String content(ChatMessage m) {
        String text = m.text();
        if (text == null || text.isBlank() || text.stripLeading().startsWith("/")) return "";
        return normalize(
                Objects.toString(m.displayName(), "")
                        + " "
                        + Objects.toString(m.username(), "")
                        + " "
                        + text);
    }

    static void insert(Connection c, ChatMessage m) throws SQLException {
        String text = content(m);
        if (text.isEmpty()) return;
        try (var q =
                c.prepareStatement(
                        """
                        INSERT INTO chat_search_documents(chat_id, message_id, terms)
                        VALUES (?, ?, to_tsvector('russian', ?) || to_tsvector('simple', ?))
                        ON CONFLICT (chat_id, message_id) DO NOTHING
                        """)) {
            q.setLong(1, m.chatId());
            q.setLong(2, m.messageId());
            q.setString(3, text);
            q.setString(4, text);
            q.executeUpdate();
        }
    }
}

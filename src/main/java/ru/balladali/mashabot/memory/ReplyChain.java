package ru.balladali.mashabot.memory;

import java.sql.SQLException;
import java.util.*;

final class ReplyChain {
    private ReplyChain() {}

    interface Lookup {
        ChatMessage find(long id) throws SQLException;
    }

    static void append(
            ChatMessage source, int depth, Map<Long, ChatMessage> selected, Lookup lookup)
            throws SQLException {
        Long parent = source.replyId();
        Set<Long> visited = new HashSet<>();
        visited.add(source.messageId());
        for (int i = 0; parent != null && i < depth && visited.add(parent); i++) {
            var item = lookup.find(parent);
            if (item == null || item.chatId() != source.chatId() || item.messageId() != parent)
                break;
            selected.put(item.messageId(), item);
            parent = item.replyId();
        }
    }
}

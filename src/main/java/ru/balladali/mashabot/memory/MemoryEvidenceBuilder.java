package ru.balladali.mashabot.memory;

import org.springframework.stereotype.Component;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import ru.balladali.mashabot.memory.MemorySearchService.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeoutException;

@Component
public final class MemoryEvidenceBuilder {
    private final ChatMemoryService memory;
    private final MemoryProperties p;

    public MemoryEvidenceBuilder(ChatMemoryService memory, MemoryProperties p) {
        this.memory = memory;
        this.p = p;
    }

    // One scoped snapshot. Direct replies may record a later cancellation outside the time window.
    private static final String CONTEXT =
            """
WITH RECURSIVE visible AS NOT MATERIALIZED (
    SELECT m.*,d.revision FROM chat_messages m
    JOIN chat_search_documents d USING(chat_id,message_id)
    WHERE m.chat_id=? AND (? OR m.thread_id IS NOT DISTINCT FROM ?)
      AND (m.telegram_date,m.message_id)<(?,?) AND m.message_id<>?
      AND (m.edited_at IS NULL OR m.edited_at<?)
), roots AS (
    SELECT m.* FROM visible m WHERE m.message_id=ANY(?)
), chain AS (
    SELECT message_id AS root,0 AS depth,r.* FROM roots r
    UNION ALL
    SELECT c.root,c.depth+1,m.* FROM chain c JOIN visible m
      ON m.message_id=c.reply_to_message_id AND m.thread_id IS NOT DISTINCT FROM c.thread_id
      AND (m.telegram_date,m.message_id)<(c.telegram_date,c.message_id)
    WHERE c.depth<2
)
SELECT * FROM chain
UNION ALL
SELECT r.message_id,3,n.* FROM roots r CROSS JOIN LATERAL (
    (SELECT * FROM visible v WHERE v.thread_id IS NOT DISTINCT FROM r.thread_id
       AND v.reply_to_message_id=r.message_id
       AND (v.telegram_date,v.message_id)>(r.telegram_date,r.message_id)
     ORDER BY telegram_date DESC,message_id DESC LIMIT 1)
    UNION ALL
    (SELECT * FROM visible v WHERE v.thread_id IS NOT DISTINCT FROM r.thread_id
       AND (v.telegram_date,v.message_id)<(r.telegram_date,r.message_id)
       AND v.telegram_date>=r.telegram_date-interval '5 minutes'
     ORDER BY telegram_date DESC,message_id DESC LIMIT 1)
    UNION ALL
    (SELECT * FROM visible v WHERE v.thread_id IS NOT DISTINCT FROM r.thread_id
       AND (v.telegram_date,v.message_id)>(r.telegram_date,r.message_id)
       AND v.telegram_date<=r.telegram_date+interval '5 minutes'
     ORDER BY telegram_date,message_id LIMIT 1)
) n
""";

    private static final Comparator<ChatMessage> TIME =
            Comparator.comparing(ChatMessage::date).thenComparingLong(ChatMessage::messageId);

    private static class Window {
        final Map<Long, ChatMessage> chain = new HashMap<>();
        final List<ChatMessage> adjacent = new ArrayList<>();
        long revision;
        Long parentRevision;
    }

    Result build(Message current, Query query, Status status, List<Hit> ranked, long deadline)
            throws Exception {
        long chat = current.getChatId();
        var config = p.getEpisodic();
        if (!config.isEnabled() || !p.allowsEpisodic(chat))
            return new Result(Status.DISABLED, List.of());
        check(deadline);
        var cutoff = Timestamp.from(java.time.Instant.ofEpochSecond(current.getDate()));
        Map<Long, Window> windows = new HashMap<>();
        try (var c = memory.scoped(chat, true)) {
            if (!memory.capture(c, chat)) return new Result(Status.DISABLED, List.of());
            check(deadline);
            try (var q = c.prepareStatement(CONTEXT)) {
                q.setLong(1, chat);
                q.setBoolean(2, config.getScope() == MemoryProperties.Scope.CURRENT_CHAT);
                q.setObject(3, current.getMessageThreadId(), Types.BIGINT);
                q.setTimestamp(4, cutoff);
                q.setLong(5, current.getMessageId());
                q.setLong(6, current.getMessageId());
                q.setTimestamp(7, cutoff);
                q.setArray(
                        8,
                        c.createArrayOf(
                                "bigint",
                                ranked.stream()
                                        .map(h -> h.message().messageId())
                                        .toArray(Long[]::new)));
                try (var rows = q.executeQuery()) {
                    while (rows.next()) {
                        var window =
                                windows.computeIfAbsent(rows.getLong("root"), id -> new Window());
                        int depth = rows.getInt("depth");
                        var item = ChatMemoryService.row(rows);
                        if (depth == 3) window.adjacent.add(item);
                        else window.chain.put(item.messageId(), item);
                        if (depth == 0) window.revision = rows.getLong("revision");
                        if (depth == 1) window.parentRevision = rows.getLong("revision");
                    }
                }
            }
        }
        check(deadline);
        List<Hit> valid = new ArrayList<>();
        List<LinkedHashMap<Long, ChatMessage>> groups = new ArrayList<>();
        for (var hit : ranked) {
            long id = hit.message().messageId();
            var w = windows.get(id);
            if (w == null
                    || w.revision != hit.revision()
                    || !Objects.equals(w.parentRevision, hit.parentRevision())) continue;
            var anchor = w.chain.get(id);
            if (anchor == null || query.workingIds().contains(id)) continue;
            var group = new LinkedHashMap<Long, ChatMessage>();
            group.put(id, anchor);
            ReplyChain.append(anchor, 2, group, w.chain::get);
            w.adjacent.sort(
                    Comparator.comparing((ChatMessage m) -> !Objects.equals(m.replyId(), id))
                            .thenComparing(TIME.reversed()));
            for (var item : w.adjacent) group.putIfAbsent(item.messageId(), item);
            group.keySet().removeAll(query.workingIds());
            merge(groups, group);
            valid.add(new Hit(anchor, w.revision, w.parentRevision, hit.score()));
        }
        return pack(status, valid, groups, config.getRetrieval());
    }

    private static void check(long deadline) throws TimeoutException {
        if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline)
            throw new TimeoutException();
    }

    static void merge(
            List<LinkedHashMap<Long, ChatMessage>> groups, LinkedHashMap<Long, ChatMessage> next) {
        int first = -1;
        for (int i = 0; i < groups.size(); i++) {
            var group = groups.get(i);
            if (Collections.disjoint(group.keySet(), next.keySet())) continue;
            if (first < 0) first = i;
            else {
                groups.get(first).putAll(group);
                groups.remove(i--);
            }
        }
        if (first < 0) groups.add(next);
        else groups.get(first).putAll(next);
    }

    static Result pack(
            Status status,
            List<Hit> hits,
            List<LinkedHashMap<Long, ChatMessage>> groups,
            MemoryProperties.Retrieval limits) {
        List<Fragment> fragments = new ArrayList<>();
        Set<Long> included = new HashSet<>();
        int remaining = limits.getTotalCharacters();
        for (var group : groups) {
            if (fragments.size() >= limits.getMaxFragments()) break;
            int separator = fragments.isEmpty() ? 0 : 2;
            int budget = Math.min(remaining - separator, limits.getFragmentCharacters());
            // Keep the leading source, its direct parent and latest reply together.
            // An isolated "yes" or a plan stripped of its cancellation is misleading.
            var source = group.values().iterator().next();
            var essential = new LinkedHashSet<ChatMessage>();
            essential.add(source);
            if (group.containsKey(source.replyId())) essential.add(group.get(source.replyId()));
            group.values().stream()
                    .filter(m -> Objects.equals(m.replyId(), source.messageId()))
                    .max(TIME)
                    .ifPresent(essential::add);
            int minimum = essential.stream().mapToInt(m -> m.formatted().length() + 1).sum() - 1;
            if (minimum > budget) continue;
            List<ChatMessage> kept = new ArrayList<>(essential);
            budget -= minimum;
            for (var m : group.values()) {
                if (essential.contains(m)) continue;
                int size = m.formatted().length() + 1;
                if (size > budget) continue;
                kept.add(m);
                budget -= size;
            }
            kept.forEach(m -> included.add(m.messageId()));
            kept.sort(TIME);
            var fragment = new Fragment(kept);
            fragments.add(fragment);
            remaining -= fragment.text().length() + separator;
        }
        return new Result(
                status,
                hits.stream().filter(h -> included.contains(h.message().messageId())).toList(),
                fragments);
    }
}

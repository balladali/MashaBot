package ru.balladali.mashabot.memory;

import ru.balladali.mashabot.memory.MemorySearchService.Hit;

import java.util.*;

/**
 * Ranks vote once per source per list. Cosine is gated before fusion, never compared with FTS
 * scores.
 */
final class HybridRanking {
    private HybridRanking() {}

    static List<Hit> rank(
            long chat,
            Long topic,
            MemoryProperties.Episodic config,
            MemorySearchService.Query query,
            List<Hit> lexical,
            List<Hit> semantic) {
        var limits = config.getRetrieval();
        Map<Long, Hit> sources = new HashMap<>();
        Map<Long, Double> scores = new HashMap<>();
        Set<Long> conflicts = new HashSet<>();
        for (int channel = 0; channel < 2; channel++) {
            var hits = channel == 0 ? lexical : semantic;
            Set<Long> seen = new HashSet<>();
            int rank = 0;
            for (var hit : hits) {
                var msg = hit.message();
                long id = msg.messageId();
                if (msg.chatId() != chat
                        || (config.getScope() != MemoryProperties.Scope.CURRENT_CHAT
                                && !Objects.equals(msg.threadId(), topic))
                        || !seen.add(id)) continue;
                rank++;
                if (query.workingIds().contains(id) || !Float.isFinite(hit.score())) continue;
                Hit previous = sources.putIfAbsent(id, hit);
                if (previous != null
                        && (previous.revision() != hit.revision()
                                || !Objects.equals(
                                        previous.parentRevision(), hit.parentRevision())))
                    conflicts.add(id);
                if (channel == 1 && hit.score() < limits.getMinCosine() && !scores.containsKey(id))
                    continue;
                scores.merge(id, 1.0 / (limits.getRrfK() + rank), Double::sum);
            }
        }
        return scores.entrySet().stream()
                .filter(e -> !conflicts.contains(e.getKey()))
                .sorted(
                        Map.Entry.<Long, Double>comparingByValue()
                                .reversed()
                                .thenComparing(
                                        e -> sources.get(e.getKey()).message().date(),
                                        Comparator.reverseOrder())
                                .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .limit(Math.min(query.limit(), limits.getResultLimit()))
                .map(
                        e -> {
                            var h = sources.get(e.getKey());
                            return new Hit(
                                    h.message(),
                                    h.revision(),
                                    h.parentRevision(),
                                    e.getValue().floatValue());
                        })
                .toList();
    }
}

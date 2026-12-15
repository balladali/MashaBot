package ru.balladali.mashabot.memory;

import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.List;

public interface MemorySearchService {
    enum Status {
        HYBRID,
        SEMANTIC_FALLBACK,
        LEXICAL,
        SEMANTIC,
        LEXICAL_FALLBACK,
        DISABLED,
        UNAVAILABLE
    }

    record Query(String text, int limit, java.util.Set<Long> workingIds) {
        public Query(String text, int limit) {
            this(text, limit, java.util.Set.of());
        }

        public Query {
            workingIds = java.util.Set.copyOf(workingIds);
            if (text == null
                    || text.isBlank()
                    || text.length() > 512
                    || text.indexOf(0) >= 0
                    || limit < 1
                    || limit > 30) throw new IllegalArgumentException("Invalid search query");
        }
    }

    record Hit(ChatMessage message, long revision, Long parentRevision, float score) {}

    record Fragment(List<ChatMessage> messages) {
        public Fragment {
            messages = List.copyOf(messages);
        }

        public String text() {
            return messages.stream()
                    .map(ChatMessage::formatted)
                    .collect(java.util.stream.Collectors.joining("\n"));
        }
    }

    record Result(Status status, List<Hit> hits, List<Fragment> fragments) {
        public Result(Status status, List<Hit> hits) {
            this(status, hits, List.of());
        }

        public boolean degraded() {
            return status == Status.LEXICAL_FALLBACK
                    || status == Status.SEMANTIC_FALLBACK
                    || status == Status.UNAVAILABLE;
        }

        public Result {
            hits = List.copyOf(hits);
            fragments = List.copyOf(fragments);
        }
    }

    /** Authority and cutoff come exclusively from the incoming Telegram message. */
    Result search(Message current, Query query);
}

package ru.balladali.mashabot.memory;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;

@Component
final class EmbeddingWorker {
    private final EmbeddingIndex index;
    private final MemoryProperties p;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("memory-index").factory());
    private int round;

    EmbeddingWorker(EmbeddingIndex index, MemoryProperties p) {
        this.index = index;
        this.p = p;
    }

    @PostConstruct
    void start() {
        if (p.getEpisodic().getAllowedChats().stream().anyMatch(p::semanticIndexing))
            executor.scheduleWithFixedDelay(this::tick, 1, 2, TimeUnit.SECONDS);
    }

    private void tick() {
        boolean history = ++round % 4 == 0;
        for (long chat : p.getEpisodic().getAllowedChats()) {
            if (executor.isShutdown()) return;
            try {
                index.process(chat, history);
                if (round % 30 == 1)
                    index.stats(chat)
                            .ifPresent(
                                    s ->
                                            LoggerFactory.getLogger(getClass())
                                                    .info(
                                                            "event=memory_queue pending={}"
                                                                    + " processing={} failed={}"
                                                                    + " current={} stale={}"
                                                                    + " oldest_seconds={}"
                                                                    + " history_remaining={}",
                                                            s.pending(),
                                                            s.processing(),
                                                            s.failed(),
                                                            s.current(),
                                                            s.stale(),
                                                            s.oldestSeconds(),
                                                            s.historyRemaining()));
            } catch (Exception failure) {
                LoggerFactory.getLogger(getClass())
                        .warn(
                                "event=embedding_worker_error type={}",
                                failure.getClass().getSimpleName());
            }
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(6, TimeUnit.SECONDS);
    }
}

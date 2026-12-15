package ru.balladali.mashabot.memory;

import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.telegram.telegrambots.meta.api.objects.message.Message;

import java.util.*;
import java.util.concurrent.*;

@Service
@Primary
public final class HybridMemorySearch implements MemorySearchService, AutoCloseable {
    private final LexicalMemorySearch lexical;
    private final SemanticMemorySearch semantic;
    private final MemoryEvidenceBuilder evidence;
    private final MemoryProperties p;
    private final ThreadPoolExecutor searches =
            new ThreadPoolExecutor(
                    0,
                    2,
                    30,
                    TimeUnit.SECONDS,
                    new SynchronousQueue<>(),
                    Thread.ofPlatform().daemon().name("memory-retrieval-", 0).factory());

    public HybridMemorySearch(
            LexicalMemorySearch lexical,
            SemanticMemorySearch semantic,
            MemoryEvidenceBuilder evidence,
            MemoryProperties p) {
        this.lexical = lexical;
        this.semantic = semantic;
        this.evidence = evidence;
        this.p = p;
    }

    private static Result empty(Status status) {
        return new Result(status, List.of());
    }

    @Override
    public Result search(Message current, Query query) {
        var config = p.getEpisodic();
        if (!config.isEnabled()
                || !p.allowsEpisodic(current.getChatId())
                || !(config.isLexicalEnabled() || config.getSemantic().isEnabled()))
            return empty(Status.DISABLED);
        long start = System.nanoTime();
        Result result = execute(current, query, config.getRetrieval().getTimeoutMillis());
        LoggerFactory.getLogger(getClass())
                .info(
                        "event=memory_search status={} degraded={} hits={} fragments={}"
                                + " duration_ms={}",
                        result.status(),
                        result.degraded(),
                        result.hits().size(),
                        result.fragments().size(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        return result;
    }

    private Result execute(Message current, Query query, int timeout) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        Future<Result> task = null;
        try {
            task = searches.submit(() -> retrieve(current, query, deadline));
            return task.get(timeout, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException
                | ExecutionException
                | TimeoutException
                | InterruptedException e) {
            if (task != null) task.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LoggerFactory.getLogger(getClass())
                    .warn("event=memory_retrieval_error type={}", e.getClass().getSimpleName());
            return empty(Status.UNAVAILABLE);
        }
    }

    private Result retrieve(Message current, Query query, long deadline) throws Exception {
        var config = p.getEpisodic();
        var r = config.getRetrieval();
        boolean useLex = config.isLexicalEnabled(), useSem = config.getSemantic().isEnabled();
        var l =
                useLex
                        ? lexical.search(current, new Query(query.text(), r.getLexicalCandidates()))
                        : empty(Status.DISABLED);
        if (useLex && l.status() == Status.DISABLED) return empty(Status.DISABLED);
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining <= 0 || Thread.currentThread().isInterrupted())
            return empty(Status.UNAVAILABLE);
        var s =
                useSem
                        ? semantic.candidates(
                                current,
                                new Query(query.text(), r.getSemanticCandidates()),
                                (int) Math.max(1, remaining * 2 / 3),
                                false)
                        : empty(Status.DISABLED);
        if (useSem && s.status() == Status.DISABLED) return empty(Status.DISABLED);
        Status status;
        if (l.status() == Status.LEXICAL && s.status() == Status.SEMANTIC) status = Status.HYBRID;
        else if (l.status() == Status.LEXICAL)
            status = useSem ? Status.LEXICAL_FALLBACK : Status.LEXICAL;
        else if (s.status() == Status.SEMANTIC)
            status = useLex ? Status.SEMANTIC_FALLBACK : Status.SEMANTIC;
        else return empty(Status.UNAVAILABLE);
        Integer thread = current.getMessageThreadId();
        var ranked =
                HybridRanking.rank(
                        current.getChatId(),
                        thread == null ? null : thread.longValue(),
                        config,
                        query,
                        l.hits(),
                        s.hits());
        if (ranked.isEmpty()) return empty(status);
        return evidence.build(current, query, status, ranked, deadline);
    }

    @Override
    public void close() throws InterruptedException {
        searches.shutdownNow();
        searches.awaitTermination(5, TimeUnit.SECONDS);
    }
}

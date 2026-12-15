package ru.balladali.mashabot.memory;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;

/** One bounded CPU lane for both reads and indexing. Never run inference on the caller. */
@Component
public final class EmbeddingRuntime implements AutoCloseable {
    private final Optional<EmbeddingProvider> provider;
    private final int timeout;
    private final ThreadPoolExecutor lane =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(1),
                    Thread.ofPlatform().daemon().name("memory-cpu").factory(),
                    new ThreadPoolExecutor.AbortPolicy());

    public EmbeddingRuntime(Optional<EmbeddingProvider> provider, MemoryProperties p) {
        this.provider = provider;
        timeout = p.getEpisodic().getSemantic().getTimeoutMillis();
    }

    EmbeddingProvider.Model model() {
        return provider.orElseThrow(() -> new IllegalStateException("Missing embedding provider"))
                .model();
    }

    String query(String text) throws Exception {
        return query(text, timeout);
    }

    String query(String text, int budgetMillis) throws Exception {
        return run(
                "query",
                1,
                () -> vector(provider.orElseThrow().embedQuery(text)),
                Math.min(timeout, budgetMillis));
    }

    List<String> documents(List<String> texts) throws Exception {
        if (texts.isEmpty() || texts.size() > 16)
            throw new IllegalArgumentException("Invalid batch");
        return run(
                "documents",
                texts.size(),
                () -> {
                    var results = provider.orElseThrow().embedDocuments(texts);
                    if (results.size() != texts.size())
                        throw new IllegalStateException("Incomplete embedding batch");
                    return results.stream().map(EmbeddingRuntime::vector).toList();
                },
                timeout);
    }

    private <T> T run(String operation, int size, Callable<T> work, int budgetMillis)
            throws Exception {
        long start = System.nanoTime();
        boolean success = false;
        Future<T> task = null;
        try {
            task = lane.submit(work);
            T value = task.get(budgetMillis, TimeUnit.MILLISECONDS);
            success = true;
            return value;
        } catch (TimeoutException | InterruptedException e) {
            if (task != null) task.cancel(true);
            lane.purge();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw e;
        } finally {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .info(
                            "event=memory_embedding operation={} size={} success={} duration_ms={}",
                            operation,
                            size,
                            success,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
    }

    static String vector(float[] values) {
        if (values.length != EmbeddingProvider.DIMENSIONS)
            throw new IllegalArgumentException("Wrong dimension");
        double sum = 0;
        for (float x : values) sum += (double) x * x;
        if (!Double.isFinite(sum) || sum == 0) throw new IllegalArgumentException("Invalid vector");
        double norm = Math.sqrt(sum);
        float[] normalized = new float[values.length];
        for (int i = 0; i < values.length; i++) normalized[i] = (float) (values[i] / norm);
        return Arrays.toString(normalized);
    }

    @Override
    public void close() throws InterruptedException {
        lane.shutdownNow();
        lane.awaitTermination(5, TimeUnit.SECONDS);
    }
}

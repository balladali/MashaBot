package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;

class EmbeddingRuntimeTest {
    @Test
    void rejectsMalformedAndNormalizes() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new EmbeddingProvider.Model("test", "1", 768));
        assertThrows(IllegalArgumentException.class, () -> EmbeddingRuntime.vector(new float[385]));
        float[] v = new float[384];
        for (float invalid :
                new float[] {0, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY}) {
            v[0] = invalid;
            assertThrows(IllegalArgumentException.class, () -> EmbeddingRuntime.vector(v));
        }
        v[0] = 3;
        v[1] = 4;
        assertTrue(EmbeddingRuntime.vector(v).startsWith("[0.6, 0.8,"));
    }

    @Test
    void timeoutAndBatchValidation() throws Exception {
        var p = new MemoryProperties();
        var provider = mock(EmbeddingProvider.class);
        p.getEpisodic().getSemantic().setTimeoutMillis(100);
        when(provider.embedQuery("slow"))
                .thenAnswer(
                        x -> {
                            Thread.sleep(5000);
                            return null;
                        });
        when(provider.embedDocuments(anyList())).thenReturn(List.of());
        try (var runtime = new EmbeddingRuntime(Optional.of(provider), p)) {
            assertThrows(TimeoutException.class, () -> runtime.query("slow"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> runtime.documents(Collections.nCopies(17, "x")));
            assertThrows(ExecutionException.class, () -> runtime.documents(List.of("x")));
        }
    }
}

package ru.balladali.mashabot.memory;

import java.util.List;

public interface EmbeddingProvider extends AutoCloseable {
    int DIMENSIONS = 384;

    record Model(String name, String version, int dimensions) {
        public Model {
            if (name == null
                    || name.isBlank()
                    || version == null
                    || version.isBlank()
                    || dimensions != DIMENSIONS)
                throw new IllegalArgumentException("Invalid embedding model");
        }
    }

    Model model();

    float[] embedQuery(String text) throws Exception;

    List<float[]> embedDocuments(List<String> texts) throws Exception;

    @Override
    default void close() throws Exception {}
}

package ru.balladali.mashabot.memory;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

@Component
@ConditionalOnClass(name = "ai.onnxruntime.OrtSession")
public final class LocalE5 implements EmbeddingProvider {
    private static final String WEIGHTS =
            "f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193";
    private static final String TOKENIZER =
            "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39";
    private final String directory;
    private HuggingFaceTokenizer tokenizer;
    private OrtSession session;

    public LocalE5(MemoryProperties p) {
        directory = p.getEpisodic().getSemantic().getModelDirectory();
    }

    public Model model() {
        return new Model(
                "multilingual-e5-small", "int8-" + WEIGHTS + "-" + TOKENIZER + "-doc1", DIMENSIONS);
    }

    private static void verify(Path path, String expected) throws Exception {
        var hash = MessageDigest.getInstance("SHA-256");
        try (var in = new DigestInputStream(Files.newInputStream(path), hash)) {
            in.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(hash.digest()).equals(expected))
            throw new IOException("Unrecognized E5 artifact");
    }

    private void load() throws Exception {
        if (session != null) return;
        if (directory.isBlank()) throw new IOException("Missing local E5 directory");
        Path json = Path.of(directory, "tokenizer.json"),
                weights = Path.of(directory, "model.onnx");
        verify(json, TOKENIZER);
        verify(weights, WEIGHTS);
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            var t =
                    HuggingFaceTokenizer.builder()
                            .optTokenizerPath(json)
                            .optPadding(false)
                            .optTruncation(true)
                            .optMaxLength(128)
                            .build();
            try {
                session =
                        OrtEnvironment.getEnvironment().createSession(weights.toString(), options);
                tokenizer = t;
            } finally {
                if (session == null) t.close();
            }
        }
    }

    public float[] embedQuery(String text) throws Exception {
        return encode("query: ", List.of(text)).getFirst();
    }

    public List<float[]> embedDocuments(List<String> texts) throws Exception {
        return encode("passage: ", texts);
    }

    private synchronized List<float[]> encode(String prefix, List<String> texts) throws Exception {
        load();
        var env = OrtEnvironment.getEnvironment();
        var tokens = texts.stream().map(s -> tokenizer.encode(prefix + s).getIds()).toList();
        int width = tokens.stream().mapToInt(a -> a.length).max().orElseThrow();
        long[][] ids = new long[texts.size()][width], masks = new long[texts.size()][width];
        for (int i = 0; i < texts.size(); i++) {
            var row = tokens.get(i);
            System.arraycopy(row, 0, ids[i], 0, row.length);
            Arrays.fill(ids[i], row.length, width, 1L);
            Arrays.fill(masks[i], 0, row.length, 1L);
        }
        try (var id = OnnxTensor.createTensor(env, ids);
                var mask = OnnxTensor.createTensor(env, masks);
                var types = OnnxTensor.createTensor(env, new long[texts.size()][width]);
                var out =
                        session.run(
                                Map.of(
                                        "input_ids",
                                        id,
                                        "attention_mask",
                                        mask,
                                        "token_type_ids",
                                        types))) {
            var h = (float[][][]) out.get(0).getValue();
            List<float[]> result = new ArrayList<>();
            for (int i = 0; i < h.length; i++) {
                int length = tokens.get(i).length;
                var mean = new float[h[i][0].length];
                for (int j = 0; j < length; j++)
                    for (int k = 0; k < mean.length; k++) mean[k] += h[i][j][k] / length;
                result.add(mean);
            }
            return result;
        }
    }

    @Override
    public synchronized void close() throws Exception {
        if (session != null) {
            try {
                session.close();
            } finally {
                tokenizer.close();
                session = null;
            }
        }
    }
}

package ru.balladali.mashabot.memory;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties("memory")
public class MemoryProperties {
    private boolean enabled = true;
    private Capture capture = new Capture();
    private Episodic episodic = new Episodic();
    private Context context = new Context();
    private String url = "jdbc:postgresql://localhost:5432/masha";
    private String username = "masha_app";
    private String password = "";

    public enum Scope {
        CURRENT_THREAD,
        CURRENT_CHAT
    }

    @Data
    public static class Episodic {
        private boolean enabled;
        private boolean indexingEnabled;
        private boolean lexicalEnabled = true;
        private boolean llmEnabled;
        private Semantic semantic = new Semantic();
        private Retrieval retrieval = new Retrieval();
        private java.util.Set<Long> allowedChats = java.util.Set.of();
        private Scope scope = Scope.CURRENT_THREAD;
    }

    @Data
    public static class Retrieval {
        private int lexicalCandidates = 10;
        private int semanticCandidates = 10;
        private int resultLimit = 8;
        private int rrfK = 60;
        private double minCosine = 0.84;
        private int maxFragments = 3;
        private int fragmentCharacters = 1000;
        private int totalCharacters = 2000;
        private int timeoutMillis = 3000;
    }

    @Data
    public static class Semantic {
        private boolean enabled;
        private boolean indexingEnabled;
        private String modelDirectory = "";
        private int batchSize = 8;
        private int timeoutMillis = 10000;
    }

    boolean semanticIndexing(long chat) {
        return allowsEpisodic(chat)
                && episodic.indexingEnabled
                && episodic.semantic.indexingEnabled;
    }

    boolean allowsEpisodic(long chat) {
        return enabled && capture.enabled && episodic.allowedChats.contains(chat);
    }

    @Data
    public static class Capture {
        private boolean enabled = true;
        private boolean defaultChatEnabled = false;
    }

    @Data
    public static class Context {
        private int recentLimit = 30;
        private int replyDepth = 5;
        private int maxMessages = 80;
        private int maxCharacters = 30000;
    }

    public void validate() {
        var r = episodic.retrieval;
        if (r.lexicalCandidates < 1
                || r.lexicalCandidates > 30
                || r.semanticCandidates < 1
                || r.semanticCandidates > 30
                || r.resultLimit < 1
                || r.resultLimit > 30
                || r.rrfK < 1
                || r.rrfK > 10000
                || !Double.isFinite(r.minCosine)
                || r.minCosine < 0
                || r.minCosine > 1
                || r.maxFragments < 1
                || r.maxFragments > 8
                || r.fragmentCharacters < 128
                || r.fragmentCharacters > r.totalCharacters
                || r.totalCharacters > 30000
                || r.timeoutMillis < 100
                || r.timeoutMillis > 30000)
            throw new IllegalArgumentException("Invalid retrieval limits");
        var s = episodic.semantic;
        if (s.batchSize < 1 || s.batchSize > 16 || s.timeoutMillis < 1 || s.timeoutMillis > 30000)
            throw new IllegalArgumentException("Invalid semantic memory limits");
        if (context.recentLimit < 1
                || context.recentLimit > 1000
                || context.replyDepth < 0
                || context.replyDepth > 100
                || context.maxMessages < 1
                || context.maxMessages > 1000
                || context.maxCharacters < 256
                || context.maxCharacters > 1000000)
            throw new IllegalArgumentException("Invalid memory context limits");
    }
}

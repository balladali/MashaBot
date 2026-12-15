package ru.balladali.mashabot.memory;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

import java.time.Instant;
import java.util.concurrent.*;

abstract class MemoryDatabaseFixture {
    static PostgreSQLContainer<?> db;
    static String url, user, password;

    @BeforeAll
    static void database() throws Exception {
        url = System.getenv("MEMORY_TEST_URL");
        if (url != null) {
            user = "postgres";
            password = System.getenv().getOrDefault("MEMORY_TEST_PASSWORD", "");
        } else {
            Assumptions.assumeTrue(
                    org.testcontainers.DockerClientFactory.instance().isDockerAvailable(),
                    "Docker unavailable");
            db =
                    new PostgreSQLContainer<>(
                            org.testcontainers.utility.DockerImageName.parse(
                                            "pgvector/pgvector:pg17")
                                    .asCompatibleSubstituteFor("postgres"));
            db.start();
            url = db.getJdbcUrl();
            user = db.getUsername();
            password = db.getPassword();
        }
        try (var c = java.sql.DriverManager.getConnection(url, user, password);
                var s = c.createStatement()) {
            s.execute("CREATE EXTENSION IF NOT EXISTS vector");
        }
        // On a fresh database exercise the actual upgrade path, including pre-existing history.
        var stageOne =
                org.flywaydb.core.Flyway.configure()
                        .dataSource(url, user, password)
                        .target("2")
                        .load();
        if (stageOne.info().current() == null) {
            stageOne.migrate();
            try (var c = java.sql.DriverManager.getConnection(url, user, password);
                    var s = c.createStatement()) {
                s.executeUpdate(
                        """
INSERT INTO chat_messages(chat_id,message_id,sender_is_bot,direction,message_type,text_content,telegram_date)
VALUES(1,1,false,'INCOMING','TEXT','legacy',now())
""");
                org.flywaydb.core.Flyway.configure()
                        .dataSource(url, user, password)
                        .load()
                        .migrate();
                try (var r =
                        s.executeQuery(
                                """
                                SELECT text_content, (SELECT count(*) FROM chat_search_documents)
                                FROM chat_messages WHERE chat_id=1 AND message_id=1
                                """)) {
                    assertTrue(r.next());
                    assertEquals("legacy", r.getString(1));
                    assertEquals(0, r.getInt(2));
                }
            }
        }
    }

    @AfterAll
    static void stop() {
        if (db != null) db.stop();
    }

    MemoryProperties p;
    ChatMemoryService memory;

    @BeforeEach
    void setup() throws Exception {
        p = new MemoryProperties();
        p.getCapture().setDefaultChatEnabled(true); // These scenarios explicitly enable capture.
        p.setUrl(url);
        p.setUsername("masha_app");
        p.setPassword("test-runtime-only");
        org.flywaydb.core.Flyway.configure()
                .dataSource(url, user, password)
                .locations("classpath:db/migration", "classpath:db/semantic")
                .load()
                .migrate();
        try (var c = java.sql.DriverManager.getConnection(url, user, password);
                var q = c.createStatement()) {
            q.execute("ALTER ROLE masha_app LOGIN PASSWORD 'test-runtime-only'");
        }
        memory = new ChatMemoryService(p);
        try (var c = java.sql.DriverManager.getConnection(url, user, password);
                var s = c.createStatement()) {
            s.execute(
                    "TRUNCATE"
                        + " chat_embeddings,chat_search_documents,chat_messages,chat_memory_settings");
        }
    }

    ChatMessage msg(long chat, long id, Long thread, String text, Instant edit) {
        return new ChatMessage(
                chat,
                id,
                thread,
                null,
                null,
                "User",
                false,
                "INCOMING",
                null,
                "TEXT",
                text,
                Instant.ofEpochSecond(100),
                edit);
    }
}

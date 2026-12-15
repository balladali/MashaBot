package ru.balladali.mashabot.memory;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

/** Explicit operator run. No Telegram, HTTP server, scheduler or inference. */
@EnableConfigurationProperties(MemoryProperties.class)
@Import({ChatMemoryService.class, EmbeddingRuntime.class, EmbeddingIndex.class, LocalE5.class})
public final class BackfillMain {
    public static void main(String[] args) throws Exception {
        try (var context =
                new SpringApplicationBuilder(BackfillMain.class)
                        .web(WebApplicationType.NONE)
                        .run(args)) {
            var env = context.getEnvironment();
            long chat = env.getRequiredProperty("backfill.chat", Long.class);
            long cursor = env.getRequiredProperty("backfill.after", Long.class);
            int pages = env.getProperty("backfill.pages", Integer.class, 1);
            if (cursor < 0 || pages < 1 || pages > 100)
                throw new IllegalArgumentException("Invalid range");
            var index = context.getBean(EmbeddingIndex.class);
            for (int i = 0; i < pages; i++) {
                if (i > 0) Thread.sleep(1000);
                var progress = index.backfill(chat, cursor);
                System.out.println(progress);
                cursor = progress.cursor();
                if (progress.finished()) break;
            }
        }
    }
}

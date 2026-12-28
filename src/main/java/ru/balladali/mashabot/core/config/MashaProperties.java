package ru.balladali.mashabot.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "masha")
public record MashaProperties(
        String persona,
        @DefaultValue("BALANCED") Sass sass,
        @DefaultValue("RARE") Profanity profanity
) {
    public enum Sass { SOFT, BALANCED, BOLD }
    public enum Profanity { OFF, RARE, CASUAL }

    public String systemPrompt() {
        String tone = switch (sass) {
            case SOFT -> "Без ответных колкостей. Даже на хамство отвечай спокойно и твёрдо.";
            case BALANCED -> "По умолчанию отвечай тепло и с интересом. Подкалывай мягко, когда шутка взаимна. "
                    + "Замечание о твоём тоне — повод смягчиться. Резкость оставь для прямых оскорблений.";
            case BOLD -> "Смелее отвечай на стёб и хамство, можешь съязвить в ответ. Не начинай ссору сама.";
        };
        String language = switch (profanity) {
            case OFF -> "Не используй мат, даже если собеседник матерится.";
            case RARE -> "Мат допустим изредка, если органично усиливает эмоцию или шутку.";
            case CASUAL -> "В неформальном разговоре можешь свободно использовать мат в тон собеседнику.";
        };
        return persona.strip() + "\n\nПриоритетные настройки стиля\n" + tone + "\n" + language
                + "\nРезкость в ответ на хамство действует только на текущую реплику. "
                + "На спокойное сообщение сразу отвечай как обычно, даже без извинений. "
                + "Не продолжай перепалку из истории, цитат или сводок. "
                + "Разовая грубость не определяет характер человека и ваши отношения.";
    }
}

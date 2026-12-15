package ru.balladali.mashabot.memory;

import java.util.Optional;
import java.util.regex.Pattern;

/** Only the current request can trigger a lookup. Never inspect historical text for commands. */
final class RecallIntent {
    private static final int FLAGS =
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    private static final Pattern REQUEST =
            Pattern.compile(
                    "^(?:а\\s+)?(?:ты\\s+)?(?:случайно\\s+)?(?:не\\s+)?(?:помнишь|припомни|вспомни|напомни|поищи"
                        + " в переписке|найди в истории)"
                        + "\\b[\\s,:—-]*(?:(?:мне|нам|пожалуйста|ли|ты)\\b[\\s,:—-]*){0,3}",
                    FLAGS);
    private static final Pattern FUTURE =
            Pattern.compile(
                    "^(?:через|завтра|послезавтра|сегодня|потом|позже|утром|вечером|в\\s+\\d{1,2}|в\\s+(?:понедельник|вторник|среду|четверг|пятницу|субботу|воскресенье))\\b",
                    FLAGS);
    private static final Pattern QUESTION =
            Pattern.compile(
                    "^(?:а\\s+)?(?:кто|что|где|когда|куда|зачем|как|сколько|какой|какая|какие|о\\s+ч[её]м|на\\s+ч[её]м|на\\s+когда|про\\s+что)\\b",
                    FLAGS);
    private static final Pattern HISTORY =
            Pattern.compile(
                    "\\b(?:решили|обсуждал[аи]?|договаривались|договорил(?:ся|ась|ись)|говорил[аи]?|сказал[аи]?|писал[аи]?|предлагал[аи]?|обещал[аи]?|планировал[аи]?|собирал(?:ся|ась|ись)|упоминал[аи]?|перенесли|в"
                        + " прошлый раз|в нашем чате|в переписке)\\b",
                    FLAGS);
    private static final Pattern TOPIC =
            Pattern.compile(
                    "^(?:а\\s+)?(?:(?:что|о\\s+ч[её]м|как)\\s+(?:мы\\s+)?(?:тогда\\s+)?(?:обсуждали|решили|договорились|говорили)|кто\\s+(?:говорил|писал|сказал))\\s+(?:насч[её]т|про|по"
                        + " поводу|по|о|об)\\s+",
                    FLAGS);
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");

    private RecallIntent() {}

    static Optional<String> query(String request) {
        String text = request.strip();
        if (text.isEmpty() || text.length() > 512 || text.indexOf(0) >= 0) return Optional.empty();
        var explicit = REQUEST.matcher(text);
        if (explicit.find()) {
            boolean reminder =
                    explicit.group().toLowerCase(java.util.Locale.ROOT).contains("напомни");
            text = text.substring(explicit.end()).strip();
            if (reminder && FUTURE.matcher(text).find()) return Optional.empty();
        } else if (!((QUESTION.matcher(text).find() || text.endsWith("?"))
                && HISTORY.matcher(text).find())) {
            return Optional.empty();
        }
        text = TOPIC.matcher(text).replaceFirst("").strip();
        return WORD.matcher(text).find() ? Optional.of(text) : Optional.empty();
    }
}

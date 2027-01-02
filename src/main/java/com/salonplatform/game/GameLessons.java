package com.salonplatform.game;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** The pilot's lessons, in order. Wording lives in game/lessons.json so it can be reviewed without reading code. */
@Component
public class GameLessons {

    public record Question(String q, List<String> options, int answer) {}

    /** One language's version of a lesson. */
    public record Content(String title, String what, String who, String how, String careful, String say, List<Question> quiz) {}

    public record Lesson(String key, String sells, Map<String, Content> content) {
        boolean matches(String service, String category) {
            Pattern p = Pattern.compile(sells, Pattern.CASE_INSENSITIVE);
            return p.matcher(service == null ? "" : service).find() || p.matcher(category == null ? "" : category).find();
        }

        Content in(String lang) {
            return content.getOrDefault(lang, content.get("en"));
        }
    }

    private final List<Lesson> lessons;

    public GameLessons(ObjectMapper mapper) throws IOException {
        try (var in = new ClassPathResource("game/lessons.json").getInputStream()) {
            lessons = mapper.readValue(in, new TypeReference<>() {});
        }
    }

    public List<Lesson> all() {
        return lessons;
    }

    public Optional<Lesson> find(String key) {
        return lessons.stream().filter(l -> l.key().equals(key)).findFirst();
    }
}

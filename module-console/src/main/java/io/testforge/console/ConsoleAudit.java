package io.testforge.console;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One JSON line per action the console took or refused — start, cancel, a
 * timeout — appended to {@code forge.console.audit-file}. Never a command's
 * output, never an environment value.
 */
public class ConsoleAudit {

    private static final Logger log = LoggerFactory.getLogger(ConsoleAudit.class);

    private final Path file;
    private final ObjectMapper mapper;
    private final Clock clock;

    public ConsoleAudit(Path file, ObjectMapper mapper, Clock clock) {
        this.file = file;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Appends {@code action} with its fields; a failure to write is logged, never thrown. */
    public synchronized void record(String action, Map<String, ?> fields) {
        ObjectNode line = mapper.createObjectNode();
        line.put("at", clock.instant().toString());
        line.put("action", action);
        fields.forEach((key, value) -> line.set(key, mapper.valueToTree(value)));
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, mapper.writeValueAsString(line) + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Could not append to the console audit log {}: {}", file, e.getMessage());
        }
    }

    Path file() {
        return file;
    }
}

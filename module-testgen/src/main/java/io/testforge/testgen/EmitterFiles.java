package io.testforge.testgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.samskivert.mustache.Mustache;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Mock;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Step;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What every target does the same way: the scaffold and tests written once and then the team's,
 * {@code generated/} replaced on every run with the model and the WireMock mock, and templates loaded
 * from {@code emitters/<target>/}.
 */
final class EmitterFiles {

    private static final String EMITTERS = "io/testforge/testgen/emitters/";
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{[^}/]+}");
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private EmitterFiles() {
    }

    /** A JMustache compiler for one target: no HTML escaping (code is not HTML), partials from the same folder. */
    static Mustache.Compiler compiler(String target) {
        return Mustache.compiler()
                .escapeHTML(false)
                .withLoader(name -> reader(EMITTERS + target + "/" + name + ".mustache"));
    }

    static Reader template(String target, String name) {
        return reader(EMITTERS + target + "/" + name + ".mustache");
    }

    /** Replaces {@code generated/}: the assessed model and one WireMock mapping per mocked operation. */
    static void writeGenerated(TestModel assessed, Path outputDir, List<String> written) {
        Path generated = outputDir.resolve("generated");
        delete(generated);
        write(generated.resolve("test-model.json"), TestModelJson.write(assessed));
        written.add("generated/test-model.json");
        for (Mock mock : assessed.mocks()) {
            Operation operation = assessed.operation(mock.operation()).orElse(null);
            if (operation == null) {
                continue;
            }
            String name = "generated/wiremock/mappings/" + mock.operation().replaceAll("[^A-Za-z0-9._-]", "_")
                    + ".json";
            write(outputDir.resolve(name), mapping(operation, mock));
            written.add(name);
        }
    }

    private static String mapping(Operation operation, Mock mock) {
        ObjectNode mapping = JSON.createObjectNode();
        boolean templated = PATH_PARAMETER.matcher(operation.path()).find();
        // defaults are low priority (10+); a literal path wins over a template that would also match it
        mapping.put("priority", templated ? 11 : 10);
        ObjectNode request = mapping.putObject("request");
        request.put("method", operation.method());
        if (templated) {
            request.put("urlPathPattern", pathPattern(operation.path()));
        } else {
            request.put("urlPath", operation.path());
        }
        ObjectNode response = mapping.putObject("response");
        response.put("status", mock.status());
        if (mock.contentType() != null) {
            response.putObject("headers").put("Content-Type", mock.contentType());
        }
        if (mock.body() != null) {
            if (TestModelReview.json(mock.contentType())) {
                response.set("jsonBody", mock.body());
            } else {
                response.put("body", text(mock.body()));
            }
        }
        try {
            return JSON.writeValueAsString(mapping) + "\n";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String pathPattern(String path) {
        StringBuilder pattern = new StringBuilder();
        Matcher matcher = PATH_PARAMETER.matcher(path);
        int last = 0;
        while (matcher.find()) {
            if (matcher.start() > last) {
                pattern.append(Pattern.quote(path.substring(last, matcher.start())));
            }
            pattern.append("[^/]+");
            last = matcher.end();
        }
        if (last < path.length()) {
            pattern.append(Pattern.quote(path.substring(last)));
        }
        return pattern.toString();
    }

    /** A placeholder as text: a JSON string's value, or any other JSON as written. */
    static String text(JsonNode value) {
        return value.isValueNode() ? value.asText() : value.toString();
    }

    /** Writes a scaffold or test file unless it exists: from then on it is the team's. */
    static void once(Path root, Path file, Supplier<String> content, List<String> written, List<String> kept) {
        String relative = root.relativize(file).toString().replace('\\', '/');
        if (Files.exists(file)) {
            kept.add(relative);
            return;
        }
        write(file, content.get());
        written.add(relative);
    }

    static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + file, e);
        }
    }

    static void delete(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to clear " + directory, e);
        }
    }

    /**
     * The variable each role of a chain sends its requests through: {@code api} for the chain's own role, one more
     * for every other role a step names. Only roles some step acts as: an unused client fails the target's lint.
     */
    static Map<String, String> clients(Chain chain, UnaryOperator<String> name, Set<String> used) {
        Map<String, String> clients = new LinkedHashMap<>();
        for (Step step : chain.allSteps()) {
            String role = chain.roleOf(step);
            if (!clients.containsKey(role)) {
                clients.put(role, Objects.equals(role, chain.role()) ? "api"
                        : unique(name.apply("api-" + role), used));
            }
        }
        return clients;
    }

    static String unique(String name, Set<String> used) {
        String candidate = name;
        for (int n = 2; !used.add(candidate); n++) {
            candidate = name + n;
        }
        return candidate;
    }

    private static Reader reader(String resource) {
        InputStream in = EmitterFiles.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IllegalStateException("Template not found on the classpath: " + resource);
        }
        return new InputStreamReader(in, StandardCharsets.UTF_8);
    }
}

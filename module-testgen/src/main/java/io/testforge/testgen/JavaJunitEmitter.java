package io.testforge.testgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import io.testforge.testgen.TestModel.Binding;
import io.testforge.testgen.TestModel.Capture;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Check;
import io.testforge.testgen.TestModel.Input;
import io.testforge.testgen.TestModel.Invariant;
import io.testforge.testgen.TestModel.Mock;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Review;
import io.testforge.testgen.TestModel.ReviewItem;
import io.testforge.testgen.TestModel.Step;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The Java target: JUnit 5 tests over the TestForge modules — {@code ApiClient}
 * for every call, {@code @AsUser} for the chain's role — rendered from the
 * templates under {@code emitters/java-junit/} with JMustache.
 *
 * <p>Output has three parts:
 * <ul>
 *   <li>a <b>scaffold</b>, written once: the Spring configuration of the generated tests and
 *       {@code testforge-generated.properties}, which reads {@code TESTFORGE_BASE_URL} and
 *       {@code TESTFORGE_RUN_ID} from the environment;</li>
 *   <li><b>{@code generated/}</b>, replaced on every run: the model and the WireMock mappings of the
 *       generated mock;</li>
 *   <li><b>tests</b> under {@code src/test/java}, one class per chain, written once and then owned by
 *       the team: regeneration never overwrites them.</li>
 * </ul>
 * Then {@code javac} checks everything under {@code src/test/java}; output that does not compile fails
 * the generation.
 */
public final class JavaJunitEmitter {

    public static final String TARGET = "java-junit";
    /** Every review marker's failure message starts with it, so a run can count what is still unreviewed. */
    public static final String REVIEW_MARKER = "TESTFORGE-REVIEW";
    public static final String CONFIGURATION_CLASS = "TestForgeGeneratedTests";
    public static final String PROPERTIES_FILE = "testforge-generated.properties";

    private static final String TEMPLATES = "io/testforge/testgen/emitters/java-junit/";
    private static final Pattern ROLE = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{[^}/]+}");
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Set<String> LOCAL_NAMES = Set.of("api", "unique", "response", "call", "expected", "actual",
            "status", "what", "path", "failure", "cleanupFailure", "notJson");
    private static final Map<String, String> VERBS = Map.of(
            "GET", "get", "POST", "post", "PUT", "put", "PATCH", "patch", "DELETE", "delete", "HEAD", "head",
            "OPTIONS", "options");
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final String basePackage;
    private final boolean check;
    private final Template test;
    private final Template configuration;
    private final Template properties;

    /** Emits into {@code basePackage} and runs the target's check. */
    public JavaJunitEmitter(String basePackage) {
        this(basePackage, true);
    }

    /** {@code check=false} skips {@code javac}, for a JVM without a compiler; the report says so. */
    public JavaJunitEmitter(String basePackage, boolean check) {
        if (!JavaText.validPackage(basePackage)) {
            throw new IllegalArgumentException("Not a valid Java package: " + basePackage);
        }
        this.basePackage = basePackage;
        this.check = check;
        Mustache.Compiler compiler = Mustache.compiler()
                .escapeHTML(false)
                .withLoader(name -> reader(TEMPLATES + name + ".mustache"));
        this.test = compiler.compile(reader(TEMPLATES + "test.mustache"));
        this.configuration = compiler.compile(reader(TEMPLATES + "configuration.mustache"));
        this.properties = compiler.compile(reader(TEMPLATES + "properties.mustache"));
    }

    public EmitReport emit(TestModel model, Path outputDir) {
        for (String role : model.roles()) {
            if (!ROLE.matcher(role).matches()) {
                throw new IllegalArgumentException("Role " + JavaText.literal(role)
                        + " cannot be configured under forge.auth.roles: use letters, digits, '-' and '_'");
            }
        }
        Path javaRoot = outputDir.resolve("src/test/java");
        Path packageDir = javaRoot.resolve(basePackage.replace('.', '/'));
        Path resources = outputDir.resolve("src/test/resources");
        List<String> written = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        List<String> skipped = new ArrayList<>();

        Map<String, Object> scaffold = new HashMap<>();
        scaffold.put("package", basePackage);
        scaffold.put("configurationClass", CONFIGURATION_CLASS);
        scaffold.put("propertiesFile", PROPERTIES_FILE);
        scaffold.put("hasRoles", !model.roles().isEmpty());
        scaffold.put("roles", model.roles().stream().map(role -> Map.of(
                "name", role, "env", role.toUpperCase(Locale.ROOT).replace('-', '_'))).toList());
        once(outputDir, packageDir.resolve(CONFIGURATION_CLASS + ".java"), () -> configuration.execute(scaffold),
                written, kept);
        once(outputDir, resources.resolve(PROPERTIES_FILE), () -> properties.execute(scaffold), written, kept);

        TestModel assessed = model.reassessed();
        Map<String, ReviewItem> review = new HashMap<>();
        assessed.review().items().forEach(item -> review.put(item.chain(), item));
        Set<String> classes = new HashSet<>(Set.of(CONFIGURATION_CLASS));
        for (Chain chain : assessed.chains()) {
            ReviewItem item = review.get(chain.id());
            if (item != null && item.status().equals(Review.BLOCKED)) {
                skipped.add(chain.id() + ": " + String.join("; ", item.needs()));
                continue;
            }
            String local = chain.source() != null && chain.id().startsWith(chain.source() + ".")
                    ? chain.id().substring(chain.source().length() + 1) : chain.id();
            String className = unique(JavaText.type(local) + "Test", classes);
            once(outputDir, packageDir.resolve(className + ".java"),
                    () -> test.execute(view(assessed, chain, className, local)), written, kept);
        }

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

        Path classesDir = outputDir.resolve("build/classes");
        JavaTargetCheck.Result result;
        if (check) {
            delete(classesDir);
            result = JavaTargetCheck.compile(javaRoot, classesDir);
        } else {
            result = new JavaTargetCheck.Result(null, List.of(), "the check is switched off");
        }
        return new EmitReport(TARGET, outputDir.toString(), written, kept, skipped, result.compiled(),
                result.errors(), result.skipped(), classesDir.toString());
    }

    // ---------------------------------------------------------------- the test view

    private Map<String, Object> view(TestModel model, Chain chain, String className, String local) {
        Set<String> used = new HashSet<>(LOCAL_NAMES);
        Map<String, String> captureVars = new LinkedHashMap<>();
        for (Step step : chain.allSteps()) {
            for (Capture capture : step.captures()) {
                captureVars.computeIfAbsent(capture.name(), name -> unique(JavaText.member(name), used));
            }
        }
        boolean hasCleanup = !chain.cleanup().isEmpty();
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step step : chain.steps()) {
            steps.add(step(model, step, captureVars, used, hasCleanup ? 12 : 8, false));
        }
        List<Map<String, Object>> cleanup = new ArrayList<>();
        for (Step step : chain.cleanup()) {
            cleanup.add(step(model, step, captureVars, used, 8, true));
        }
        // the cleanup is a method of its own, called with the per-run suffix and everything captured
        List<String> parameters = new ArrayList<>(List.of("String unique"));
        List<String> arguments = new ArrayList<>(List.of("unique"));
        captureVars.values().forEach(name -> {
            parameters.add("String " + name);
            arguments.add(name);
        });
        Map<String, Object> view = new HashMap<>();
        view.put("package", basePackage);
        view.put("configurationClass", CONFIGURATION_CLASS);
        view.put("className", className);
        view.put("methodName", JavaText.member(local));
        view.put("chainJavadoc", JavaText.javadoc(chain.id()));
        view.put("hasRole", chain.role() != null);
        view.put("roleLiteral", chain.role() == null ? "" : JavaText.literal(chain.role()));
        view.put("marker", REVIEW_MARKER);
        view.put("captures", captureVars.values().stream().map(name -> Map.of("var", name)).toList());
        view.put("hasCleanup", hasCleanup);
        view.put("steps", steps);
        view.put("cleanup", cleanup);
        view.put("cleanupParameters", String.join(", ", parameters));
        view.put("cleanupArguments", String.join(", ", arguments));
        return view;
    }

    private Map<String, Object> step(TestModel model, Step step, Map<String, String> captureVars, Set<String> used,
            int indent, boolean cleanup) {
        Operation operation = model.operation(step.operation()).orElseThrow(() ->
                new IllegalArgumentException(step.id() + ": operation " + step.operation() + " is not in the model"));
        String var = unique(JavaText.member(operation.operationId()), used);
        List<String> inputReviews = new ArrayList<>();
        List<String> calls = new ArrayList<>();
        Set<String> guard = new LinkedHashSet<>();
        for (Binding binding : step.bindings()) {
            String value;
            if (binding.capture() != null) {
                value = captureVars.get(binding.capture());
                if (value == null) {
                    throw new IllegalArgumentException(step.id() + ": capture " + binding.capture()
                            + " is not made by any step of the chain");
                }
                guard.add(value + " != null");
            } else {
                Input input = model.input(binding.input()).orElseThrow(() -> new IllegalArgumentException(
                        step.id() + ": input " + binding.input() + " is not in the model"));
                value = filled(input.placeholder() == null ? "" : text(input.placeholder()));
                if (input.needsReview()) {
                    inputReviews.add(JavaText.literal("value of " + binding.in() + " parameter " + binding.name()
                            + " for " + operation.call()));
                }
            }
            String method = switch (binding.in()) {
                case "path" -> "pathParam";
                case "query" -> "queryParam";
                case "header" -> "header";
                default -> throw new IllegalArgumentException(step.id() + ": a " + binding.in()
                        + " parameter cannot be bound");
            };
            calls.add("." + method + "(" + JavaText.literal(binding.name()) + ", " + value + ")");
        }
        if (step.body() != null) {
            Input input = model.input(step.body()).orElseThrow(() -> new IllegalArgumentException(
                    step.id() + ": input " + step.body() + " is not in the model"));
            String contentType = operation.requestBody() == null || operation.requestBody().contentType() == null
                    ? "application/json" : operation.requestBody().contentType();
            calls.add(".contentType(" + JavaText.literal(contentType) + ")");
            calls.add(".body(" + filled(input.placeholder() == null ? "{}" : input.placeholder().toString()) + ")");
            if (input.needsReview()) {
                inputReviews.add(JavaText.literal("request body of " + operation.call()));
            }
        }
        String verb = VERBS.get(operation.method());
        String send = verb == null
                ? ".request(" + JavaText.literal(operation.method()) + ", " + JavaText.literal(operation.path()) + ")"
                : "." + verb + "(" + JavaText.literal(operation.path()) + ")";

        Check check = model.check(step.id()).orElse(null);
        boolean reviewed = check != null && check.reviewed();
        List<Map<String, Object>> captures = new ArrayList<>();
        for (Capture capture : step.captures()) {
            captures.add(Map.of(
                    "target", captureVars.get(capture.name()),
                    "response", var,
                    "path", JavaText.literal(gpath(capture.pointer())),
                    "missing", JavaText.literal(operation.call() + " returned no " + display(capture.pointer()))));
        }
        List<Map<String, Object>> invariants = new ArrayList<>();
        for (Invariant invariant : check == null ? List.<Invariant>of() : check.invariants()) {
            String expected = captureVars.get(invariant.equalsCapture());
            if (expected == null) {
                throw new IllegalArgumentException(step.id() + ": invariant compares with capture "
                        + invariant.equalsCapture() + ", which no step of the chain makes");
            }
            invariants.add(Map.of(
                    "expected", expected,
                    "response", var,
                    "path", JavaText.literal(gpath(invariant.pointer())),
                    "message", JavaText.literal(operation.call() + " " + display(invariant.pointer()) + " equals "
                            + invariant.equalsCapture())));
        }
        boolean guarded = cleanup && !guard.isEmpty();
        Map<String, Object> view = new HashMap<>();
        view.put("indent", " ".repeat(guarded ? indent + 4 : indent));
        view.put("var", var);
        view.put("inputReviews", inputReviews);
        view.put("calls", calls);
        view.put("send", send);
        view.put("reviewed", reviewed);
        view.put("statuses", reviewed ? check.expectedStatuses().stream().map(String::valueOf)
                .collect(Collectors.joining(", ")) : "");
        view.put("callLiteral", JavaText.literal(operation.call()));
        view.put("statusReview", JavaText.literal("expected status of " + operation.call()
                + (check == null || check.documentedStatuses().isEmpty() ? ""
                : " (documented: " + String.join(", ", check.documentedStatuses()) + ")")));
        view.put("captures", captures);
        view.put("invariants", invariants);
        view.put("guarded", guarded);
        view.put("guard", String.join(" && ", guard));
        return view;
    }

    /** A Java expression for a placeholder: a literal, with {@code ${unique}} filled in at run time. */
    private static String filled(String placeholder) {
        String literal = JavaText.literal(placeholder);
        return placeholder.contains(SampleValues.UNIQUE)
                ? literal + ".replace(" + JavaText.literal(SampleValues.UNIQUE) + ", unique)" : literal;
    }

    private static String text(JsonNode value) {
        return value.isValueNode() ? value.asText() : value.toString();
    }

    /** A JSON Pointer as a REST Assured (GPath) path: {@code /items/0/id} is {@code items[0].id}. */
    static String gpath(String pointer) {
        if (pointer == null || pointer.isEmpty() || pointer.equals("/")) {
            return "$";
        }
        StringBuilder path = new StringBuilder();
        for (String raw : pointer.substring(1).split("/", -1)) {
            String token = raw.replace("~1", "/").replace("~0", "~");
            if (token.matches("\\d+") && !path.isEmpty()) {
                path.append('[').append(token).append(']');
            } else {
                if (!path.isEmpty()) {
                    path.append('.');
                }
                path.append(IDENTIFIER.matcher(token).matches() ? token
                        : "'" + token.replace("\\", "\\\\").replace("'", "\\'") + "'");
            }
        }
        return path.toString();
    }

    private static String display(String pointer) {
        return pointer == null || pointer.isEmpty() ? "body" : pointer;
    }

    // ---------------------------------------------------------------- the generated mock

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

    // ---------------------------------------------------------------- files

    private static void once(Path root, Path file, Supplier<String> content, List<String> written,
            List<String> kept) {
        String relative = root.relativize(file).toString().replace('\\', '/');
        if (Files.exists(file)) {
            kept.add(relative);
            return;
        }
        write(file, content.get());
        written.add(relative);
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write " + file, e);
        }
    }

    private static void delete(Path directory) {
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

    private static String unique(String name, Set<String> used) {
        String candidate = name;
        for (int n = 2; !used.add(candidate); n++) {
            candidate = name + n;
        }
        return candidate;
    }

    private static Reader reader(String resource) {
        InputStream in = JavaJunitEmitter.class.getClassLoader().getResourceAsStream(resource);
        if (in == null) {
            throw new IllegalStateException("Template not found on the classpath: " + resource);
        }
        return new InputStreamReader(in, StandardCharsets.UTF_8);
    }
}

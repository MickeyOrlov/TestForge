package io.testforge.testgen;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import io.testforge.testgen.TestModel.Binding;
import io.testforge.testgen.TestModel.Capture;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Check;
import io.testforge.testgen.TestModel.Input;
import io.testforge.testgen.TestModel.Invariant;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Review;
import io.testforge.testgen.TestModel.ReviewItem;
import io.testforge.testgen.TestModel.Step;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The Python target: pytest tests over httpx, rendered from the templates under
 * {@code emitters/python-pytest/} with JMustache. No TestForge code runs in Python: the generated
 * project needs pytest and httpx and nothing else.
 *
 * <p>Output has three parts:
 * <ul>
 *   <li>a <b>scaffold</b>, written once: {@code pyproject.toml} (dependencies, pytest and ruff settings)
 *       and {@code conftest.py}, whose fixtures read {@code TESTFORGE_BASE_URL}, {@code TESTFORGE_RUN_ID}
 *       and a role's {@code TESTFORGE_ROLE_<ROLE>_TOKEN} from the environment;</li>
 *   <li><b>{@code generated/}</b>, replaced on every run: the model and the WireMock mappings of the
 *       generated mock;</li>
 *   <li><b>tests</b> under {@code tests/}, one module per chain, written once and then owned by the
 *       team: regeneration never overwrites them.</li>
 * </ul>
 * Then {@link PythonTargetCheck} checks the whole project; output that fails it fails the generation.
 */
public final class PythonPytestEmitter {

    public static final String TARGET = "python-pytest";
    /** Every review marker's failure message starts with it, as in every target. */
    public static final String REVIEW_MARKER = JavaJunitEmitter.REVIEW_MARKER;
    public static final String DEFAULT_PYTHON = "python3";

    private static final Pattern ROLE = Pattern.compile("[A-Za-z0-9_-]+");
    /** Names the generated module binds itself; a name from the document never shadows one. */
    private static final Set<String> LOCAL_NAMES = Set.of("api", "unique", "client", "failure", "cleanup_failure",
            "json", "uuid", "quote", "pytest", "response", "l");

    private final boolean check;
    private final String python;
    private final Template test;
    private final Template conftest;
    private final Template pyproject;

    /** Emits and runs the target's check with {@code python3}. */
    public PythonPytestEmitter() {
        this(true, DEFAULT_PYTHON);
    }

    /**
     * @param check run the target's check after writing
     * @param python the interpreter of the check: a name on the PATH or a path, {@code python3} when blank
     */
    public PythonPytestEmitter(boolean check, String python) {
        this.check = check;
        this.python = python == null || python.isBlank() ? DEFAULT_PYTHON : python;
        Mustache.Compiler compiler = EmitterFiles.compiler(TARGET);
        this.test = compiler.compile(EmitterFiles.template(TARGET, "test"));
        this.conftest = compiler.compile(EmitterFiles.template(TARGET, "conftest"));
        this.pyproject = compiler.compile(EmitterFiles.template(TARGET, "pyproject"));
    }

    public EmitReport emit(TestModel model, Path outputDir) {
        for (String role : TestModel.roles(model.roles(), model.chains())) {
            if (!ROLE.matcher(role).matches()) {
                throw new IllegalArgumentException("Role " + PythonText.literal(role)
                        + " cannot name an environment variable: use letters, digits, '-' and '_'");
            }
        }
        List<String> written = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        List<String> skipped = new ArrayList<>();

        Map<String, Object> scaffold = Map.of("marker", REVIEW_MARKER);
        EmitterFiles.once(outputDir, outputDir.resolve("pyproject.toml"), () -> pyproject.execute(scaffold),
                written, kept);
        EmitterFiles.once(outputDir, outputDir.resolve("conftest.py"), () -> conftest.execute(scaffold),
                written, kept);

        TestModel assessed = model.reassessed();
        Map<String, ReviewItem> review = new HashMap<>();
        assessed.review().items().forEach(item -> review.put(item.chain(), item));
        Set<String> modules = new HashSet<>(Set.of("conftest"));
        for (Chain chain : assessed.chains()) {
            ReviewItem item = review.get(chain.id());
            if (item != null && item.status().equals(Review.BLOCKED)) {
                skipped.add(chain.id() + ": " + String.join("; ", item.needs()));
                continue;
            }
            String local = chain.source() != null && chain.id().startsWith(chain.source() + ".")
                    ? chain.id().substring(chain.source().length() + 1) : chain.id();
            String module = EmitterFiles.unique("test_" + PythonText.name(local), modules);
            EmitterFiles.once(outputDir, outputDir.resolve("tests").resolve(module + ".py"),
                    () -> test.execute(view(assessed, chain, module)), written, kept);
        }

        EmitterFiles.writeGenerated(assessed, outputDir, written);

        PythonTargetCheck.Result result = check ? PythonTargetCheck.check(outputDir, python)
                : new PythonTargetCheck.Result(null, List.of(), "the check is switched off", List.of());
        return new EmitReport(TARGET, outputDir.toString(), written, kept, skipped, result.passed(),
                result.errors(), result.skipped(), null, result.checks());
    }

    // ---------------------------------------------------------------- the test view

    private Map<String, Object> view(TestModel model, Chain chain, String module) {
        Set<String> used = new HashSet<>(LOCAL_NAMES);
        Map<String, String> captureVars = new LinkedHashMap<>();
        for (Step step : chain.allSteps()) {
            for (Capture capture : step.captures()) {
                captureVars.computeIfAbsent(capture.name(),
                        name -> EmitterFiles.unique(PythonText.name(name), used));
            }
        }
        Map<String, String> clients = EmitterFiles.clients(chain, PythonText::name, used);
        boolean hasCleanup = !chain.cleanup().isEmpty();
        boolean[] usesUnique = {hasCleanup};
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step step : chain.steps()) {
            steps.add(step(model, step, clients.get(chain.roleOf(step)), captureVars, used, hasCleanup ? 8 : 4,
                    false, usesUnique));
        }
        List<Map<String, Object>> cleanup = new ArrayList<>();
        for (Step step : chain.cleanup()) {
            cleanup.add(step(model, step, clients.get(chain.roleOf(step)), captureVars, used, 4, true, usesUnique));
        }
        // the cleanup gets the clients its own steps act through, then the per-run suffix and everything captured
        List<String> arguments = new ArrayList<>(chain.cleanup().stream().map(chain::roleOf).map(clients::get)
                .distinct().toList());
        arguments.add("unique");
        arguments.addAll(captureVars.values());
        Map<String, Object> view = new HashMap<>();
        view.put("chainLiteral", PythonText.literal(chain.id()));
        view.put("functionName", module);
        view.put("clients", clients.entrySet().stream().map(client -> Map.of("var", client.getValue(),
                "roleArgument", client.getKey() == null ? "" : PythonText.literal(client.getKey()))).toList());
        view.put("marker", REVIEW_MARKER);
        view.put("chainNeeds", chain.needs().stream().map(PythonText::literal).toList());
        view.put("usesUnique", usesUnique[0]);
        view.put("captures", captureVars.values().stream().map(name -> Map.of("var", name)).toList());
        view.put("hasCleanup", hasCleanup);
        view.put("steps", steps);
        view.put("cleanup", cleanup);
        view.put("cleanupArguments", String.join(", ", arguments));
        return view;
    }

    private Map<String, Object> step(TestModel model, Step step, String client, Map<String, String> captureVars,
            Set<String> used, int indent, boolean cleanup, boolean[] usesUnique) {
        Operation operation = model.operation(step.operation()).orElseThrow(() ->
                new IllegalArgumentException(step.id() + ": operation " + step.operation() + " is not in the model"));
        String var = EmitterFiles.unique(PythonText.name(operation.operationId()), used);
        List<String> inputReviews = new ArrayList<>();
        Map<String, String> path = new LinkedHashMap<>();
        Map<String, String> query = new LinkedHashMap<>();
        Map<String, String> headers = new LinkedHashMap<>();
        Set<String> guard = new LinkedHashSet<>();
        for (Binding binding : step.bindings()) {
            String value;
            if (binding.capture() != null) {
                value = captureVars.get(binding.capture());
                if (value == null) {
                    throw new IllegalArgumentException(step.id() + ": capture " + binding.capture()
                            + " is not made by any step of the chain");
                }
                guard.add(value + " is not None");
            } else {
                Input input = model.input(binding.input()).orElseThrow(() -> new IllegalArgumentException(
                        step.id() + ": input " + binding.input() + " is not in the model"));
                value = filled(input.placeholder() == null ? "" : EmitterFiles.text(input.placeholder()),
                        usesUnique);
                if (input.needsReview()) {
                    inputReviews.add(PythonText.literal("value of " + binding.in() + " parameter "
                            + binding.name() + " for " + operation.call()));
                }
            }
            Map<String, String> target = switch (binding.in()) {
                case "path" -> path;
                case "query" -> query;
                case "header" -> headers;
                default -> throw new IllegalArgumentException(step.id() + ": a " + binding.in()
                        + " parameter cannot be bound");
            };
            target.put(PythonText.literal(binding.name()), value);
        }
        String content = null;
        if (step.body() != null) {
            Input input = model.input(step.body()).orElseThrow(() -> new IllegalArgumentException(
                    step.id() + ": input " + step.body() + " is not in the model"));
            String contentType = operation.requestBody() == null || operation.requestBody().contentType() == null
                    ? "application/json" : operation.requestBody().contentType();
            headers.put(PythonText.literal("Content-Type"), PythonText.literal(contentType));
            content = filled(input.placeholder() == null ? "{}" : input.placeholder().toString(), usesUnique);
            if (input.needsReview()) {
                inputReviews.add(PythonText.literal("request body of " + operation.call()));
            }
        }
        List<String> arguments = new ArrayList<>();
        arguments.add(PythonText.literal(operation.method()));
        arguments.add(path.isEmpty() ? PythonText.literal(operation.path())
                : "_path(" + PythonText.literal(operation.path()) + ", " + dict(path) + ")");
        if (!query.isEmpty()) {
            arguments.add("params=" + dict(query));
        }
        if (!headers.isEmpty()) {
            arguments.add("headers=" + dict(headers));
        }
        if (content != null) {
            arguments.add("content=" + content);
        }

        Check check = model.check(step.id()).orElse(null);
        boolean reviewed = check != null && check.reviewed();
        List<Map<String, Object>> captures = new ArrayList<>();
        for (Capture capture : step.captures()) {
            captures.add(Map.of(
                    "target", captureVars.get(capture.name()),
                    "response", var,
                    "pointer", PythonText.literal(pointer(capture.pointer())),
                    "missing", PythonText.literal(operation.call() + " returned no " + display(capture.pointer()))));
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
                    "pointer", PythonText.literal(pointer(invariant.pointer())),
                    "message", PythonText.literal(operation.call() + " " + display(invariant.pointer())
                            + " equals " + invariant.equalsCapture())));
        }
        boolean guarded = cleanup && !guard.isEmpty();
        Map<String, Object> view = new HashMap<>();
        view.put("indent", " ".repeat(guarded ? indent + 4 : indent));
        view.put("var", var);
        view.put("client", client);
        // a response nothing reads is not bound to a name: the lint would refuse the unused local
        view.put("assigned", reviewed || !captures.isEmpty() || !invariants.isEmpty());
        view.put("inputReviews", inputReviews);
        view.put("arguments", arguments);
        view.put("reviewed", reviewed);
        view.put("statuses", reviewed ? check.expectedStatuses().stream().map(String::valueOf)
                .collect(Collectors.joining(", ")) : "");
        view.put("callLiteral", PythonText.literal(operation.call()));
        view.put("statusReview", PythonText.literal("expected status of " + operation.call()
                + (check == null || check.documentedStatuses().isEmpty() ? ""
                : " (documented: " + String.join(", ", check.documentedStatuses()) + ")")));
        view.put("captures", captures);
        view.put("invariants", invariants);
        view.put("needs", step.needs().stream().map(PythonText::literal).toList());
        view.put("guarded", guarded);
        view.put("guard", String.join(" and ", guard));
        return view;
    }

    /** A Python expression for a placeholder: a literal, with {@code ${unique}} filled in at run time. */
    private static String filled(String placeholder, boolean[] usesUnique) {
        String literal = PythonText.literal(placeholder);
        if (!placeholder.contains(SampleValues.UNIQUE)) {
            return literal;
        }
        usesUnique[0] = true;
        return literal + ".replace(" + PythonText.literal(SampleValues.UNIQUE) + ", unique)";
    }

    private static String dict(Map<String, String> entries) {
        return entries.entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue())
                .collect(Collectors.joining(", ", "{", "}"));
    }

    private static String pointer(String pointer) {
        return pointer == null ? "" : pointer;
    }

    private static String display(String pointer) {
        return pointer == null || pointer.isEmpty() ? "body" : pointer;
    }
}

package io.testforge.testgen;

import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import io.testforge.testgen.TestModel.Binding;
import io.testforge.testgen.TestModel.Capture;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Check;
import io.testforge.testgen.TestModel.Input;
import io.testforge.testgen.TestModel.Invariant;
import io.testforge.testgen.TestModel.Load;
import io.testforge.testgen.TestModel.MixEntry;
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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The load target: a k6 script in TypeScript for module-load's capacity staircase, rendered from the templates
 * under {@code emitters/k6-load/} with JMustache. k6 makes the load and measures it; TestForge writes the script,
 * and module-load runs it and reads each step. No TestForge code runs in k6.
 *
 * <p>Output has three parts:
 * <ul>
 *   <li>a <b>scaffold</b>, written once: {@code load-settings.yml}, the {@code forge.load} settings that run the
 *       script — the staircase and the service level of the model's {@code load} section as
 *       {@code forge.load.capacity}, and each role's token passed from the environment;</li>
 *   <li><b>{@code generated/}</b>, replaced on every run: the model and the WireMock mappings of the generated
 *       mock;</li>
 *   <li>the <b>script</b> {@code load.ts}, written once and then owned by the team: an open model
 *       ({@code ramping-arrival-rate}) whose iterations each run one chain of the mix, picked by weight, with
 *       every sample tagged with its step. Each unreviewed status or input is a review marker, and
 *       {@code setup()} stops the run before any request while one is left: a draft never sends load.</li>
 * </ul>
 * Then {@link K6TargetCheck} runs {@code k6 inspect}; output that fails it fails the generation.
 */
public final class K6LoadEmitter {

    public static final String TARGET = "k6-load";
    /** Every review marker's failure message starts with it, as in every target. */
    public static final String REVIEW_MARKER = JavaJunitEmitter.REVIEW_MARKER;
    public static final String DEFAULT_K6 = "k6";
    public static final String SCRIPT = "load.ts";
    public static final String SETTINGS = "load-settings.yml";

    private static final Pattern ROLE = Pattern.compile("[A-Za-z0-9_-]+");
    /** Names the script binds at its top; a name from the document never shadows one. */
    private static final Set<String> TOP_NAMES = Set.of("http", "exec", "check", "pending", "review", "rates", "hold",
            "ramp", "maxVUs", "BASE_URL", "SCENARIO", "ROLES", "thresholds", "options", "setup", "MIX", "TOTAL",
            "currentStep", "url", "capture", "expectStatus", "headers", "tokenVariable", "handleSummary", "fill",
            "Answer");
    /** Names a chain function binds itself. */
    private static final Set<String> LOCAL_NAMES = Set.of("unique");

    private final boolean check;
    private final String k6;
    private final Template script;
    private final Template settings;

    /** Emits and runs the target's check with {@code k6}. */
    public K6LoadEmitter() {
        this(true, DEFAULT_K6);
    }

    /**
     * @param check run the target's check after writing
     * @param k6 the k6 of the check: a name on the PATH or a path, {@code k6} when blank
     */
    public K6LoadEmitter(boolean check, String k6) {
        this.check = check;
        this.k6 = k6 == null || k6.isBlank() ? DEFAULT_K6 : k6;
        Mustache.Compiler compiler = EmitterFiles.compiler(TARGET);
        this.script = compiler.compile(EmitterFiles.template(TARGET, "load"));
        this.settings = compiler.compile(EmitterFiles.template(TARGET, "settings"));
    }

    public EmitReport emit(TestModel model, Path outputDir) {
        for (String role : TestModel.roles(model.roles(), model.chains())) {
            if (!ROLE.matcher(role).matches()) {
                throw new IllegalArgumentException("Role " + TypeScriptText.literal(role)
                        + " cannot name an environment variable: use letters, digits, '-' and '_'");
            }
        }
        List<String> written = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        TestModel assessed = model.reassessed();
        Load load = assessed.load();
        if (load == null) {
            skipped.add("load: the model has no load section; generate it again with this version");
            EmitterFiles.writeGenerated(assessed, outputDir, written);
            return new EmitReport(TARGET, outputDir.toString(), written, kept, skipped, null, List.of(),
                    "no load section, so no script to check", null, List.of());
        }

        Map<String, ReviewItem> review = new HashMap<>();
        assessed.review().items().forEach(item -> review.put(item.chain(), item));
        List<Chain> mixed = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (MixEntry entry : load.mix()) {
            Chain chain = assessed.chain(entry.chain()).orElse(null);
            ReviewItem item = review.get(entry.chain());
            if (chain == null) {
                skipped.add(entry.chain() + ": in load.mix but not a chain of the model");
            } else if (item != null && item.status().equals(Review.BLOCKED)) {
                skipped.add(chain.id() + ": " + String.join("; ", item.needs()));
            } else if (entry.weight() < 1) {
                skipped.add(chain.id() + ": load.mix weight " + entry.weight() + " is below 1");
            } else if (seen.add(chain.id())) {
                mixed.add(chain);
                weights.add(entry.weight());
            }
        }

        // only roles the mix acts as beyond the listed ones: setup() requires the token of each
        List<String> roles = TestModel.roles(assessed.roles(), mixed);
        Map<String, Object> settingsView = settingsView(roles, load);
        EmitterFiles.once(outputDir, outputDir.resolve(SETTINGS), () -> settings.execute(settingsView), written, kept);
        if (mixed.isEmpty()) {
            skipped.add("load: the mix has no chain to run; add chains to load.mix, writes on purpose");
        } else {
            EmitterFiles.once(outputDir, outputDir.resolve(SCRIPT),
                    () -> script.execute(scriptView(assessed, load, mixed, weights)), written, kept);
        }

        EmitterFiles.writeGenerated(assessed, outputDir, written);

        boolean hasScript = written.contains(SCRIPT) || kept.contains(SCRIPT);
        K6TargetCheck.Result result = !check
                ? new K6TargetCheck.Result(null, List.of(), "the check is switched off", List.of())
                : !hasScript ? new K6TargetCheck.Result(null, List.of(), "no script to check", List.of())
                : K6TargetCheck.check(outputDir, k6, SCRIPT, load.plan().rates(), load.plan().stepHoldSeconds());
        return new EmitReport(TARGET, outputDir.toString(), written, kept, skipped, result.passed(),
                result.errors(), result.skipped(), null, result.checks());
    }

    // ---------------------------------------------------------------- the settings

    private static Map<String, Object> settingsView(List<String> roles, Load load) {
        int seconds = load.plan().rates().size() * (load.plan().stepHoldSeconds() + load.plan().rampSeconds());
        Map<String, Object> view = new HashMap<>();
        view.put("rates", load.plan().rates().stream().map(K6TargetCheck::rate).collect(Collectors.joining(",")));
        view.put("stepHold", load.plan().stepHoldSeconds());
        view.put("timeoutMinutes", (seconds + 59) / 60 + 5);
        view.put("maxP95", K6TargetCheck.rate(load.serviceLevel().maxP95Millis()));
        view.put("maxErrorRate", K6TargetCheck.rate(load.serviceLevel().maxErrorRate()));
        view.put("minDelivered", K6TargetCheck.rate(load.serviceLevel().minDelivered()));
        List<String> environment = roles.stream().map(K6LoadEmitter::tokenVariable)
                .map(variable -> "\"[" + variable + "]\": ${" + variable + ":}").toList();
        view.put("hasEnvironment", !environment.isEmpty());
        view.put("environment", environment);
        return view;
    }

    static String tokenVariable(String role) {
        return "TESTFORGE_ROLE_" + role.toUpperCase(Locale.ROOT).replace('-', '_') + "_TOKEN";
    }

    // ---------------------------------------------------------------- the script

    /** What a chain function uses, so the script fills only that, and what a person still has to review. */
    private static final class Uses {
        boolean unique;
        final List<String> reviews = new ArrayList<>();
    }

    private Map<String, Object> scriptView(TestModel model, Load load, List<Chain> chains, List<Integer> weights) {
        Set<String> top = new HashSet<>(TOP_NAMES);
        List<Map<String, Object>> functions = new ArrayList<>();
        List<Map<String, Object>> mix = new ArrayList<>();
        List<String> reviews = new ArrayList<>();
        for (int i = 0; i < chains.size(); i++) {
            Chain chain = chains.get(i);
            String local = chain.source() != null && chain.id().startsWith(chain.source() + ".")
                    ? chain.id().substring(chain.source().length() + 1) : chain.id();
            String function = EmitterFiles.unique(TypeScriptText.name(local), top);
            Uses uses = new Uses();
            chain.needs().stream().map(TypeScriptText::literal).forEach(uses.reviews::add);
            functions.add(chain(model, chain, function, uses));
            reviews.addAll(uses.reviews);
            mix.add(Map.of("weight", weights.get(i), "function", function));
        }
        Map<String, Object> view = new HashMap<>();
        view.put("marker", REVIEW_MARKER);
        view.put("reviews", reviews);
        view.put("rampSeconds", load.plan().rampSeconds());
        view.put("roles", TestModel.roles(model.roles(), chains).stream().map(TypeScriptText::literal).collect(Collectors.joining(", ")));
        view.put("functions", functions);
        view.put("mix", mix);
        return view;
    }

    private Map<String, Object> chain(TestModel model, Chain chain, String function, Uses uses) {
        Set<String> used = new HashSet<>(TOP_NAMES);
        used.addAll(LOCAL_NAMES);
        used.add(function);
        Map<String, String> captureVars = new LinkedHashMap<>();
        for (Step step : chain.allSteps()) {
            for (Capture capture : step.captures()) {
                captureVars.computeIfAbsent(capture.name(),
                        name -> EmitterFiles.unique(TypeScriptText.name(name), used));
            }
        }
        boolean hasCleanup = !chain.cleanup().isEmpty();
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step step : chain.steps()) {
            steps.add(step(model, step, captureVars, used, hasCleanup ? 4 : 2, false, role(chain, step), uses));
        }
        List<Map<String, Object>> cleanup = new ArrayList<>();
        for (Step step : chain.cleanup()) {
            cleanup.add(step(model, step, captureVars, used, 4, true, role(chain, step), uses));
        }
        Map<String, Object> view = new HashMap<>();
        view.put("function", function);
        view.put("chainLiteral", TypeScriptText.literal(chain.id()));
        view.put("usesUnique", uses.unique);
        view.put("captures", captureVars.values().stream().map(name -> Map.of("var", name)).toList());
        view.put("hasCleanup", hasCleanup);
        view.put("steps", steps);
        view.put("cleanup", cleanup);
        return view;
    }

    private static String role(Chain chain, Step step) {
        String role = chain.roleOf(step);
        return role == null ? "null" : TypeScriptText.literal(role);
    }

    private Map<String, Object> step(TestModel model, Step step, Map<String, String> captureVars, Set<String> used,
            int indent, boolean cleanup, String role, Uses uses) {
        Operation operation = model.operation(step.operation()).orElseThrow(() ->
                new IllegalArgumentException(step.id() + ": operation " + step.operation() + " is not in the model"));
        // a chain's function may carry its only operation's name: the answer is "<operation>Response"
        String var = EmitterFiles.unique(TypeScriptText.name(operation.operationId() + "-response"), used);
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
                // a main step runs only after its captures were made: the chain stops before it otherwise
                guard.add(value + " !== undefined");
            } else {
                Input input = model.input(binding.input()).orElseThrow(() -> new IllegalArgumentException(
                        step.id() + ": input " + binding.input() + " is not in the model"));
                value = filled(input.placeholder() == null ? "" : EmitterFiles.text(input.placeholder()), uses);
                if (input.needsReview()) {
                    uses.reviews.add(TypeScriptText.literal("value of " + binding.in() + " parameter "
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
            target.put(TypeScriptText.literal(binding.name()), value);
        }
        String body = "null";
        if (step.body() != null) {
            Input input = model.input(step.body()).orElseThrow(() -> new IllegalArgumentException(
                    step.id() + ": input " + step.body() + " is not in the model"));
            String contentType = operation.requestBody() == null || operation.requestBody().contentType() == null
                    ? "application/json" : operation.requestBody().contentType();
            headers.put(TypeScriptText.literal("Content-Type"), TypeScriptText.literal(contentType));
            body = filled(input.placeholder() == null ? "{}" : input.placeholder().toString(), uses);
            if (input.needsReview()) {
                uses.reviews.add(TypeScriptText.literal("request body of " + operation.call()));
            }
        }
        String url = "url(" + TypeScriptText.literal(operation.path())
                + (path.isEmpty() && query.isEmpty() ? "" : ", " + object(path))
                + (query.isEmpty() ? "" : ", " + object(query)) + ")";

        Check check = model.check(step.id()).orElse(null);
        boolean reviewed = check != null && check.reviewed();
        if (!reviewed) {
            uses.reviews.add(TypeScriptText.literal("expected status of " + operation.call()
                    + (check == null || check.documentedStatuses().isEmpty() ? ""
                    : " (documented: " + String.join(", ", check.documentedStatuses()) + ")")));
        }
        step.needs().stream().map(TypeScriptText::literal).forEach(uses.reviews::add);
        List<Map<String, Object>> captures = new ArrayList<>();
        for (Capture capture : step.captures()) {
            captures.add(Map.of(
                    "target", captureVars.get(capture.name()),
                    "response", var,
                    "pointer", TypeScriptText.literal(pointer(capture.pointer())),
                    "missing", TypeScriptText.literal(operation.call() + " returned " + display(capture.pointer()))));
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
                    "pointer", TypeScriptText.literal(pointer(invariant.pointer())),
                    "message", TypeScriptText.literal(operation.call() + " " + display(invariant.pointer())
                            + " equals " + invariant.equalsCapture())));
        }
        // the main steps stop the chain when a capture is missing; the cleanup skips only the step that needs it
        boolean guarded = cleanup && !guard.isEmpty();
        Map<String, Object> view = new HashMap<>();
        view.put("indent", " ".repeat(guarded ? indent + 2 : indent));
        view.put("var", var);
        view.put("method", TypeScriptText.literal(operation.method()));
        view.put("url", url);
        view.put("body", body);
        view.put("headers", "headers(" + role + (headers.isEmpty() ? "" : ", " + object(headers)) + ")");
        view.put("callLiteral", TypeScriptText.literal(operation.call()));
        view.put("reviewed", reviewed);
        view.put("statuses", reviewed ? check.expectedStatuses().stream().map(String::valueOf)
                .collect(Collectors.joining(", ")) : "");
        view.put("documented", check == null || check.documentedStatuses().isEmpty() ? ""
                : "; documented: " + String.join(", ", check.documentedStatuses()));
        view.put("captures", captures);
        view.put("stopOnMissing", !cleanup);
        view.put("invariants", invariants);
        view.put("guarded", guarded);
        view.put("guard", String.join(" && ", guard));
        return view;
    }

    /** A TypeScript expression for a placeholder: a literal, with {@code ${unique}} filled in at run time. */
    private static String filled(String placeholder, Uses uses) {
        String literal = TypeScriptText.literal(placeholder);
        if (!placeholder.contains(SampleValues.UNIQUE)) {
            return literal;
        }
        uses.unique = true;
        return "fill(" + literal + ", unique)";
    }

    private static String object(Map<String, String> entries) {
        return entries.entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue())
                .collect(Collectors.joining(", ", "{ ", " }"));
    }

    private static String pointer(String pointer) {
        return pointer == null ? "" : pointer;
    }

    private static String display(String pointer) {
        return pointer == null || pointer.isEmpty() ? "a body" : pointer;
    }
}

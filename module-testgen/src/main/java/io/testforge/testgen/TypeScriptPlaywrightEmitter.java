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
 * The TypeScript target: Playwright Test API tests, rendered from the templates under
 * {@code emitters/typescript-playwright/} with JMustache. No TestForge code runs in TypeScript: the
 * generated project needs {@code @playwright/test}, {@code typescript} and {@code @types/node}, and
 * no browser, since the tests use Playwright's request context.
 *
 * <p>Output has three parts:
 * <ul>
 *   <li>a <b>scaffold</b>, written once: {@code package.json}, {@code tsconfig.json} (strict, no emit,
 *       unused names refused), {@code playwright.config.ts} (JUnit XML under {@code build/test-results/})
 *       and {@code fixtures.ts}, whose fixtures read {@code TESTFORGE_BASE_URL}, {@code TESTFORGE_RUN_ID}
 *       and a role's {@code TESTFORGE_ROLE_<ROLE>_TOKEN} from the environment;</li>
 *   <li><b>{@code generated/}</b>, replaced on every run: the model and the WireMock mappings of the
 *       generated mock;</li>
 *   <li><b>tests</b> under {@code tests/}, one spec file per chain, written once and then owned by the
 *       team: regeneration never overwrites them.</li>
 * </ul>
 * Then {@link TypeScriptTargetCheck} checks the whole project; output that fails it fails the generation.
 */
public final class TypeScriptPlaywrightEmitter {

    public static final String TARGET = "typescript-playwright";
    /** Every review marker's failure message starts with it, as in every target. */
    public static final String REVIEW_MARKER = JavaJunitEmitter.REVIEW_MARKER;
    public static final String DEFAULT_NODE = "node";

    private static final Pattern ROLE = Pattern.compile("[A-Za-z0-9_-]+");
    /** Names a spec file binds at its top or in its test; a name from the document never shadows one. */
    private static final Set<String> LOCAL_NAMES = Set.of("api", "unique", "client", "failure", "cleanupFailure",
            "cleanup", "path", "capture", "required", "expectStatus", "review", "test", "expect", "randomUUID",
            "APIRequestContext", "APIResponse");

    private final boolean check;
    private final String node;
    private final Template test;
    private final Map<String, Template> scaffold = new LinkedHashMap<>();

    /** Emits and runs the target's check with {@code node}. */
    public TypeScriptPlaywrightEmitter() {
        this(true, DEFAULT_NODE);
    }

    /**
     * @param check run the target's check after writing
     * @param node the Node.js of the check: a name on the PATH or a path, {@code node} when blank
     */
    public TypeScriptPlaywrightEmitter(boolean check, String node) {
        this.check = check;
        this.node = node == null || node.isBlank() ? DEFAULT_NODE : node;
        Mustache.Compiler compiler = EmitterFiles.compiler(TARGET);
        this.test = compiler.compile(EmitterFiles.template(TARGET, "test"));
        scaffold.put("package.json", compiler.compile(EmitterFiles.template(TARGET, "package")));
        scaffold.put("tsconfig.json", compiler.compile(EmitterFiles.template(TARGET, "tsconfig")));
        scaffold.put("playwright.config.ts", compiler.compile(EmitterFiles.template(TARGET, "playwright-config")));
        scaffold.put("fixtures.ts", compiler.compile(EmitterFiles.template(TARGET, "fixtures")));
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

        Map<String, Object> scaffoldView = Map.of("marker", REVIEW_MARKER);
        scaffold.forEach((file, template) -> EmitterFiles.once(outputDir, outputDir.resolve(file),
                () -> template.execute(scaffoldView), written, kept));

        TestModel assessed = model.reassessed();
        Map<String, ReviewItem> review = new HashMap<>();
        assessed.review().items().forEach(item -> review.put(item.chain(), item));
        Set<String> files = new HashSet<>();
        for (Chain chain : assessed.chains()) {
            ReviewItem item = review.get(chain.id());
            if (item != null && item.status().equals(Review.BLOCKED)) {
                skipped.add(chain.id() + ": " + String.join("; ", item.needs()));
                continue;
            }
            String local = chain.source() != null && chain.id().startsWith(chain.source() + ".")
                    ? chain.id().substring(chain.source().length() + 1) : chain.id();
            String file = EmitterFiles.unique(TypeScriptText.fileName(local), files);
            EmitterFiles.once(outputDir, outputDir.resolve("tests").resolve(file + ".spec.ts"),
                    () -> test.execute(view(assessed, chain)), written, kept);
        }

        EmitterFiles.writeGenerated(assessed, outputDir, written);

        TypeScriptTargetCheck.Result result = check ? TypeScriptTargetCheck.check(outputDir, node)
                : new TypeScriptTargetCheck.Result(null, List.of(), "the check is switched off", List.of());
        return new EmitReport(TARGET, outputDir.toString(), written, kept, skipped, result.passed(),
                result.errors(), result.skipped(), null, result.checks());
    }

    // ---------------------------------------------------------------- the test view

    /** What a part of a spec file uses, so it imports and defines only that: unused names fail tsc. */
    private static final class Uses {
        boolean unique;
        boolean capture;
        boolean expect;
        boolean expectStatus;
        boolean review;
        boolean required;
        final Set<String> captures = new LinkedHashSet<>();
    }

    private Map<String, Object> view(TestModel model, Chain chain) {
        Set<String> used = new HashSet<>(LOCAL_NAMES);
        Map<String, String> captureVars = new LinkedHashMap<>();
        for (Step step : chain.allSteps()) {
            for (Capture capture : step.captures()) {
                captureVars.computeIfAbsent(capture.name(),
                        name -> EmitterFiles.unique(TypeScriptText.name(name), used));
            }
        }
        Map<String, String> clients = EmitterFiles.clients(chain, TypeScriptText::name, used);
        boolean hasCleanup = !chain.cleanup().isEmpty();
        Uses main = new Uses();
        Uses cleanupUses = new Uses();
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Step step : chain.steps()) {
            steps.add(step(model, step, clients.get(chain.roleOf(step)), captureVars, used, hasCleanup ? 4 : 2,
                    false, main));
        }
        List<Map<String, Object>> cleanup = new ArrayList<>();
        for (Step step : chain.cleanup()) {
            cleanup.add(step(model, step, clients.get(chain.roleOf(step)), captureVars, used, 2, true, cleanupUses));
        }

        // the clients its own steps act through, and no other: tsc refuses an unused parameter
        List<String> arguments = new ArrayList<>(chain.cleanup().stream().map(chain::roleOf).map(clients::get)
                .distinct().toList());
        List<String> parameters = new ArrayList<>(arguments.stream().map(name -> name + ": APIRequestContext")
                .toList());
        if (cleanupUses.unique) {
            parameters.add("unique: string");
            arguments.add("unique");
        }
        for (String var : captureVars.values()) {
            if (cleanupUses.captures.contains(var)) {
                parameters.add(var + ": string | undefined");
                arguments.add(var);
            }
        }

        boolean expectStatus = main.expectStatus || cleanupUses.expectStatus;
        boolean capture = main.capture || cleanupUses.capture;
        boolean expect = expectStatus || main.expect || cleanupUses.expect;
        boolean unique = main.unique || (hasCleanup && cleanupUses.unique);
        List<String> imports = new ArrayList<>();
        if (unique) {
            imports.add("import { randomUUID } from \"node:crypto\";");
        }
        List<String> types = new ArrayList<>();
        if (hasCleanup) {
            types.add("APIRequestContext");
        }
        if (capture || expectStatus) {
            types.add("APIResponse");
        }
        if (!types.isEmpty()) {
            imports.add("import type { " + String.join(", ", types) + " } from \"@playwright/test\";");
        }
        imports.add(expect ? "import { test, expect } from \"../fixtures\";" : "import { test } from \"../fixtures\";");

        Map<String, Object> view = new HashMap<>();
        view.put("chainLiteral", TypeScriptText.literal(chain.id()));
        view.put("imports", imports);
        view.put("clients", clients.entrySet().stream().map(client -> Map.of("var", client.getValue(),
                "roleArgument", client.getKey() == null ? "" : TypeScriptText.literal(client.getKey()))).toList());
        view.put("marker", REVIEW_MARKER);
        // a list to loop over: after a bare review(...), which returns never, tsc holds the rest to be unreachable
        view.put("hasChainNeeds", !chain.needs().isEmpty());
        view.put("chainNeeds", chain.needs().stream().map(TypeScriptText::literal).toList());
        view.put("usesUnique", unique);
        view.put("captures", captureVars.values().stream().map(name -> Map.of("var", name)).toList());
        view.put("hasCleanup", hasCleanup);
        view.put("steps", steps);
        view.put("cleanup", cleanup);
        view.put("cleanupParameters", String.join(", ", parameters));
        view.put("cleanupArguments", String.join(", ", arguments));
        view.put("usesCapture", capture);
        view.put("usesExpectStatus", expectStatus);
        view.put("usesReview", main.review || cleanupUses.review || !chain.needs().isEmpty());
        view.put("usesRequired", main.required || cleanupUses.required);
        return view;
    }

    private Map<String, Object> step(TestModel model, Step step, String client, Map<String, String> captureVars,
            Set<String> used, int indent, boolean cleanup, Uses uses) {
        Operation operation = model.operation(step.operation()).orElseThrow(() ->
                new IllegalArgumentException(step.id() + ": operation " + step.operation() + " is not in the model"));
        String var = EmitterFiles.unique(TypeScriptText.name(operation.operationId()), used);
        List<String> inputReviews = new ArrayList<>();
        Map<String, String> path = new LinkedHashMap<>();
        Map<String, String> query = new LinkedHashMap<>();
        Map<String, String> headers = new LinkedHashMap<>();
        Set<String> guard = new LinkedHashSet<>();
        for (Binding binding : step.bindings()) {
            String value;
            if (binding.capture() != null) {
                String captured = captureVars.get(binding.capture());
                if (captured == null) {
                    throw new IllegalArgumentException(step.id() + ": capture " + binding.capture()
                            + " is not made by any step of the chain");
                }
                if (cleanup) {
                    // the cleanup step runs only when every capture it reads was made
                    guard.add(captured + " !== undefined");
                    uses.captures.add(captured);
                    value = captured;
                } else {
                    uses.required = true;
                    value = "required(" + captured + ", " + TypeScriptText.literal(binding.capture()) + ")";
                }
            } else {
                Input input = model.input(binding.input()).orElseThrow(() -> new IllegalArgumentException(
                        step.id() + ": input " + binding.input() + " is not in the model"));
                value = filled(input.placeholder() == null ? "" : EmitterFiles.text(input.placeholder()), uses);
                if (input.needsReview()) {
                    uses.review = true;
                    inputReviews.add(TypeScriptText.literal("value of " + binding.in() + " parameter "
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
        String data = null;
        if (step.body() != null) {
            Input input = model.input(step.body()).orElseThrow(() -> new IllegalArgumentException(
                    step.id() + ": input " + step.body() + " is not in the model"));
            String contentType = operation.requestBody() == null || operation.requestBody().contentType() == null
                    ? "application/json" : operation.requestBody().contentType();
            headers.put(TypeScriptText.literal("Content-Type"), TypeScriptText.literal(contentType));
            data = filled(input.placeholder() == null ? "{}" : input.placeholder().toString(), uses);
            if (input.needsReview()) {
                uses.review = true;
                inputReviews.add(TypeScriptText.literal("request body of " + operation.call()));
            }
        }
        String url = path.isEmpty() ? "path(" + TypeScriptText.literal(operation.path()) + ")"
                : "path(" + TypeScriptText.literal(operation.path()) + ", " + object(path) + ")";
        List<String> options = new ArrayList<>();
        options.add("method: " + TypeScriptText.literal(operation.method()));
        if (!query.isEmpty()) {
            options.add("params: " + object(query));
        }
        if (!headers.isEmpty()) {
            options.add("headers: " + object(headers));
        }
        if (data != null) {
            options.add("data: " + data);
        }

        Check check = model.check(step.id()).orElse(null);
        boolean reviewed = check != null && check.reviewed();
        List<Map<String, Object>> captures = new ArrayList<>();
        for (Capture capture : step.captures()) {
            String target = captureVars.get(capture.name());
            if (cleanup) {
                uses.captures.add(target);
            }
            captures.add(Map.of(
                    "target", target,
                    "response", var,
                    "pointer", TypeScriptText.literal(pointer(capture.pointer())),
                    "missing", TypeScriptText.literal(operation.call() + " returned no "
                            + display(capture.pointer()))));
        }
        List<Map<String, Object>> invariants = new ArrayList<>();
        for (Invariant invariant : check == null ? List.<Invariant>of() : check.invariants()) {
            String expected = captureVars.get(invariant.equalsCapture());
            if (expected == null) {
                throw new IllegalArgumentException(step.id() + ": invariant compares with capture "
                        + invariant.equalsCapture() + ", which no step of the chain makes");
            }
            if (cleanup) {
                uses.captures.add(expected);
            }
            invariants.add(Map.of(
                    "expected", expected,
                    "response", var,
                    "pointer", TypeScriptText.literal(pointer(invariant.pointer())),
                    "message", TypeScriptText.literal(operation.call() + " " + display(invariant.pointer())
                            + " equals " + invariant.equalsCapture())));
        }
        if (!captures.isEmpty() || !invariants.isEmpty()) {
            uses.capture = true;
            uses.expect = true;
        }
        uses.expectStatus |= reviewed;
        uses.review |= !reviewed || !step.needs().isEmpty();
        boolean guarded = cleanup && !guard.isEmpty();
        Map<String, Object> view = new HashMap<>();
        view.put("indent", " ".repeat(guarded ? indent + 2 : indent));
        view.put("var", var);
        view.put("client", client);
        // a response nothing reads is not bound to a name: tsc refuses the unused local
        view.put("assigned", reviewed || !captures.isEmpty() || !invariants.isEmpty());
        view.put("inputReviews", inputReviews);
        view.put("url", url);
        view.put("options", options);
        view.put("reviewed", reviewed);
        view.put("statuses", reviewed ? check.expectedStatuses().stream().map(String::valueOf)
                .collect(Collectors.joining(", ")) : "");
        view.put("callLiteral", TypeScriptText.literal(operation.call()));
        view.put("statusReview", TypeScriptText.literal("expected status of " + operation.call()
                + (check == null || check.documentedStatuses().isEmpty() ? ""
                : " (documented: " + String.join(", ", check.documentedStatuses()) + ")")));
        view.put("captures", captures);
        view.put("invariants", invariants);
        view.put("needs", step.needs().stream().map(TypeScriptText::literal).toList());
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
        return literal + ".replaceAll(" + TypeScriptText.literal(SampleValues.UNIQUE) + ", unique)";
    }

    private static String object(Map<String, String> entries) {
        return entries.entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue())
                .collect(Collectors.joining(", ", "{ ", " }"));
    }

    private static String pointer(String pointer) {
        return pointer == null ? "" : pointer;
    }

    private static String display(String pointer) {
        return pointer == null || pointer.isEmpty() ? "body" : pointer;
    }
}

package io.testforge.testgen;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.testforge.testgen.TestModel.Binding;
import io.testforge.testgen.TestModel.Capture;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Check;
import io.testforge.testgen.TestModel.Input;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Response;
import io.testforge.testgen.TestModel.Review;
import io.testforge.testgen.TestModel.Source;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The drafts module-security's {@code BusinessScenarioGenerator} writes, {@code business-scenario-drafts.json},
 * as chains of a test model: who does what to whose object, step by step, in the roles a person gave the seed.
 *
 * <p>The file is the whole interface between the two modules, and it is untrusted input: its names reach file
 * names and source code. It is read strictly — a field, value or id the generator does not write is refused with
 * the place it is at, never with its text — and all of it before anything is generated.
 *
 * <p>Nothing is added to what the draft says. Expected statuses stay empty, no step is expected to be refused
 * because of its phase or the draft's kind, and everything the draft lists under {@code needs} becomes a review
 * marker: an unreviewed status or input, or a line of {@link Chain#needs()} or {@link TestModel.Step#needs()}.
 * What the model has no field for is in {@link Outcome#notes()}.
 */
public final class ScenarioDrafts {

    /** The {@code formatVersion} of the file this reads. */
    public static final int FORMAT_VERSION = 1;

    static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DRAFTS = 500;
    private static final int MAX_STEPS = 64;

    private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z][a-zA-Z0-9_-]{0,63}");
    private static final Pattern PARAMETER = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,39}");
    private static final Pattern METHOD = Pattern.compile("GET|HEAD|OPTIONS|POST|PUT|PATCH|DELETE");
    private static final Pattern PATH = Pattern.compile("/[a-zA-Z0-9_{}/-]{0,511}");
    private static final Pattern CALL = Pattern.compile("(?:" + METHOD + ") " + PATH);
    private static final Pattern POINTER = Pattern.compile("(?:/[a-zA-Z0-9_]{0,40}){0,64}");
    private static final Pattern REASON = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9-]{0,199}");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9_-]{0,127})}");
    private static final Pattern TEMPLATE_PARAMETER = Pattern.compile("\\{([^}/]+)}");
    private static final String INPUT = "input_";
    /** What a draft asks for and the model has no field for: a person writes it in the generated test. */
    private static final Set<String> BY_HAND = Set.of("tenant-policy", "invariants", "assertions");

    private static final ObjectMapper MAPPER = mapper();

    private final String location;
    private final List<Draft> drafts;

    private ScenarioDrafts(String location, List<Draft> drafts) {
        this.location = location;
        this.drafts = drafts;
    }

    /**
     * A model with the drafts' chains.
     *
     * @param outcomes one per draft, in the file's order
     */
    public record Merged(TestModel model, List<Outcome> outcomes) {
        public Merged {
            outcomes = List.copyOf(outcomes);
        }
    }

    /**
     * What became of one draft.
     *
     * @param id the draft's id, the one its seed has
     * @param status {@code needs_review}, or {@code blocked} when it gives no test
     * @param chain the {@link Chain#id()} it became, or {@code null} when blocked
     * @param calls its calls in order, cleanup last
     * @param notes why it is blocked, or what of it the model cannot hold
     */
    public record Outcome(String id, String status, String chain, List<String> calls, List<String> notes) {
        public Outcome {
            calls = List.copyOf(calls);
            notes = List.copyOf(notes);
        }
    }

    // ---------------------------------------------------------------- reading

    /** @throws IllegalArgumentException when the file is missing, too large or not what the generator writes */
    public static ScenarioDrafts read(Path file) {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_BYTES + 1);
        } catch (IOException e) {
            throw new IllegalArgumentException(file + " cannot be read", e);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException(file + " is larger than " + MAX_BYTES / 1024 / 1024 + " MiB");
        }
        Report report;
        try {
            JsonNode tree = MAPPER.readTree(bytes);
            JsonNode version = tree.path("formatVersion");
            if (!version.isIntegralNumber() || version.asLong() != FORMAT_VERSION) {
                throw new IllegalArgumentException(file + " is not a business-scenario-drafts.json of format version "
                        + FORMAT_VERSION + ", the one this TestForge reads");
            }
            report = MAPPER.treeToValue(tree, Report.class);
        } catch (JsonMappingException e) {
            // the cause's text quotes the file, which is untrusted: say where, not what
            throw new IllegalArgumentException(file + " is not a draft report: " + at(e)
                    + " is missing, unknown or not what BusinessScenarioGenerator writes", e);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(file + " is not JSON: line "
                    + (e.getLocation() == null ? "?" : e.getLocation().getLineNr()), e);
        } catch (IOException e) {
            throw new IllegalArgumentException(file + " cannot be read", e);
        }
        Set<String> ids = new HashSet<>();
        for (Draft draft : report.drafts()) {
            // a-b, a_b and AB would name one test file, and a file is written once
            if (!ids.add(draft.id().replaceAll("[-_]", "").toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(file + ": the id of draft " + draft.id()
                        + " is there twice, or differs from another only in case, '-' or '_'");
            }
        }
        return new ScenarioDrafts(file.toString(), report.drafts());
    }

    private static ObjectMapper mapper() {
        ObjectMapper mapper = JsonMapper.builder()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .build();
        mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build());
        return mapper;
    }

    private static String at(JsonMappingException e) {
        StringBuilder path = new StringBuilder();
        for (JsonMappingException.Reference reference : e.getPath()) {
            if (reference.getFieldName() == null) {
                path.append('[').append(reference.getIndex()).append(']');
            } else {
                path.append(path.isEmpty() ? "" : ".").append(
                        IDENTIFIER.matcher(reference.getFieldName()).matches() ? reference.getFieldName() : "?");
            }
        }
        return path.isEmpty() ? "its content" : path.toString();
    }

    // ---------------------------------------------------------------- into the model

    /**
     * {@code model} with one chain, {@code scenario.<draft id>}, for each draft that is not blocked, after its own
     * chains; those, the load mix included, stay as they are.
     *
     * @param source the {@link Source#id()} of the document the drafts were generated from
     * @throws IllegalArgumentException when a draft calls an operation that document does not have, or does not
     *         fit together; the model is never extended by a part of the file
     */
    public Merged addTo(TestModel model, String source) {
        Map<String, Operation> operations = new HashMap<>();
        model.api().operations().stream().filter(operation -> operation.source().equals(source))
                .forEach(operation -> operations.put(operation.call(), operation));
        List<Source> sources = new ArrayList<>(model.provenance().sources());
        List<Chain> chains = new ArrayList<>(model.chains());
        List<Input> inputs = new ArrayList<>(model.inputs());
        List<Check> checks = new ArrayList<>(model.checks());
        List<Outcome> outcomes = new ArrayList<>();
        for (Draft draft : drafts) {
            if (draft.blocked()) {
                outcomes.add(new Outcome(draft.id(), Review.BLOCKED, null, List.of(),
                        draft.needs().stream().map(need -> words(need.reason())).toList()));
                continue;
            }
            Conversion conversion = new Conversion(draft, operations);
            Chain chain = conversion.chain();
            if (!conversion.impossible.isEmpty()) {
                outcomes.add(new Outcome(draft.id(), Review.BLOCKED, null, conversion.calls, conversion.impossible));
                continue;
            }
            if (model.chain(chain.id()).isPresent()) {
                throw new IllegalArgumentException("draft " + draft.id() + ": the model already has a chain "
                        + chain.id());
            }
            sources.add(new Source("scenario", draft.id(), location));
            chains.add(chain);
            inputs.addAll(conversion.inputs.values());
            checks.addAll(conversion.checks);
            outcomes.add(new Outcome(draft.id(), Review.NEEDS_REVIEW, chain.id(), conversion.calls,
                    conversion.notes));
        }
        TestModel merged = new TestModel(model.formatVersion(),
                new TestModel.Provenance(model.provenance().generator(), sources), model.api(), chains,
                TestModel.roles(model.roles(), chains), inputs, checks, model.mocks(), null, model.load());
        return new Merged(merged.reassessed(), outcomes);
    }

    private static String words(String code) {
        return code.replace('-', ' ');
    }

    /** One draft as a chain. */
    private static final class Conversion {

        private final Draft draft;
        private final Map<String, Operation> operations;
        private final String id;
        private final String role;
        /** Captures made so far: the draft's name for each, and whether the model can hold it. */
        private final Map<String, Boolean> captured = new HashMap<>();
        private final Map<String, List<String>> needs = new HashMap<>();
        private final List<String> chainNeeds = new ArrayList<>();
        private final Map<String, Input> inputs = new LinkedHashMap<>();
        private final List<Check> checks = new ArrayList<>();
        private final List<String> calls = new ArrayList<>();
        private final List<String> notes = new ArrayList<>();
        private final List<String> impossible = new ArrayList<>();

        Conversion(Draft draft, Map<String, Operation> operations) {
            this.draft = draft;
            this.operations = operations;
            this.id = "scenario." + draft.id();
            this.role = draft.test().steps().getFirst().role();
        }

        Chain chain() {
            Map<String, Step> byId = new LinkedHashMap<>();
            for (Step step : draft.test().allSteps()) {
                if (byId.put(step.id(), step) != null) {
                    throw refused("step " + step.id() + " is there twice");
                }
                if (!operations.containsKey(step.request().call())) {
                    throw refused("step " + step.id() + " calls " + step.request().call()
                            + ", which the document does not have: generate the drafts from this document again");
                }
                calls.add(step.request().call());
            }
            List<TestModel.Step> steps = draft.test().steps().stream().map(this::step).toList();
            List<TestModel.Step> cleanup = draft.test().cleanup().stream().map(this::step).toList();
            draft.needs().forEach(need -> review(need, byId));
            return new Chain(id, draft.id(), role, steps.stream().map(this::withNeeds).toList(),
                    cleanup.stream().map(this::withNeeds).toList(), chainNeeds);
        }

        private TestModel.Step withNeeds(TestModel.Step step) {
            return new TestModel.Step(step.id(), step.operation(), step.bindings(), step.body(), step.captures(),
                    step.role(), needs.getOrDefault(step.id(), List.of()));
        }

        private void need(String stepId, String what) {
            needs.computeIfAbsent(stepId, ignored -> new ArrayList<>()).add(what);
        }

        private TestModel.Step step(Step step) {
            String stepId = id + "." + step.id();
            Request request = step.request();
            Operation operation = operations.get(request.call());
            List<Binding> bindings = new ArrayList<>();
            Set<String> inPath = new LinkedHashSet<>();
            Matcher matcher = TEMPLATE_PARAMETER.matcher(operation.path());
            while (matcher.find()) {
                inPath.add(matcher.group(1));
            }
            for (String name : inPath) {
                String value = request.pathParameters().get(name);
                if (value == null) {
                    throw refused("step " + step.id() + " gives no value for {" + name + "} of " + operation.call());
                }
                bind(stepId, step, operation, "path", name, value, bindings);
            }
            request.pathParameters().keySet().stream().filter(name -> !inPath.contains(name))
                    .forEach(name -> notes.add(step.id() + ": path parameter " + name + " is not in "
                            + operation.call() + " and is not sent"));
            request.queryParameters().forEach((name, value) ->
                    bind(stepId, step, operation, "query", name, value, bindings));
            for (TestModel.Parameter parameter : operation.parameters()) {
                if (parameter.required() && !parameter.in().equals("path")
                        && !(parameter.in().equals("query") && request.queryParameters().containsKey(parameter.name()))) {
                    need(stepId, parameter.in() + " parameter " + parameter.name() + " of " + operation.call()
                            + ": the document requires it and the draft sends none");
                }
            }
            String body = body(stepId, step, operation);

            List<Capture> captures = new ArrayList<>();
            step.captures().forEach((name, pointer) -> {
                if (captured.put(name, !pointer.isEmpty()) != null) {
                    throw refused("capture " + name + " is made twice");
                }
                if (pointer.isEmpty()) {
                    notes.add(step.id() + ": the draft keeps the whole body of " + operation.call() + " as " + name
                            + "; the model keeps single fields, so capture the ones to compare");
                } else {
                    captures.add(new Capture(name, pointer));
                }
            });
            checks.add(new Check(stepId, List.of(), operation.responses().stream().map(Response::status).toList(),
                    List.of()));
            return new TestModel.Step(stepId, operation.id(), bindings, body, captures,
                    Objects.equals(step.role(), role) ? null : step.role());
        }

        private void bind(String stepId, Step step, Operation operation, String in, String name, String value,
                List<Binding> bindings) {
            String variable = variable(value);
            if (variable == null) {
                throw refused("step " + step.id() + ": " + in + " parameter " + name
                        + " is a value; a draft holds only ${...} names");
            }
            Boolean field = captured.get(variable);
            if (field != null) {
                if (!field) {
                    impossible.add(step.id() + ": " + in + " parameter " + name + " of " + operation.call()
                            + " is a whole response body, which the model cannot hold");
                }
                bindings.add(new Binding(in, name, variable, null));
                return;
            }
            TestModel.Schema schema = operation.parameter(in, name).map(TestModel.Parameter::schema).orElse(null);
            bindings.add(new Binding(in, name, null, input(stepId, step, variable, "parameter", name,
                    in.equals("path") || schema == null ? JsonNodeFactory.instance.textNode("review-" + name)
                            : SampleValues.request(name, schema))));
        }

        private String body(String stepId, Step step, Operation operation) {
            if (step.request().body() == null) {
                if (operation.requestBody() != null && operation.requestBody().required()) {
                    need(stepId, "request body of " + operation.call()
                            + ": the document requires one and the draft sends none");
                }
                return null;
            }
            // the generator writes the body as JSON text: one string, "${name}", that stands for the whole value
            String text = step.request().body();
            String variable = text.length() > 2 && text.startsWith("\"") && text.endsWith("\"")
                    ? variable(text.substring(1, text.length() - 1)) : null;
            if (variable == null) {
                throw refused("step " + step.id() + ": the request body is a value; a draft holds only ${...} names");
            }
            if (captured.containsKey(variable)) {
                impossible.add(step.id() + ": the body of " + operation.call()
                        + " comes from an earlier response, and the model sends only inputs as bodies");
                return null;
            }
            TestModel.Schema schema = operation.requestBody() == null ? null : operation.requestBody().schema();
            return input(stepId, step, variable, "body", null, schema == null ? JsonNodeFactory.instance.objectNode()
                    : SampleValues.request(null, schema));
        }

        private static String variable(String value) {
            Matcher matcher = VARIABLE.matcher(value);
            return matcher.matches() ? matcher.group(1) : null;
        }

        /** Steps that send the same {@code ${input_...}} share one input; a person supplies every one. */
        private String input(String stepId, Step step, String variable, String kind, String target,
                JsonNode placeholder) {
            if (!variable.startsWith(INPUT)) {
                throw refused("step " + step.id() + " uses " + variable + ", which no earlier step captures");
            }
            String name = id + "." + variable;
            inputs.computeIfAbsent(name, ignored -> new Input(name, stepId, kind, target, placeholder, true));
            return name;
        }

        /** What the draft owes, where a person will look for it: at the call, or before the first one. */
        private void review(Need need, Map<String, Step> byId) {
            if (need.step().equals("suite")) {
                byHand(need);
                chainNeeds.add(words(need.kind()) + ": " + words(need.reason()));
                return;
            }
            Step step = byId.get(need.step());
            if (step == null && need.step().equals("step" + (draft.chain().size() - 1))) {
                // files written before December 2026 number the last call in their needs, though it became the probe
                step = byId.get("probe");
            }
            if (step == null) {
                throw refused("it asks about step " + need.step() + ", which it does not have");
            }
            if (need.kind().equals("statuses")
                    || need.kind().equals("input") && inputs.containsKey(id + "." + need.binding())) {
                return; // an unreviewed check and an input to supply are markers already
            }
            String stepId = id + "." + step.id();
            String call = step.request().call();
            if (step.phase() == Phase.VERIFY && need.kind().equals("assertions")) {
                // a capture before the probe and an invariant here say it in the model
                need(stepId, "what " + call + " must still show after " + probe()
                        + ", compared with the read before it: a status says what was answered, not what was done ("
                        + words(need.reason()) + ")");
                return;
            }
            byHand(need);
            String what = words(need.kind()) + " of " + call + ": " + words(need.reason());
            if (need.kind().equals("cleanup-policy")) {
                chainNeeds.add(what); // whether to delete is decided before anything is created
            } else {
                need(stepId, what);
            }
        }

        private void byHand(Need need) {
            if (BY_HAND.contains(need.kind())) {
                notes.add(need.step() + ": " + words(need.reason())
                        + " — the model has no field for it, so it is written in the generated test");
            }
        }

        private String probe() {
            return draft.test().steps().stream().filter(step -> step.phase() == Phase.PROBE).findFirst()
                    .map(step -> step.request().call() + " as " + step.role()).orElse("the steps before it");
        }

        private IllegalArgumentException refused(String why) {
            return new IllegalArgumentException("draft " + draft.id() + ": " + why);
        }
    }

    // ---------------------------------------------------------------- the file, as BusinessScenarioReport writes it

    private record Report(int formatVersion, List<JsonNode> operations, List<JsonNode> links, List<Draft> drafts) {
        Report {
            drafts = bounded(drafts, MAX_DRAFTS);
        }
    }

    private record Draft(String id, String status, List<String> chain, List<Need> needs, Suite suite) {
        Draft {
            matches(id, IDENTIFIER);
            needs = List.copyOf(needs);
            chain = List.copyOf(chain);
            chain.forEach(call -> matches(call, CALL));
            if (!(status.equals(Review.BLOCKED) && suite == null && !needs.isEmpty()
                    || status.equals(Review.NEEDS_REVIEW) && suite != null && suite.id().equals(id))) {
                throw new IllegalArgumentException("status and suite");
            }
        }

        boolean blocked() {
            return status.equals(Review.BLOCKED);
        }

        Case test() {
            return suite.cases().getFirst();
        }
    }

    private record Need(String step, String kind, String binding, String reason) {
        Need {
            matches(step, IDENTIFIER);
            matches(kind, IDENTIFIER);
            matches(reason, REASON);
            if (binding != null) {
                matches(binding, IDENTIFIER);
            }
        }
    }

    /** A generated suite has one case and no policy yet; one a person edited is for BusinessSecurityRunner. */
    private record Suite(String id, String version, List<String> roles, List<String> checks, List<Case> cases,
            List<JsonNode> exclusions, Map<String, JsonNode> tenants) {
        Suite {
            matches(id, IDENTIFIER);
            if (cases.size() != 1 || !exclusions.isEmpty() || !tenants.isEmpty()) {
                throw new IllegalArgumentException("not a generated suite");
            }
            cases = List.copyOf(cases);
        }
    }

    private record Case(String id, String kind, String method, String path, String role, List<Step> steps,
            List<Step> cleanup) {
        Case {
            steps = bounded(steps, MAX_STEPS);
            cleanup = bounded(cleanup, MAX_STEPS);
            if (steps.isEmpty()) {
                throw new IllegalArgumentException("no steps");
            }
        }

        List<Step> allSteps() {
            return java.util.stream.Stream.concat(steps.stream(), cleanup.stream()).toList();
        }
    }

    private enum Phase { CONTROL, PROBE, VERIFY }

    /** Statuses and assertions are empty in a draft: filled-in ones would be lost here, so they are refused. */
    private record Step(String id, Phase phase, String role, Request request, List<JsonNode> statuses,
            List<JsonNode> assertions, Map<String, String> captures) {
        Step {
            matches(id, IDENTIFIER);
            matches(role, IDENTIFIER);
            Objects.requireNonNull(phase);
            Objects.requireNonNull(request);
            if (id.equals("suite") || !statuses.isEmpty() || !assertions.isEmpty()) {
                throw new IllegalArgumentException("not a generated step");
            }
            captures = names(captures, IDENTIFIER);
            captures.values().forEach(pointer -> matches(pointer, POINTER));
        }
    }

    private record Request(String method, String pathTemplate, Map<String, String> pathParameters,
            Map<String, String> queryParameters, String body, String contentType) {
        Request {
            matches(method, METHOD);
            matches(pathTemplate, PATH);
            pathParameters = names(pathParameters, PARAMETER);
            queryParameters = names(queryParameters, PARAMETER);
            if (contentType != null && !contentType.equals("application/json")) {
                throw new IllegalArgumentException("content type");
            }
        }

        String call() {
            return method + " " + pathTemplate;
        }
    }

    private static void matches(String value, Pattern pattern) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("a name of another form");
        }
    }

    private static <T> List<T> bounded(List<T> list, int max) {
        if (list.size() > max) {
            throw new IllegalArgumentException("more than " + max);
        }
        return List.copyOf(list);
    }

    /** In the file's order, which is the order of the generated code. */
    private static Map<String, String> names(Map<String, String> map, Pattern pattern) {
        map.forEach((name, value) -> {
            matches(name, pattern);
            Objects.requireNonNull(value);
        });
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }
}

package io.testforge.testgen;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * What to test, never how a language says it: {@code test-model.json}, held to
 * {@code test-model.schema.json} in this package. Any program can read it; an
 * emitter in another language needs only the schema.
 *
 * <p>The model holds no observed values and no credentials: inputs are
 * synthetic placeholders ({@code ${unique}} stands for a per-run suffix) and
 * expected statuses stay empty until a person reviews them.
 *
 * @param formatVersion {@value #FORMAT_VERSION} for this shape
 * @param provenance where the model came from
 * @param api the operations of every source, as the tests see them
 * @param chains what a test does: one chain is one generated test
 * @param roles the roles chains act as; tokens are configured, never stored here
 * @param inputs values a chain sends that no earlier step produced
 * @param checks what each step must answer; empty expectations are review markers
 * @param mocks one stub per operation, for running generated tests offline
 * @param review whether the model can be emitted as finished tests
 * @param load what a load run offers; absent in a model written before it, which then has no load target
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TestModel(
        int formatVersion,
        Provenance provenance,
        Api api,
        List<Chain> chains,
        List<String> roles,
        List<Input> inputs,
        List<Check> checks,
        List<Mock> mocks,
        Review review,
        Load load) {

    public static final int FORMAT_VERSION = 1;

    public TestModel {
        chains = copy(chains);
        roles = copy(roles);
        inputs = copy(inputs);
        checks = copy(checks);
        mocks = copy(mocks);
    }

    /** A model without a load section. */
    public TestModel(int formatVersion, Provenance provenance, Api api, List<Chain> chains, List<String> roles,
            List<Input> inputs, List<Check> checks, List<Mock> mocks, Review review) {
        this(formatVersion, provenance, api, chains, roles, inputs, checks, mocks, review, null);
    }

    /** The same model with its review assessed again, after checks or inputs were filled in. */
    public TestModel reassessed() {
        return new TestModel(formatVersion, provenance, api, chains, roles, inputs, checks, mocks,
                TestModelReview.assess(this), load);
    }

    /**
     * Every role {@code chains} act as, {@link #roles} first: a role a reviewer gave one step needs its token
     * too, whether or not they also listed it.
     */
    static List<String> roles(List<String> listed, List<Chain> chains) {
        Set<String> result = new LinkedHashSet<>(listed);
        for (Chain chain : chains) {
            chain.allSteps().stream().map(chain::roleOf).filter(Objects::nonNull).forEach(result::add);
        }
        return List.copyOf(result);
    }

    public Optional<Chain> chain(String id) {
        return chains.stream().filter(chain -> chain.id().equals(id)).findFirst();
    }

    public Optional<Operation> operation(String id) {
        return api == null ? Optional.empty()
                : api.operations().stream().filter(operation -> operation.id().equals(id)).findFirst();
    }

    public Optional<Check> check(String stepId) {
        return checks.stream().filter(check -> check.step().equals(stepId)).findFirst();
    }

    public Optional<Input> input(String name) {
        return inputs.stream().filter(input -> input.name().equals(name)).findFirst();
    }

    /**
     * @param generator what wrote the model
     * @param sources every input the model was derived from
     */
    public record Provenance(String generator, List<Source> sources) {
        public Provenance {
            sources = copy(sources);
        }
    }

    /**
     * @param kind {@code openapi}, {@code recipe} or {@code scenario} (from {@code ./forge}), or {@code manual}
     * @param id the source's id: a spec id from {@code forge.api-discovery.specs}, a recipe or scenario id
     * @param location where it was read from; never a URL with credentials
     */
    public record Source(String kind, String id, String location) {
    }

    public record Api(List<Operation> operations) {
        public Api {
            operations = copy(operations);
        }
    }

    /**
     * @param id {@code <source>.<operationId>}, unique in the model
     * @param source the {@link Source#id()} it came from
     * @param path the path template, {@code /tasks/{taskId}}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Operation(
            String id,
            String source,
            String method,
            String path,
            String operationId,
            List<Parameter> parameters,
            Body requestBody,
            List<Response> responses,
            boolean deprecated) {

        public Operation {
            parameters = copy(parameters);
            responses = copy(responses);
        }

        /** {@code POST /tasks}: how reports and review notes name a call. */
        @JsonIgnore
        public String call() {
            return method + " " + path;
        }

        public Optional<Parameter> parameter(String in, String name) {
            return parameters.stream().filter(p -> p.in().equals(in) && p.name().equals(name)).findFirst();
        }
    }

    /** @param in {@code path}, {@code query}, {@code header} or {@code cookie} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Parameter(String name, String in, boolean required, Schema schema) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Body(boolean required, String contentType, Schema schema) {
    }

    /** @param status as documented: {@code 201}, {@code 2XX} or {@code default} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Response(String status, String contentType, Schema schema) {
    }

    /**
     * The shape of a value, a JSON Schema subset: types only, never examples or
     * descriptions from the document.
     *
     * @param type a JSON Schema type, or absent when the document composes or leaves it open
     * @param values the allowed values of an enum, as strings
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public record Schema(
            String type,
            String format,
            List<String> required,
            Map<String, Schema> properties,
            Schema items,
            @JsonProperty("enum") List<String> values) {

        public Schema {
            required = copy(required);
            properties = properties == null ? Map.of() : java.util.Collections.unmodifiableMap(
                    new LinkedHashMap<>(properties));
            values = copy(values);
        }

        public static Schema of(String type) {
            return new Schema(type, null, null, null, null, null);
        }
    }

    /**
     * @param id unique in the model; names the generated test
     * @param role the role of every step that names none, or absent for the default
     * @param steps in order
     * @param cleanup run after the steps however they ended, for what the steps created
     * @param needs what a person has to settle before the first call, one line each, in addition to inputs and
     *        statuses; a generated test fails on each until it is removed. Absent when there is nothing
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Chain(String id, String source, String role, List<Step> steps, List<Step> cleanup,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> needs) {
        public Chain {
            steps = copy(steps);
            cleanup = copy(cleanup);
            needs = copy(needs);
        }

        /** A chain that asks for nothing beyond its inputs and statuses. */
        public Chain(String id, String source, String role, List<Step> steps, List<Step> cleanup) {
            this(id, source, role, steps, cleanup, null);
        }

        @JsonIgnore
        public List<Step> allSteps() {
            return java.util.stream.Stream.concat(steps.stream(), cleanup.stream()).toList();
        }

        /** Who {@code step} acts as: its own role, else the chain's, else {@code null} for the default one. */
        public String roleOf(Step step) {
            return step.role() == null ? role : step.role();
        }
    }

    /**
     * One call.
     *
     * @param id {@code <chain>.<n>}, or {@code <chain>.<step>} from a scenario draft; unique in the model, checks and
     *        inputs refer to it
     * @param operation an {@link Operation#id()}
     * @param bindings where each parameter's value comes from
     * @param body the {@link Input#name()} of the request body, or absent
     * @param captures values read from the response for later steps
     * @param role the role this call acts as, or absent for the chain's ({@link Chain#roleOf}). Only a person
     *        sets it: who may do what is never read from a document
     * @param needs what a person has to settle about this call, as {@link Chain#needs()}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(String id, String operation, List<Binding> bindings, String body, List<Capture> captures,
            String role, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> needs) {
        public Step {
            bindings = copy(bindings);
            captures = copy(captures);
            needs = copy(needs);
        }

        /** A step that asks for nothing beyond its inputs and statuses. */
        public Step(String id, String operation, List<Binding> bindings, String body, List<Capture> captures,
                String role) {
            this(id, operation, bindings, body, captures, role, null);
        }

        /** A step acting as its chain does. */
        public Step(String id, String operation, List<Binding> bindings, String body, List<Capture> captures) {
            this(id, operation, bindings, body, captures, null);
        }
    }

    /**
     * A parameter's value: exactly one of {@code capture} (an earlier step's
     * {@link Capture#name()}) or {@code input} (an {@link Input#name()}).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Binding(String in, String name, String capture, String input) {
    }

    /** @param pointer a JSON Pointer into the response body, {@code /id} */
    public record Capture(String name, String pointer) {
    }

    /**
     * A value no earlier step produced.
     *
     * @param kind {@code body} or {@code parameter}
     * @param target the parameter's name, absent for a body
     * @param placeholder a synthetic value shaped by the schema; {@code ${unique}} is a per-run suffix
     * @param needsReview a person must supply the real value: the document cannot say which object to use
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Input(String name, String step, String kind, String target, JsonNode placeholder,
            boolean needsReview) {
    }

    /**
     * What a step must answer.
     *
     * @param expectedStatuses empty until reviewed: a generated test fails on it until a person fills it in
     * @param documentedStatuses what the document lists, for the reviewer; never an expectation by itself
     * @param invariants response values that must equal a capture
     */
    public record Check(String step, List<Integer> expectedStatuses, List<String> documentedStatuses,
            List<Invariant> invariants) {
        public Check {
            expectedStatuses = copy(expectedStatuses);
            documentedStatuses = copy(documentedStatuses);
            invariants = copy(invariants);
        }

        @JsonIgnore
        public boolean reviewed() {
            return !expectedStatuses.isEmpty();
        }
    }

    /** @param pointer a JSON Pointer into the response body that must equal the capture {@code equalsCapture} */
    public record Invariant(String pointer, String equalsCapture) {
    }

    /**
     * A WireMock stub for one operation, answering what the document promises.
     *
     * @param body a synthetic body shaped by the response schema, or absent
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Mock(String operation, int status, String contentType, JsonNode body) {
    }

    /**
     * What a load run offers: a mix of chains, a capacity staircase and the service level each step is held to.
     * The plan and the level are starting points for a person to set, never measured values; k6 schedules and
     * measures, module-load reads each step.
     *
     * @param mix the chains an iteration runs, picked by weight; by default every chain that only reads
     * @param plan the staircase: offered rates, how long each holds, the ramp between them
     * @param serviceLevel what a step must keep to hold
     */
    public record Load(List<MixEntry> mix, Plan plan, ServiceLevel serviceLevel) {
        public Load {
            mix = copy(mix);
        }
    }

    /**
     * @param chain a {@link Chain#id()}
     * @param weight its share of the iterations, relative to the other entries
     */
    public record MixEntry(String chain, int weight) {
    }

    /**
     * @param rates offered arrival rates, iterations/s, strictly increasing
     * @param stepHoldSeconds how long each step holds its rate
     * @param rampSeconds how long the ramp to each step takes; it belongs to no step
     */
    public record Plan(List<Double> rates, int stepHoldSeconds, int rampSeconds) {
        public Plan {
            rates = copy(rates);
        }
    }

    /**
     * @param maxP95Millis a step holds only with an HTTP p95 at or below this
     * @param maxErrorRate ... and an HTTP error rate at or below this
     * @param minDelivered ... and at least this share of its offered iterations completed
     */
    public record ServiceLevel(double maxP95Millis, double maxErrorRate, double minDelivered) {
    }

    /**
     * @param status {@code ready} when every chain is, {@code blocked} when none can be emitted,
     *        {@code needs_review} otherwise
     */
    public record Review(String status, List<ReviewItem> items) {
        public static final String READY = "ready";
        public static final String NEEDS_REVIEW = "needs_review";
        public static final String BLOCKED = "blocked";

        public Review {
            items = copy(items);
        }
    }

    /**
     * @param chain a {@link Chain#id()}
     * @param status {@code ready}, {@code needs_review} or {@code blocked} (an emitter skips it)
     * @param needs what a person has to supply, one line each
     */
    public record ReviewItem(String chain, String status, List<String> needs) {
        public ReviewItem {
            needs = copy(needs);
        }
    }

    private static <T> List<T> copy(List<T> list) {
        return list == null ? List.of() : List.copyOf(list);
    }
}

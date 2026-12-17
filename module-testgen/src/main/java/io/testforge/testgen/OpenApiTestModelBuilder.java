package io.testforge.testgen;

import com.fasterxml.jackson.databind.node.TextNode;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.testforge.testgen.TestModel.Binding;
import io.testforge.testgen.TestModel.Body;
import io.testforge.testgen.TestModel.Capture;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Check;
import io.testforge.testgen.TestModel.Input;
import io.testforge.testgen.TestModel.Mock;
import io.testforge.testgen.TestModel.Response;
import io.testforge.testgen.TestModel.Schema;
import io.testforge.testgen.TestModel.Source;
import io.testforge.testgen.TestModel.Step;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Derives a {@link TestModel} from OpenAPI documents parsed by
 * {@code module-api-discovery}.
 *
 * <p>What it infers, and nothing more: a {@code POST} on a collection whose
 * created object carries an id becomes a chain — create, then every
 * {@code GET}/{@code PUT}/{@code PATCH} on the item with the captured id, and
 * its {@code DELETE} as cleanup. Every other operation becomes a chain of its
 * own. Expected statuses are left empty, and identifiers no step produces are
 * placeholders that need review: the document says what may happen, not what
 * must.
 */
public final class OpenApiTestModelBuilder {

    static final String GENERATOR = "testforge-testgen";
    private static final List<String> METHOD_ORDER =
            List.of("GET", "HEAD", "OPTIONS", "POST", "PUT", "PATCH", "DELETE", "TRACE");
    private static final List<String> ITEM_METHODS = List.of("GET", "PUT", "PATCH");
    private static final Set<String> CLIENT_HEADERS = Set.of("authorization", "content-type", "accept", "cookie");
    private static final int MAX_SCHEMA_DEPTH = 8;

    /** One parsed document. {@code location} is recorded in the provenance; never pass a URL with credentials. */
    public record SpecDocument(String id, String location, OpenAPI openApi) {
        public SpecDocument {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(openApi, "openApi");
        }
    }

    /** A model of one document; chains act as {@code role}, or as the default role when it is {@code null}. */
    public TestModel build(SpecDocument document, String role) {
        return build(List.of(document), role);
    }

    public TestModel build(List<SpecDocument> documents, String role) {
        List<Source> sources = new ArrayList<>();
        List<TestModel.Operation> operations = new ArrayList<>();
        List<Chain> chains = new ArrayList<>();
        List<Input> inputs = new ArrayList<>();
        List<Check> checks = new ArrayList<>();
        List<Mock> mocks = new ArrayList<>();
        Set<String> operationIds = new HashSet<>();
        Set<String> chainIds = new HashSet<>();
        for (SpecDocument document : documents) {
            sources.add(new Source("openapi", document.id(), document.location()));
            List<TestModel.Operation> own = operations(document, operationIds);
            operations.addAll(own);
            for (TestModel.Operation operation : own) {
                mocks.add(mock(operation));
            }
            new ChainBuilder(document.id(), own, role, chainIds, chains, inputs, checks).build();
        }
        TestModel model = new TestModel(
                TestModel.FORMAT_VERSION,
                new TestModel.Provenance(GENERATOR, sources),
                new TestModel.Api(operations),
                chains,
                role == null ? List.of() : List.of(role),
                inputs,
                checks,
                mocks,
                null,
                load(chains, operations));
        return model.reassessed();
    }

    /** Starting points a person sets before load runs: a staircase from 5 to 40 iterations/s, 20 s a step. */
    static final List<Double> LOAD_RATES = List.of(5.0, 10.0, 20.0, 40.0);
    static final TestModel.ServiceLevel LOAD_SERVICE_LEVEL = new TestModel.ServiceLevel(500, 0.01, 0.95);

    /**
     * The default load mix is every chain that only reads (each step and cleanup a {@code GET} or {@code HEAD}),
     * one share each: writing under load is a business decision, so a person adds such a chain on purpose.
     */
    private static TestModel.Load load(List<Chain> chains, List<TestModel.Operation> operations) {
        Map<String, String> methods = new HashMap<>();
        operations.forEach(operation -> methods.put(operation.id(), operation.method()));
        List<TestModel.MixEntry> mix = new ArrayList<>();
        for (Chain chain : chains) {
            boolean reads = !chain.steps().isEmpty() && chain.allSteps().stream()
                    .map(step -> methods.get(step.operation()))
                    .allMatch(method -> "GET".equals(method) || "HEAD".equals(method));
            if (reads) {
                mix.add(new TestModel.MixEntry(chain.id(), 1));
            }
        }
        return new TestModel.Load(mix, new TestModel.Plan(LOAD_RATES, 20, 5), LOAD_SERVICE_LEVEL);
    }

    // ---------------------------------------------------------------- operations

    private List<TestModel.Operation> operations(SpecDocument document, Set<String> taken) {
        List<TestModel.Operation> result = new ArrayList<>();
        if (document.openApi().getPaths() == null) {
            return result;
        }
        List<String> paths = new ArrayList<>(document.openApi().getPaths().keySet());
        Collections.sort(paths);
        for (String path : paths) {
            PathItem item = document.openApi().getPaths().get(path);
            if (item == null) {
                continue;
            }
            List<Map.Entry<PathItem.HttpMethod, Operation>> methods = new ArrayList<>(item.readOperationsMap()
                    .entrySet());
            methods.sort(Comparator.comparingInt(entry -> METHOD_ORDER.indexOf(entry.getKey().name())));
            for (Map.Entry<PathItem.HttpMethod, Operation> entry : methods) {
                String method = entry.getKey().name().toUpperCase(Locale.ROOT);
                Operation operation = entry.getValue();
                String operationId = operation.getOperationId() == null || operation.getOperationId().isBlank()
                        ? fallbackId(method, path) : operation.getOperationId();
                result.add(new TestModel.Operation(
                        unique(document.id() + "." + operationId, taken),
                        document.id(),
                        method,
                        path,
                        operationId,
                        parameters(item.getParameters(), operation.getParameters()),
                        body(operation),
                        responses(operation),
                        Boolean.TRUE.equals(operation.getDeprecated())));
            }
        }
        return result;
    }

    private static String fallbackId(String method, String path) {
        StringBuilder id = new StringBuilder(method.toLowerCase(Locale.ROOT));
        for (String word : path.split("[^A-Za-z0-9]+")) {
            if (!word.isEmpty()) {
                id.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return id.toString();
    }

    private static List<TestModel.Parameter> parameters(List<Parameter> shared, List<Parameter> own) {
        Map<String, TestModel.Parameter> byKey = new LinkedHashMap<>();
        for (List<Parameter> list : Arrays.asList(shared, own)) {
            if (list == null) {
                continue;
            }
            for (Parameter parameter : list) {
                if (parameter == null || parameter.getName() == null || parameter.getIn() == null) {
                    continue;
                }
                byKey.put(parameter.getIn() + ":" + parameter.getName(), new TestModel.Parameter(
                        parameter.getName(),
                        parameter.getIn(),
                        "path".equals(parameter.getIn()) || Boolean.TRUE.equals(parameter.getRequired()),
                        schema(parameter.getSchema(), new IdentityHashMap<>(), 0)));
            }
        }
        return new ArrayList<>(byKey.values());
    }

    private static Body body(Operation operation) {
        if (operation.getRequestBody() == null) {
            return null;
        }
        Map.Entry<String, MediaType> media = media(operation.getRequestBody().getContent());
        return new Body(
                Boolean.TRUE.equals(operation.getRequestBody().getRequired()),
                media == null ? null : media.getKey(),
                media == null || media.getValue() == null ? null
                        : schema(media.getValue().getSchema(), new IdentityHashMap<>(), 0));
    }

    private static List<Response> responses(Operation operation) {
        List<Response> result = new ArrayList<>();
        if (operation.getResponses() == null) {
            return result;
        }
        List<String> statuses = new ArrayList<>(operation.getResponses().keySet());
        Collections.sort(statuses);
        for (String status : statuses) {
            ApiResponse response = operation.getResponses().get(status);
            Map.Entry<String, MediaType> media = response == null ? null : media(response.getContent());
            result.add(new Response(
                    status,
                    media == null ? null : media.getKey(),
                    media == null || media.getValue() == null ? null
                            : schema(media.getValue().getSchema(), new IdentityHashMap<>(), 0)));
        }
        return result;
    }

    /** The JSON entry when there is one, otherwise the first. */
    private static Map.Entry<String, MediaType> media(Content content) {
        if (content == null || content.isEmpty()) {
            return null;
        }
        return content.entrySet().stream()
                .filter(entry -> TestModelReview.json(entry.getKey()))
                .findFirst()
                .orElse(content.entrySet().iterator().next());
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema schema(io.swagger.v3.oas.models.media.Schema schema,
            IdentityHashMap<Object, Boolean> stack, int depth) {
        if (schema == null || depth > MAX_SCHEMA_DEPTH || stack.containsKey(schema)) {
            return null;
        }
        stack.put(schema, true);
        try {
            String type = schema.getType();
            if (type == null && schema.getTypes() != null) {
                type = ((Set<String>) schema.getTypes()).stream().filter(t -> !"null".equals(t)).sorted()
                        .findFirst().orElse(null);
            }
            List<String> required = new ArrayList<>(schema.getRequired() == null ? List.of() : schema.getRequired());
            Map<String, Schema> properties = new LinkedHashMap<>();
            if (schema.getAllOf() != null) {
                for (Object part : schema.getAllOf()) {
                    Schema merged = schema((io.swagger.v3.oas.models.media.Schema) part, stack, depth + 1);
                    if (merged != null) {
                        properties.putAll(merged.properties());
                        merged.required().stream().filter(name -> !required.contains(name)).forEach(required::add);
                        if (type == null) {
                            type = merged.type();
                        }
                    }
                }
            }
            if (schema.getProperties() != null) {
                for (Map.Entry<String, io.swagger.v3.oas.models.media.Schema> property :
                        ((Map<String, io.swagger.v3.oas.models.media.Schema>) schema.getProperties()).entrySet()) {
                    Schema value = schema(property.getValue(), stack, depth + 1);
                    properties.put(property.getKey(), value == null ? new Schema(null, null, null, null, null, null)
                            : value);
                }
            }
            if (type == null && !properties.isEmpty()) {
                type = "object";
            }
            Schema items = schema.getItems() == null ? null : schema(schema.getItems(), stack, depth + 1);
            List<String> values = schema.getEnum() == null ? List.of()
                    : ((List<Object>) schema.getEnum()).stream().filter(Objects::nonNull).map(String::valueOf).toList();
            return new Schema(type, schema.getFormat(), required, properties, items, values);
        } finally {
            stack.remove(schema);
        }
    }

    private static Mock mock(TestModel.Operation operation) {
        Response chosen = operation.responses().stream()
                .filter(response -> response.status().matches("2\\d\\d"))
                .findFirst()
                .or(() -> operation.responses().stream()
                        .filter(response -> response.status().equalsIgnoreCase("2XX")
                                || response.status().equals("default"))
                        .findFirst())
                .or(() -> operation.responses().stream().filter(r -> r.status().matches("\\d{3}")).findFirst())
                .orElse(null);
        if (chosen == null) {
            return new Mock(operation.id(), 200, null, null);
        }
        int status = chosen.status().matches("\\d{3}") ? Integer.parseInt(chosen.status()) : 200;
        boolean bodyless = status == 204 || status == 304 || chosen.schema() == null;
        return new Mock(operation.id(), status, bodyless ? null : chosen.contentType(),
                bodyless ? null : SampleValues.response(null, chosen.schema()));
    }

    static String unique(String id, Set<String> taken) {
        String candidate = id;
        for (int n = 2; !taken.add(candidate); n++) {
            candidate = id + "-" + n;
        }
        return candidate;
    }

    // ---------------------------------------------------------------- chains

    /** Chains of one document. */
    private static final class ChainBuilder {

        private final String source;
        private final List<TestModel.Operation> operations;
        private final String role;
        private final Set<String> chainIds;
        private final List<Chain> chains;
        private final List<Input> inputs;
        private final List<Check> checks;

        ChainBuilder(String source, List<TestModel.Operation> operations, String role, Set<String> chainIds,
                List<Chain> chains, List<Input> inputs, List<Check> checks) {
            this.source = source;
            this.operations = operations;
            this.role = role;
            this.chainIds = chainIds;
            this.chains = chains;
            this.inputs = inputs;
            this.checks = checks;
        }

        void build() {
            Set<String> chained = new LinkedHashSet<>();
            for (TestModel.Operation create : operations) {
                if (!create.method().equals("POST") || create.path().endsWith("}") || chained.contains(create.id())) {
                    continue;
                }
                Optional<Lifecycle> lifecycle = lifecycle(create, chained);
                if (lifecycle.isEmpty()) {
                    continue;
                }
                Lifecycle found = lifecycle.get();
                emit(unique(source + "." + resource(create.path()) + "-lifecycle", chainIds), found.steps(),
                        found.cleanup(), found.parameter(), found.pointer());
                found.steps().forEach(operation -> chained.add(operation.id()));
                found.cleanup().forEach(operation -> chained.add(operation.id()));
            }
            for (TestModel.Operation operation : operations) {
                if (!chained.contains(operation.id())) {
                    emit(unique(source + "." + operation.operationId(), chainIds), List.of(operation), List.of(),
                            null, null);
                }
            }
        }

        private record Lifecycle(List<TestModel.Operation> steps, List<TestModel.Operation> cleanup,
                String parameter, String pointer) {
        }

        private Optional<Lifecycle> lifecycle(TestModel.Operation create, Set<String> chained) {
            List<TestModel.Operation> item = new ArrayList<>();
            List<TestModel.Operation> cleanup = new ArrayList<>();
            String parameter = null;
            for (TestModel.Operation operation : operations) {
                String rest = operation.path().startsWith(create.path() + "/")
                        ? operation.path().substring(create.path().length() + 1) : null;
                if (rest == null || !rest.matches("\\{[^}/]+}") || chained.contains(operation.id())) {
                    continue;
                }
                String name = rest.substring(1, rest.length() - 1);
                if (parameter != null && !parameter.equals(name)) {
                    continue;
                }
                if (ITEM_METHODS.contains(operation.method())) {
                    item.add(operation);
                    parameter = name;
                } else if (operation.method().equals("DELETE")) {
                    cleanup.add(operation);
                    parameter = name;
                }
            }
            if (parameter == null) {
                return Optional.empty();
            }
            Schema created = create.responses().stream()
                    .filter(response -> response.status().startsWith("2") && response.schema() != null)
                    .map(Response::schema)
                    .findFirst()
                    .orElse(null);
            if (created == null) {
                return Optional.empty();
            }
            String pointer = created.properties().containsKey(parameter) ? "/" + escape(parameter)
                    : created.properties().containsKey("id") ? "/id" : null;
            if (pointer == null) {
                return Optional.empty();
            }
            List<TestModel.Operation> steps = new ArrayList<>();
            steps.add(create);
            item.sort(Comparator.comparingInt(operation -> ITEM_METHODS.indexOf(operation.method())));
            steps.addAll(item);
            return Optional.of(new Lifecycle(steps, cleanup, parameter, pointer));
        }

        private void emit(String chainId, List<TestModel.Operation> stepOperations,
                List<TestModel.Operation> cleanupOperations, String captured, String pointer) {
            Map<String, String> parameterInputs = new LinkedHashMap<>();
            List<Step> steps = new ArrayList<>();
            List<Step> cleanup = new ArrayList<>();
            int index = 0;
            for (TestModel.Operation operation : stepOperations) {
                boolean first = index == 0;
                steps.add(step(chainId, index++, operation, captured, !first, parameterInputs,
                        first && captured != null ? List.of(new Capture(captured, pointer)) : List.of()));
            }
            for (TestModel.Operation operation : cleanupOperations) {
                cleanup.add(step(chainId, index++, operation, captured, true, parameterInputs, List.of()));
            }
            chains.add(new Chain(chainId, source, role, steps, cleanup));
        }

        private Step step(String chainId, int index, TestModel.Operation operation, String captured,
                boolean bindCapture, Map<String, String> parameterInputs, List<Capture> captures) {
            String stepId = chainId + "." + index;
            List<Binding> bindings = new ArrayList<>();
            for (TestModel.Parameter parameter : operation.parameters()) {
                if (!parameter.required() || "cookie".equals(parameter.in())
                        || ("header".equals(parameter.in())
                        && CLIENT_HEADERS.contains(parameter.name().toLowerCase(Locale.ROOT)))) {
                    continue;
                }
                if (bindCapture && "path".equals(parameter.in()) && parameter.name().equals(captured)) {
                    bindings.add(new Binding("path", parameter.name(), captured, null));
                    continue;
                }
                String key = parameter.in() + ":" + parameter.name();
                String input = parameterInputs.get(key);
                if (input == null) {
                    input = chainId + "." + parameter.in() + "." + parameter.name();
                    parameterInputs.put(key, input);
                    // a path parameter names an object; which one, only a person can say
                    boolean path = "path".equals(parameter.in());
                    inputs.add(new Input(input, stepId, "parameter", parameter.name(),
                            path ? TextNode.valueOf("review-" + parameter.name())
                                    : SampleValues.request(parameter.name(), parameter.schema()),
                            path));
                }
                bindings.add(new Binding(parameter.in(), parameter.name(), null, input));
            }
            String body = null;
            if (operation.requestBody() != null) {
                body = stepId + ".body";
                inputs.add(new Input(body, stepId, "body", null,
                        SampleValues.request(null, operation.requestBody().schema()), false));
            }
            checks.add(new Check(stepId, List.of(), operation.responses().stream().map(Response::status).toList(),
                    List.of()));
            return new Step(stepId, operation.id(), bindings, body, captures);
        }

        private static String resource(String path) {
            String[] segments = path.split("/");
            for (int i = segments.length - 1; i >= 0; i--) {
                if (!segments[i].isBlank() && !segments[i].startsWith("{")) {
                    return segments[i].replaceAll("[^A-Za-z0-9_-]+", "-");
                }
            }
            return "root";
        }

        /** JSON Pointer escaping (RFC 6901). */
        private static String escape(String name) {
            return name.replace("~", "~0").replace("/", "~1");
        }
    }
}

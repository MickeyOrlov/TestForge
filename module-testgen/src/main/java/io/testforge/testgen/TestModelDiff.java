package io.testforge.testgen;

import io.testforge.api.discovery.ApiChange;
import io.testforge.api.discovery.ApiChange.Impact;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Parameter;
import io.testforge.testgen.TestModel.Response;
import io.testforge.testgen.TestModel.Schema;
import io.testforge.testgen.TestModel.Step;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What changed for tests between two models — the language-neutral
 * counterpart of {@code module-api-codegen}'s {@code surface.json} comparison.
 *
 * <p>A test built on the old model calls operations, sends parameters and
 * bodies, expects statuses and reads response fields. A change that makes one
 * of those fail is {@code BREAKING}; one that keeps it passing but may now
 * test the wrong thing is {@code RISKY}; anything a test of the old model does
 * not touch is {@code SAFE}.
 */
public final class TestModelDiff {

    private TestModelDiff() {
    }

    /** Changes from {@code before} to {@code after}, worst first. */
    public static List<ApiChange> between(TestModel before, TestModel after) {
        List<ApiChange> changes = new ArrayList<>();
        Map<String, Operation> old = byCall(before);
        Map<String, Operation> now = byCall(after);
        for (Map.Entry<String, Operation> entry : old.entrySet()) {
            Operation next = now.get(entry.getKey());
            if (next == null) {
                changes.add(new ApiChange(entry.getKey(), Impact.BREAKING,
                        "operation removed: tests that call it fail"));
            } else {
                compare(entry.getKey(), entry.getValue(), next, changes);
            }
        }
        for (String key : now.keySet()) {
            if (!old.containsKey(key)) {
                changes.add(new ApiChange(key, Impact.SAFE, "operation added: no test calls it yet"));
            }
        }
        roles(before, after, changes);
        changes.sort(Comparator.comparing(ApiChange::impact).thenComparing(ApiChange::location));
        return List.copyOf(changes);
    }

    /**
     * Who a call acts as: the same step of the same chain, calling the same operation. Tests already written
     * keep acting as the old role, so they pass and may test the wrong right. A chain's own role is one item,
     * not one for each step that follows it; naming a step's role without changing it is none.
     */
    private static void roles(TestModel before, TestModel after, List<ApiChange> changes) {
        for (Chain old : before.chains()) {
            Chain now = after.chain(old.id()).orElse(null);
            if (now == null) {
                continue;
            }
            if (!Objects.equals(old.role(), now.role())) {
                changes.add(role("chain " + old.id(), old.role(), now.role()));
            }
            Map<String, Step> steps = new LinkedHashMap<>();
            now.allSteps().forEach(step -> steps.put(step.id(), step));
            for (Step step : old.allSteps()) {
                Step next = steps.get(step.id());
                if (next == null || !Objects.equals(step.operation(), next.operation())
                        || step.role() == null && next.role() == null
                        || Objects.equals(old.roleOf(step), now.roleOf(next))) {
                    continue;
                }
                String call = before.operation(step.operation()).map(Operation::call).orElse(step.operation());
                changes.add(role("step " + step.id() + " " + call, old.roleOf(step), now.roleOf(next)));
            }
        }
    }

    private static ApiChange role(String at, String before, String after) {
        return new ApiChange(at, Impact.RISKY, "role changed " + (before == null ? "(default)" : before) + " -> "
                + (after == null ? "(default)" : after) + ": tests written before it still act as the old one");
    }

    public static List<ApiChange> breaking(List<ApiChange> changes) {
        return changes.stream().filter(change -> change.impact() == Impact.BREAKING).toList();
    }

    private static Map<String, Operation> byCall(TestModel model) {
        Map<String, Operation> result = new LinkedHashMap<>();
        if (model.api() != null) {
            for (Operation operation : model.api().operations()) {
                result.put(operation.source() + " " + operation.call(), operation);
            }
        }
        return result;
    }

    private static void compare(String at, Operation before, Operation after, List<ApiChange> changes) {
        for (Parameter old : before.parameters()) {
            Parameter now = after.parameter(old.in(), old.name()).orElse(null);
            String where = at + " " + old.in() + " parameter " + old.name();
            if (now == null) {
                changes.add(new ApiChange(where, Impact.RISKY,
                        "parameter removed: tests still send it, and the server may now ignore it"));
                continue;
            }
            if (!old.required() && now.required()) {
                changes.add(new ApiChange(where, Impact.BREAKING,
                        "parameter became required: tests that leave it out are refused"));
            }
            schema(where, old.schema(), now.schema(), Direction.REQUEST, changes);
        }
        for (Parameter now : after.parameters()) {
            if (now.required() && before.parameter(now.in(), now.name()).isEmpty()) {
                changes.add(new ApiChange(at + " " + now.in() + " parameter " + now.name(), Impact.BREAKING,
                        "required parameter added: tests that do not send it are refused"));
            }
        }
        if (before.requestBody() == null && after.requestBody() != null && after.requestBody().required()) {
            changes.add(new ApiChange(at + " request body", Impact.BREAKING,
                    "a required request body was added: tests send none"));
        } else if (before.requestBody() != null && after.requestBody() == null) {
            changes.add(new ApiChange(at + " request body", Impact.RISKY,
                    "the request body is no longer described: tests still send it"));
        } else if (before.requestBody() != null && after.requestBody() != null) {
            if (!Objects.equals(before.requestBody().contentType(), after.requestBody().contentType())) {
                changes.add(new ApiChange(at + " request body", Impact.BREAKING, "content type changed "
                        + before.requestBody().contentType() + " -> " + after.requestBody().contentType()));
            }
            schema(at + " request body", before.requestBody().schema(), after.requestBody().schema(),
                    Direction.REQUEST, changes);
        }
        Map<String, Response> oldResponses = responses(before);
        Map<String, Response> newResponses = responses(after);
        for (Map.Entry<String, Response> entry : oldResponses.entrySet()) {
            Response now = newResponses.get(entry.getKey());
            String where = at + " response " + entry.getKey();
            if (now == null) {
                changes.add(new ApiChange(where, Impact.BREAKING,
                        "status no longer documented: checks that expect it test what is no longer promised"));
            } else {
                schema(where, entry.getValue().schema(), now.schema(), Direction.RESPONSE, changes);
            }
        }
        for (String status : newResponses.keySet()) {
            if (!oldResponses.containsKey(status)) {
                changes.add(new ApiChange(at + " response " + status, Impact.RISKY,
                        "status added: checks written before it do not expect it"));
            }
        }
        if (!before.deprecated() && after.deprecated()) {
            changes.add(new ApiChange(at, Impact.RISKY, "operation deprecated: tests rely on what is going away"));
        }
    }

    private static Map<String, Response> responses(Operation operation) {
        Map<String, Response> result = new LinkedHashMap<>();
        operation.responses().forEach(response -> result.put(response.status(), response));
        return result;
    }

    /** Tests write request values and read response values; a change matters in a different way to each. */
    private enum Direction { REQUEST, RESPONSE }

    private static void schema(String where, Schema before, Schema after, Direction direction,
            List<ApiChange> changes) {
        if (before == null || after == null) {
            if (before != null || after != null) {
                changes.add(new ApiChange(where, Impact.UNKNOWN, "the schema is " + (before == null
                        ? "now described" : "no longer described")));
            }
            return;
        }
        if (before.type() != null && after.type() != null && !before.type().equals(after.type())) {
            changes.add(new ApiChange(where, Impact.BREAKING, "type changed " + before.type() + " -> "
                    + after.type()));
            return;
        }
        if (!before.values().isEmpty() && !after.values().containsAll(before.values())) {
            changes.add(new ApiChange(where, direction == Direction.REQUEST ? Impact.BREAKING : Impact.RISKY,
                    "enum values removed: " + before.values().stream().filter(v -> !after.values().contains(v))
                            .toList()));
        }
        for (Map.Entry<String, Schema> property : before.properties().entrySet()) {
            Schema now = after.properties().get(property.getKey());
            String at = where + " ." + property.getKey();
            if (now == null) {
                changes.add(direction == Direction.REQUEST
                        ? new ApiChange(at, Impact.RISKY, "property removed: tests still send it")
                        : new ApiChange(at, Impact.BREAKING,
                                "property removed: captures and invariants that read it fail"));
                continue;
            }
            schema(at, property.getValue(), now, direction, changes);
        }
        for (Map.Entry<String, Schema> property : after.properties().entrySet()) {
            if (before.properties().containsKey(property.getKey())) {
                continue;
            }
            boolean required = after.required().contains(property.getKey());
            if (direction == Direction.REQUEST && required) {
                changes.add(new ApiChange(where + " ." + property.getKey(), Impact.BREAKING,
                        "required property added: bodies written by tests lack it"));
            } else {
                changes.add(new ApiChange(where + " ." + property.getKey(), Impact.SAFE, "property added"));
            }
        }
        if (direction == Direction.REQUEST) {
            for (String name : after.required()) {
                if (!before.required().contains(name) && before.properties().containsKey(name)) {
                    changes.add(new ApiChange(where + " ." + name, Impact.BREAKING,
                            "property became required: bodies that leave it out are refused"));
                }
            }
        }
        if (before.items() != null || after.items() != null) {
            schema(where + "[]", before.items(), after.items(), direction, changes);
        }
    }
}

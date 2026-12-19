package io.testforge.testgen;

import io.testforge.api.discovery.ApiChange;
import io.testforge.api.discovery.ApiChange.Impact;
import io.testforge.testgen.TestModel.Chain;
import io.testforge.testgen.TestModel.Load;
import io.testforge.testgen.TestModel.Operation;
import io.testforge.testgen.TestModel.Parameter;
import io.testforge.testgen.TestModel.Plan;
import io.testforge.testgen.TestModel.Response;
import io.testforge.testgen.TestModel.Schema;
import io.testforge.testgen.TestModel.ServiceLevel;
import io.testforge.testgen.TestModel.Step;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * What changed for tests between two models — the language-neutral
 * counterpart of {@code module-api-codegen}'s {@code surface.json} comparison.
 *
 * <p>A test built on the old model calls operations, sends parameters and
 * bodies, expects statuses and reads response fields. A change that makes one
 * of those fail is {@code BREAKING}; one that keeps it passing but may now
 * test the wrong thing is {@code RISKY}; anything a test of the old model does
 * not touch is {@code SAFE}.
 *
 * <p>{@code load.ts} and {@code load-settings.yml} are written once too, so no change of the {@code load} section
 * reaches them: the run goes on as before, against a plan or a level nobody asks for any more. That is
 * {@code RISKY}, never {@code BREAKING}. A looser level or a lighter plan is as risky as a stricter one: with it, a
 * run that was red turns green though the system is the same.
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
        load(before, after, changes);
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

    // ---------------------------------------------------------------- load

    private static final String OLD_PASSES =
            ": settings already written keep the old one, and pass what is no longer enough";
    private static final String RED_TURNS_GREEN =
            ": settings already written keep the old one, and a red run can turn green under the new one";

    private static void load(TestModel before, TestModel after, List<ApiChange> changes) {
        Load old = before.load();
        Load now = after.load();
        if (old == null || now == null) {
            if (now != null) {
                changes.add(new ApiChange("load", Impact.SAFE,
                        "section added: no script was written from a model without one"));
            } else if (old != null) {
                risky("load", "section removed: a script already written still runs, with no plan here to hold it to",
                        changes);
            }
            return;
        }
        mix(before, after, changes);
        if (described("load plan", old.plan(), now.plan(), changes)) {
            plan(old.plan(), now.plan(), changes);
        }
        if (described("load serviceLevel", old.serviceLevel(), now.serviceLevel(), changes)) {
            ServiceLevel was = old.serviceLevel();
            ServiceLevel is = now.serviceLevel();
            level("maxP95Millis", was.maxP95Millis(), is.maxP95Millis(), is.maxP95Millis() > was.maxP95Millis(),
                    changes);
            level("maxErrorRate", was.maxErrorRate(), is.maxErrorRate(), is.maxErrorRate() > was.maxErrorRate(),
                    changes);
            level("minDelivered", was.minDelivered(), is.minDelivered(), is.minDelivered() < was.minDelivered(),
                    changes);
        }
    }

    /** Weights are relative: a chain's share is compared among the chains both mixes have. */
    private static void mix(TestModel before, TestModel after, List<ApiChange> changes) {
        Map<String, Integer> old = weights(before.load());
        Map<String, Integer> now = weights(after.load());
        long oldTotal = 0;
        long nowTotal = 0;
        for (String chain : old.keySet()) {
            if (now.containsKey(chain)) {
                oldTotal += old.get(chain);
                nowTotal += now.get(chain);
            }
        }
        for (Map.Entry<String, Integer> entry : old.entrySet()) {
            String chain = entry.getKey();
            String at = "load mix " + chain;
            Integer weight = now.get(chain);
            if (weight == null) {
                risky(at, "removed from the mix: a script already written still sends it", changes);
                continue;
            }
            if (entry.getValue() * nowTotal != weight * oldTotal) {
                risky(at, "share changed " + entry.getValue() + " of " + oldTotal + " -> " + weight + " of " + nowTotal
                        + ": a script already written keeps the old share, so its capacity is that of another mix",
                        changes);
            }
            String oldCalls = calls(before, chain);
            String nowCalls = calls(after, chain);
            if (!oldCalls.equals(nowCalls)) {
                risky(at, "calls changed " + oldCalls + " -> " + nowCalls
                        + ": a script already written sends the old ones", changes);
            }
        }
        long total = now.values().stream().mapToLong(Integer::longValue).sum();
        now.forEach((chain, weight) -> {
            if (!old.containsKey(chain)) {
                changes.add(new ApiChange("load mix " + chain, Impact.SAFE, "added to the mix with " + weight + " of "
                        + total + ": no script already written sends it"));
            }
        });
    }

    /** What the emitter runs: the first entry of each chain with a weight of at least 1. */
    private static Map<String, Integer> weights(Load load) {
        Map<String, Integer> result = new LinkedHashMap<>();
        load.mix().stream().filter(entry -> entry.weight() > 0)
                .forEach(entry -> result.putIfAbsent(entry.chain(), entry.weight()));
        return result;
    }

    private static String calls(TestModel model, String chain) {
        return model.chain(chain).map(found -> found.allSteps().stream()
                .map(step -> model.operation(step.operation()).map(Operation::call).orElse(step.operation()))
                .collect(Collectors.joining(", "))).orElse("none");
    }

    private static void plan(Plan old, Plan now, List<ApiChange> changes) {
        if (!old.rates().equals(now.rates())) {
            int peak = Double.compare(peak(now), peak(old));
            risky("load plan rates", (peak < 0 ? "lighter " : peak > 0 ? "heavier " : "other steps to the same peak ")
                    + rates(old) + " -> " + rates(now) + " iterations/s" + (peak < 0 ? RED_TURNS_GREEN
                    : peak > 0 ? OLD_PASSES
                    : ": settings already written keep the old ones, and the two runs' steps do not compare"), changes);
        }
        if (old.stepHoldSeconds() != now.stepHoldSeconds()) {
            boolean lighter = now.stepHoldSeconds() < old.stepHoldSeconds();
            risky("load plan stepHoldSeconds", (lighter ? "lighter " : "heavier ") + old.stepHoldSeconds() + " -> "
                    + now.stepHoldSeconds() + (lighter ? RED_TURNS_GREEN : OLD_PASSES), changes);
        }
        if (old.rampSeconds() != now.rampSeconds()) {
            risky("load plan rampSeconds", "changed " + old.rampSeconds() + " -> " + now.rampSeconds()
                    + ": a script already written ramps as before", changes);
        }
    }

    private static void level(String name, double old, double now, boolean looser, List<ApiChange> changes) {
        if (old != now) {
            risky("load serviceLevel " + name, (looser ? "looser " : "stricter ") + K6TargetCheck.rate(old) + " -> "
                    + K6TargetCheck.rate(now) + (looser ? RED_TURNS_GREEN : OLD_PASSES), changes);
        }
    }

    /** Whether both models describe a part; a model edited by hand may lack one. */
    private static boolean described(String at, Object old, Object now, List<ApiChange> changes) {
        if (old != null && now != null) {
            return true;
        }
        if (old != null) {
            risky(at, "no longer described: settings already written keep the old one", changes);
        } else if (now != null) {
            risky(at, "now described: settings already written may hold another one", changes);
        }
        return false;
    }

    private static double peak(Plan plan) {
        return plan.rates().stream().mapToDouble(Double::doubleValue).max().orElse(0);
    }

    private static String rates(Plan plan) {
        return plan.rates().stream().map(K6TargetCheck::rate).collect(Collectors.joining(","));
    }

    private static void risky(String at, String detail, List<ApiChange> changes) {
        changes.add(new ApiChange(at, Impact.RISKY, detail));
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

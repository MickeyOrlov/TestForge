package io.testforge.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads a staircase from the native summary: one sub-metric per step, e.g. {@code
 * http_req_duration{scenario:checkout,step:50}}, which the script exports through no-op thresholds (k6
 * keeps only sub-metrics a threshold names). Values are k6's own; only the delivered rate is a division
 * of k6's count by the configured hold. The steps read must be exactly the planned ones, for the staircase
 * and for each bystander scenario. Nothing but numbers leaves this class, and its messages name only
 * configuration, never a summary value.
 */
final class K6Steps {
    private static final List<String> METRICS = List.of("iterations", "http_reqs", "http_req_duration", "http_req_failed");
    /** Read from http_reqs, a step that completed this much more than offered makes several requests an iteration. */
    private static final double MAX_REQUEST_SHARE = 1.2;

    private K6Steps() {
    }

    /** A per-step sub-metric: its metric name, its scenario (null without one) and the step's offered rate. */
    private record Key(String metric, String scenario, double rate) {
    }

    private static Key key(String key, CapacityProperties capacity) {
        int brace = key.indexOf('{');
        if (brace < 0 || !key.endsWith("}") || !METRICS.contains(key.substring(0, brace))) {
            return null;
        }
        Map<String, String> tags = tags(key.substring(brace + 1, key.length() - 1));
        Double rate = rate(tags.get(capacity.stepTag()));
        String scenario = tags.get("scenario");
        int expected = capacity.scenario() == null ? 1 : 2;
        if (rate == null || tags.size() != expected || capacity.scenario() != null
                && !capacity.scenario().equals(scenario) && !capacity.bystanders().contains(scenario)) {
            return null;
        }
        return new Key(key.substring(0, brace), scenario, rate);
    }

    /** The step's offered rate when {@code key} is a per-step sub-metric of this staircase or a bystander. */
    static Double stepOf(String key, CapacityProperties capacity) {
        Key parsed = key(key, capacity);
        return parsed == null ? null : parsed.rate();
    }

    static LoadReport.Capacity read(JsonNode metrics, CapacityProperties capacity) {
        Map<Double, Map<String, JsonNode>> steps = new TreeMap<>();
        Map<String, Map<Double, Map<String, JsonNode>>> beside = new LinkedHashMap<>();
        for (var entry : metrics.properties()) {
            Key parsed = key(entry.getKey(), capacity);
            if (parsed == null) {
                continue;
            }
            Map<Double, Map<String, JsonNode>> target = parsed.scenario() == null
                    || parsed.scenario().equals(capacity.scenario())
                    ? steps : beside.computeIfAbsent(parsed.scenario(), s -> new TreeMap<>());
            target.computeIfAbsent(parsed.rate(), r -> new LinkedHashMap<>()).put(parsed.metric(), entry.getValue());
        }
        if (steps.isEmpty()) {
            throw new LoadException("No staircase step in the k6 summary: tag samples with "
                    + capacity.stepTag() + ":<rate> and export the per-step sub-metrics with thresholds");
        }
        for (Double planned : capacity.rates()) {
            if (!steps.containsKey(planned)) {
                throw new LoadException("The planned step " + CapacityProperties.plain(planned) + "/s is not in the "
                        + "k6 summary: the script must run every rate of forge.load.capacity.rates (it receives them "
                        + "as " + CapacityProperties.RATES_VARIABLE + ") and export each step with thresholds");
            }
        }
        if (steps.size() != capacity.rates().size()) {
            throw new LoadException("The k6 summary has a step that forge.load.capacity.rates does not plan; "
                    + "read the rates from " + CapacityProperties.RATES_VARIABLE + " instead of the script's own list");
        }
        for (String bystander : capacity.bystanders()) {
            Map<Double, Map<String, JsonNode>> seen = beside.getOrDefault(bystander, Map.of());
            boolean complete = seen.size() == capacity.rates().size() && capacity.rates().stream().allMatch(rate ->
                    seen.containsKey(rate) && seen.get(rate).containsKey("http_req_duration")
                            && seen.get(rate).containsKey("http_req_failed"));
            if (!complete) {
                throw new LoadException("The bystander scenario " + bystander + " must export http_req_duration and "
                        + "http_req_failed{scenario:" + bystander + "," + capacity.stepTag() + ":<rate>} for exactly "
                        + "the planned steps");
            }
        }
        String from = from(steps);
        double hold = capacity.stepHold().toMillis() / 1000.0;
        List<LoadReport.Step> rows = new ArrayList<>();
        Double sustained = null;
        Double breaking = null;
        Double peak = null;
        Double peakRate = null;
        for (var step : steps.entrySet()) {
            List<LoadReport.Bystander> others = new ArrayList<>();
            for (String bystander : capacity.bystanders()) {
                others.add(bystander(bystander, beside.get(bystander).get(step.getKey()), capacity));
            }
            LoadReport.Step row = step(step.getKey(), step.getValue(), from, hold, capacity, List.copyOf(others));
            rows.add(row);
            if (breaking == null && row.held()) {
                sustained = row.offeredRate();
            } else if (breaking == null) {
                breaking = row.offeredRate();
            }
            if (row.okRequestsPerSecond() != null && (peak == null || row.okRequestsPerSecond() > peak)) {
                peak = row.okRequestsPerSecond();
                peakRate = row.offeredRate();
            }
        }
        Boolean met = capacity.requiredRate() == null ? null
                : sustained != null && sustained >= capacity.requiredRate();
        return new LoadReport.Capacity(capacity.scenario(), hold, capacity.maxP95Millis(), capacity.maxErrorRate(),
                capacity.minDelivered(), from, List.copyOf(rows), sustained, breaking, capacity.requiredRate(), met,
                peak, peakRate, capacity.bystanders());
    }

    /**
     * Delivery is counted from per-step iterations; a script that exports none (one request per iteration,
     * as many existing staircases are written) is counted from its per-step requests instead, and says so.
     */
    private static String from(Map<Double, Map<String, JsonNode>> steps) {
        if (steps.values().stream().allMatch(step -> step.containsKey("iterations"))) {
            return "iterations";
        }
        if (steps.values().stream().noneMatch(step -> step.containsKey("iterations"))
                && steps.values().stream().allMatch(step -> step.containsKey("http_reqs"))) {
            return "http_reqs";
        }
        throw new LoadException("Every staircase step needs an iterations sub-metric, or, when the script makes "
                + "one request per iteration, every step an http_reqs one instead; export iterations{"
                + "<step tag>:<rate>} or http_reqs{<step tag>:<rate>} with a threshold");
    }

    private static LoadReport.Step step(double offered, Map<String, JsonNode> metrics, String from, double hold,
                                        CapacityProperties capacity, List<LoadReport.Bystander> bystanders) {
        long completed = K6Summary.count(metrics.get(from).path("values").path("count"));
        JsonNode requestsMetric = metrics.get("http_reqs");
        Long requests = requestsMetric == null ? null : K6Summary.count(requestsMetric.path("values").path("count"));
        List<String> reasons = new ArrayList<>();
        for (LoadReport.Bystander bystander : bystanders) {
            bystander.reasons().forEach(reason -> reasons.add(bystander.scenario() + ": " + reason));
        }
        if (completed == 0) {
            // k6 writes an empty trend as zeros: a step no sample reached must not read as a 0 ms p95.
            reasons.add(0, "no samples");
            return new LoadReport.Step(offered, 0, 0, 0, requests, null, null, null, null, false,
                    List.copyOf(reasons), bystanders);
        }
        JsonNode duration = metrics.getOrDefault("http_req_duration", MissingNode.getInstance());
        Double p95 = K6Summary.optional(duration.path("values").path("p(95)"));
        Double p99 = K6Summary.optional(duration.path("values").path("p(99)"));
        Double errors = errorRate(metrics);
        double delivered = completed / hold;
        double share = delivered / offered;
        if ("http_reqs".equals(from) && share > MAX_REQUEST_SHARE) {
            throw new LoadException("A staircase step completed far more requests than it offered iterations: the "
                    + "script makes several requests per iteration, so delivery cannot be counted from http_reqs; "
                    + "export iterations{" + capacity.stepTag() + ":<rate>} with a threshold");
        }
        Double ok = requests == null || errors == null ? null : requests * (1 - errors) / hold;
        List<String> own = new ArrayList<>();
        if (share < capacity.minDelivered()) {
            own.add("under-delivered");
        }
        own.addAll(serviceLevel(p95, errors, capacity));
        own.addAll(reasons);
        return new LoadReport.Step(offered, completed, delivered, share, requests, ok, p95, p99, errors,
                own.isEmpty(), List.copyOf(own), bystanders);
    }

    private static LoadReport.Bystander bystander(String scenario, Map<String, JsonNode> metrics,
                                                  CapacityProperties capacity) {
        JsonNode duration = metrics.get("http_req_duration");
        JsonNode failed = metrics.get("http_req_failed");
        JsonNode requestsMetric = metrics.get("http_reqs");
        Long requests = requestsMetric == null ? null : K6Summary.count(requestsMetric.path("values").path("count"));
        if (K6Summary.empty(duration) || K6Summary.empty(failed)) {
            return new LoadReport.Bystander(scenario, requests, null, null, null, false, List.of("no samples"));
        }
        Double p95 = K6Summary.optional(duration.path("values").path("p(95)"));
        Double p99 = K6Summary.optional(duration.path("values").path("p(99)"));
        Double errors = errorRate(metrics);
        List<String> reasons = serviceLevel(p95, errors, capacity);
        return new LoadReport.Bystander(scenario, requests, p95, p99, errors, reasons.isEmpty(), reasons);
    }

    private static Double errorRate(Map<String, JsonNode> metrics) {
        JsonNode failed = metrics.getOrDefault("http_req_failed", MissingNode.getInstance());
        Double errors = K6Summary.optional(failed.path("values").path("rate"));
        if (errors != null && errors > 1) {
            throw new LoadException("Unsupported k6 summary: HTTP error rate must be between 0 and 1");
        }
        return errors;
    }

    private static List<String> serviceLevel(Double p95, Double errors, CapacityProperties capacity) {
        List<String> reasons = new ArrayList<>();
        if (p95 == null) {
            reasons.add("no p95 exported");
        } else if (p95 > capacity.maxP95Millis()) {
            reasons.add("p95 above limit");
        }
        if (errors == null) {
            reasons.add("no error rate exported");
        } else if (errors > capacity.maxErrorRate()) {
            reasons.add("errors above limit");
        }
        return List.copyOf(reasons);
    }
    private static Map<String, String> tags(String body) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (String pair : body.split(",")) {
            int colon = pair.indexOf(':');
            if (colon > 0) {
                tags.put(pair.substring(0, colon).trim(), pair.substring(colon + 1).trim());
            }
        }
        return tags;
    }

    /** A step's offered rate: a positive finite number; "ramp" and other labels are not steps. */
    private static Double rate(String value) {
        if (value == null || !value.matches("\\d{1,9}(\\.\\d{1,6})?")) {
            return null;
        }
        double rate = Double.parseDouble(value);
        return rate > 0 ? rate : null;
    }
}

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
 * of k6's count by the configured hold. The steps read must be exactly the planned ones. Nothing but
 * numbers leaves this class, and its messages name only configuration, never a summary value.
 */
final class K6Steps {
    private static final List<String> METRICS = List.of("iterations", "http_reqs", "http_req_duration", "http_req_failed");

    private K6Steps() {
    }

    /** The step's offered rate when {@code key} is one of the four per-step sub-metrics of this staircase. */
    static Double stepOf(String key, CapacityProperties capacity) {
        int brace = key.indexOf('{');
        if (brace < 0 || !key.endsWith("}") || !METRICS.contains(key.substring(0, brace))) {
            return null;
        }
        Map<String, String> tags = tags(key.substring(brace + 1, key.length() - 1));
        Double rate = rate(tags.get(capacity.stepTag()));
        int expected = capacity.scenario() == null ? 1 : 2;
        if (rate == null || tags.size() != expected
                || capacity.scenario() != null && !capacity.scenario().equals(tags.get("scenario"))) {
            return null;
        }
        return rate;
    }

    static LoadReport.Capacity read(JsonNode metrics, CapacityProperties capacity) {
        Map<Double, Map<String, JsonNode>> steps = new TreeMap<>();
        for (var entry : metrics.properties()) {
            Double rate = stepOf(entry.getKey(), capacity);
            if (rate != null) {
                String name = entry.getKey().substring(0, entry.getKey().indexOf('{'));
                steps.computeIfAbsent(rate, r -> new LinkedHashMap<>()).put(name, entry.getValue());
            }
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
        double hold = capacity.stepHold().toMillis() / 1000.0;
        List<LoadReport.Step> rows = new ArrayList<>();
        Double sustained = null;
        Double breaking = null;
        for (var step : steps.entrySet()) {
            LoadReport.Step row = step(step.getKey(), step.getValue(), hold, capacity);
            rows.add(row);
            if (breaking == null && row.held()) {
                sustained = row.offeredRate();
            } else if (breaking == null) {
                breaking = row.offeredRate();
            }
        }
        Boolean met = capacity.requiredRate() == null ? null
                : sustained != null && sustained >= capacity.requiredRate();
        return new LoadReport.Capacity(capacity.scenario(), hold, capacity.maxP95Millis(), capacity.maxErrorRate(),
                capacity.minDelivered(), List.copyOf(rows), sustained, breaking, capacity.requiredRate(), met);
    }

    private static LoadReport.Step step(double offered, Map<String, JsonNode> metrics, double hold,
                                        CapacityProperties capacity) {
        JsonNode iterationsMetric = metrics.get("iterations");
        if (iterationsMetric == null) {
            throw new LoadException("A staircase step has no iterations sub-metric; export iterations{"
                    + capacity.stepTag() + ":<rate>} with a threshold");
        }
        long iterations = K6Summary.count(iterationsMetric.path("values").path("count"));
        JsonNode requestsMetric = metrics.get("http_reqs");
        Long requests = requestsMetric == null ? null : K6Summary.count(requestsMetric.path("values").path("count"));
        if (iterations == 0) {
            // k6 writes an empty trend as zeros: a step no sample reached must not read as a 0 ms p95.
            return new LoadReport.Step(offered, 0, 0, 0, requests, null, null, null, null, false,
                    List.of("no samples"));
        }
        JsonNode duration = metrics.getOrDefault("http_req_duration", MissingNode.getInstance());
        Double p95 = K6Summary.optional(duration.path("values").path("p(95)"));
        Double p99 = K6Summary.optional(duration.path("values").path("p(99)"));
        JsonNode failed = metrics.getOrDefault("http_req_failed", MissingNode.getInstance());
        Double errors = K6Summary.optional(failed.path("values").path("rate"));
        if (errors != null && errors > 1) {
            throw new LoadException("Unsupported k6 summary: HTTP error rate must be between 0 and 1");
        }
        double delivered = iterations / hold;
        double share = delivered / offered;
        Double ok = requests == null || errors == null ? null : requests * (1 - errors) / hold;
        List<String> reasons = new ArrayList<>();
        if (share < capacity.minDelivered()) {
            reasons.add("under-delivered");
        }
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
        return new LoadReport.Step(offered, iterations, delivered, share, requests, ok, p95, p99, errors,
                reasons.isEmpty(), List.copyOf(reasons));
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

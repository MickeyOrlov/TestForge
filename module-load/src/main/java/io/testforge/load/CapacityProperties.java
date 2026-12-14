package io.testforge.load;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Reads a staircase run step by step. k6 still schedules the arrivals and owns every threshold; this only
 * reads the per-step sub-metrics the script exports and names the last step that held the service level.
 * The step plan lives here alone: the runner hands {@code rates} and {@code stepHold} to the script
 * ({@link #RATES_VARIABLE}, {@link #HOLD_VARIABLE}), so the arithmetic and the schedule cannot disagree.
 *
 * @param enabled       off by default; when on, a summary without every planned step is an invalid result
 * @param stepTag       the tag whose numeric value is the offered arrival rate of a step (iterations/s)
 * @param scenario      the k6 scenario whose steps are read; blank reads sub-metrics without a scenario tag
 * @param rates         the offered arrival rates of the steps, iterations/s, strictly increasing
 * @param stepHold      how long each step holds its rate, whole seconds; delivered rates are counts divided by it
 * @param maxP95Millis  a step holds the service level only with an HTTP p95 at or below this
 * @param maxErrorRate  ... and an HTTP error rate at or below this
 * @param minDelivered  ... and at least this share of its offered iterations completed (0..1)
 * @param requiredRate  optional: the run fails its thresholds unless it held the service level at least this far
 * @param bystanders    optional: other scenarios running beside the staircase under the same step tag; a step
 *                      holds only when each of them also kept p95 and errors within the limits
 */
public record CapacityProperties(boolean enabled, String stepTag, String scenario, List<Double> rates,
                                 Duration stepHold, Double maxP95Millis, Double maxErrorRate, Double minDelivered,
                                 Double requiredRate, List<String> bystanders) {
    /** The planned rates, comma-separated, as the script reads them. */
    public static final String RATES_VARIABLE = "TESTFORGE_LOAD_STEP_RATES";
    /** The hold of every step in whole seconds, as the script reads it. */
    public static final String HOLD_VARIABLE = "TESTFORGE_LOAD_STEP_HOLD_SECONDS";
    private static final int MAX_STEPS = 50;
    private static final int MAX_BYSTANDERS = 10;

    @ConstructorBinding
    public CapacityProperties {
        stepTag = stepTag == null || stepTag.isBlank() ? "step" : stepTag;
        scenario = scenario == null || scenario.isBlank() ? null : scenario;
        rates = rates == null ? List.of() : List.copyOf(rates);
        bystanders = bystanders == null ? List.of() : List.copyOf(bystanders);
        maxErrorRate = maxErrorRate == null ? 0.01 : maxErrorRate;
        minDelivered = minDelivered == null ? 0.95 : minDelivered;
        if (!stepTag.matches("[A-Za-z_][A-Za-z0-9_]*") || scenario != null && !scenario.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("forge.load.capacity step-tag and scenario must be plain k6 names");
        }
        if (maxErrorRate < 0 || maxErrorRate > 1 || minDelivered <= 0 || minDelivered > 1
                || maxP95Millis != null && !(maxP95Millis > 0) || requiredRate != null && !(requiredRate > 0)) {
            throw new IllegalArgumentException("forge.load.capacity: max-error-rate in 0..1, min-delivered in (0..1], "
                    + "max-p95-millis and required-rate > 0");
        }
        if (rates.size() > MAX_STEPS) {
            throw new IllegalArgumentException("forge.load.capacity.rates: at most " + MAX_STEPS + " steps");
        }
        double previous = 0;
        for (Double rate : rates) {
            if (rate == null || !Double.isFinite(rate) || !(rate > previous) || rate >= 1e9
                    || BigDecimal.valueOf(rate).stripTrailingZeros().scale() > 6) {
                throw new IllegalArgumentException("forge.load.capacity.rates must be positive, strictly increasing "
                        + "iterations/s below 1e9 with at most 6 decimals");
            }
            previous = rate;
        }
        if (enabled && (stepHold == null || stepHold.toMillis() < 1000 || stepHold.toMillis() % 1000 != 0
                || maxP95Millis == null || rates.isEmpty())) {
            throw new IllegalArgumentException("forge.load.capacity needs rates, step-hold (whole seconds, at least "
                    + "1s) and max-p95-millis when enabled");
        }
        if (!bystanders.isEmpty() && (scenario == null || bystanders.size() > MAX_BYSTANDERS
                || bystanders.stream().distinct().count() != bystanders.size() || bystanders.contains(scenario)
                || !bystanders.stream().allMatch(name -> name != null && name.matches("[A-Za-z0-9_-]+")))) {
            throw new IllegalArgumentException("forge.load.capacity.bystanders: at most " + MAX_BYSTANDERS
                    + " distinct plain k6 scenario names, other than the staircase scenario, which must be set");
        }
        if (requiredRate != null && !rates.isEmpty() && requiredRate > rates.get(rates.size() - 1)) {
            throw new IllegalArgumentException(
                    "forge.load.capacity.required-rate is above the top step: the staircase could never show it");
        }
    }

    public CapacityProperties(boolean enabled, String stepTag, String scenario, List<Double> rates,
                              Duration stepHold, Double maxP95Millis, Double maxErrorRate, Double minDelivered,
                              Double requiredRate) {
        this(enabled, stepTag, scenario, rates, stepHold, maxP95Millis, maxErrorRate, minDelivered, requiredRate,
                null);
    }

    static CapacityProperties disabled() {
        return new CapacityProperties(false, null, null, null, null, null, null, null, null, null);
    }

    /** The rates as the script receives them: {@code 12.5,25,50}, no trailing zeros. */
    String ratesVariable() {
        return rates.stream().map(CapacityProperties::plain).collect(Collectors.joining(","));
    }

    String holdVariable() {
        return String.valueOf(stepHold.toSeconds());
    }

    static String plain(double rate) {
        return BigDecimal.valueOf(rate).stripTrailingZeros().toPlainString();
    }
}

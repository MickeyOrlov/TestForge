package io.testforge.load;

import java.time.Duration;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Reads a staircase run step by step. k6 still schedules the arrivals and owns every threshold; this only
 * reads the per-step sub-metrics the script exports and names the last step that held the service level.
 *
 * @param enabled       off by default; when on, a summary without a single step is an invalid result
 * @param stepTag       the tag whose numeric value is the offered arrival rate of a step (iterations/s)
 * @param scenario      the k6 scenario whose steps are read; blank reads sub-metrics without a scenario tag
 * @param stepHold      how long each step held its rate; delivered rates are counts divided by it
 * @param maxP95Millis  a step holds the service level only with an HTTP p95 at or below this
 * @param maxErrorRate  ... and an HTTP error rate at or below this
 * @param minDelivered  ... and at least this share of its offered iterations completed (0..1)
 */
public record CapacityProperties(boolean enabled, String stepTag, String scenario, Duration stepHold,
                                 Double maxP95Millis, Double maxErrorRate, Double minDelivered) {
    @ConstructorBinding
    public CapacityProperties {
        stepTag = stepTag == null || stepTag.isBlank() ? "step" : stepTag;
        scenario = scenario == null || scenario.isBlank() ? null : scenario;
        maxErrorRate = maxErrorRate == null ? 0.01 : maxErrorRate;
        minDelivered = minDelivered == null ? 0.95 : minDelivered;
        if (!stepTag.matches("[A-Za-z_][A-Za-z0-9_]*") || scenario != null && !scenario.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("forge.load.capacity step-tag and scenario must be plain k6 names");
        }
        if (maxErrorRate < 0 || maxErrorRate > 1 || minDelivered <= 0 || minDelivered > 1
                || maxP95Millis != null && !(maxP95Millis > 0)) {
            throw new IllegalArgumentException(
                    "forge.load.capacity: max-error-rate in 0..1, min-delivered in (0..1], max-p95-millis > 0");
        }
        if (enabled && (stepHold == null || stepHold.toMillis() < 1000 || maxP95Millis == null)) {
            throw new IllegalArgumentException(
                    "forge.load.capacity needs step-hold (at least 1s) and max-p95-millis when enabled");
        }
    }

    static CapacityProperties disabled() {
        return new CapacityProperties(false, null, null, null, null, null, null);
    }
}

package io.testforge.load;

import java.util.List;

/** Value-only evidence. No environment, raw output, request payloads or target URL are serialized. */
public record LoadReport(int formatVersion, String runId, Outcome outcome, String k6Version, String scriptSha256,
                         String startedAt, String finishedAt, Integer exitCode, String detail,
                         Metrics metrics, String directory, String dashboardUrl, Capacity capacity) {
    public LoadReport(int formatVersion, String runId, Outcome outcome, String k6Version, String scriptSha256,
                      String startedAt, String finishedAt, Integer exitCode, String detail, Metrics metrics,
                      String directory, String dashboardUrl) {
        this(formatVersion, runId, outcome, k6Version, scriptSha256, startedAt, finishedAt, exitCode, detail,
                metrics, directory, dashboardUrl, null);
    }

    public LoadReport(int formatVersion, String runId, Outcome outcome, String k6Version, String scriptSha256,
                      String startedAt, String finishedAt, Integer exitCode, String detail, Metrics metrics,
                      String directory) {
        this(formatVersion, runId, outcome, k6Version, scriptSha256, startedAt, finishedAt, exitCode, detail,
                metrics, directory, null);
    }
    public enum Outcome { PASSED, THRESHOLDS_FAILED, EXECUTION_ERROR, TIMED_OUT, CANCELLED, INVALID_RESULT }

    /**
     * Aggregates already calculated by k6; TestForge does not recompute timing statistics.
     *
     * @param emptyThresholds thresholds on a sub-metric that received no sample, which k6 counts as passed
     */
    public record Metrics(long iterations, long requests, double requestsPerSecond, Double p95Millis,
                          Double errorRate, long droppedIterations, int thresholds, int failedThresholds,
                          int emptyThresholds) {

        public Metrics(long iterations, long requests, double requestsPerSecond, Double p95Millis, Double errorRate,
                       long droppedIterations, int thresholds, int failedThresholds) {
            this(iterations, requests, requestsPerSecond, p95Millis, errorRate, droppedIterations, thresholds,
                    failedThresholds, 0);
        }
    }

    /**
     * A staircase read step by step ({@code forge.load.capacity}); null when that reading is off. The limit
     * lies between {@code sustainedRate} and {@code breakingRate}: finer steps between them narrow it.
     *
     * @param sustainedRate the highest offered rate at which this step and every lower one held the service
     *                      level; null when the first step already failed
     * @param breakingRate  the first offered rate that did not hold it; null when the staircase ran out first
     * @param requiredRate  the configured minimum sustained rate, or null
     * @param requiredMet   whether the sustained rate reached it; null without a required rate
     */
    public record Capacity(String scenario, double stepHoldSeconds, double maxP95Millis, double maxErrorRate,
                           double minDelivered, List<Step> steps, Double sustainedRate, Double breakingRate,
                           Double requiredRate, Boolean requiredMet) {
    }

    /**
     * One step: offered iterations/s (its tag), iterations k6 completed and their rate over the hold, the
     * share of the offered rate that was delivered, successful requests/s, and k6's own latency and errors.
     */
    public record Step(double offeredRate, long iterations, double deliveredRate, double deliveredShare,
                       Long requests, Double okRequestsPerSecond, Double p95Millis, Double p99Millis,
                       Double errorRate, boolean held, List<String> reasons) {
    }
}

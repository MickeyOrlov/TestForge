package io.testforge.api.discovery;

public class ApiDiscoveryException extends AssertionError {

    static final String NO_OPERATIONS = "OpenAPI spec without operations";

    private final ApiDiscoveryReport report;

    public ApiDiscoveryException(ApiDiscoveryReport report) {
        super(reason(report) + ". Report: " + report.reportMarkdown());
        this.report = report;
    }

    private static String reason(ApiDiscoveryReport report) {
        if (!report.enabled()) {
            return "API discovery disabled";
        }
        if (report.specs().isEmpty()) {
            return "No OpenAPI specs configured";
        }
        if (report.specs().stream().anyMatch(spec -> NO_OPERATIONS.equals(spec.error()))) {
            return NO_OPERATIONS;
        }
        return "API discovery drift or parse failure";
    }

    public ApiDiscoveryReport report() {
        return report;
    }
}

package io.testforge.testgen;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.testforge.api.discovery.ApiDiscoveryProperties;
import io.testforge.api.discovery.OpenApiSpecParser;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * Test generation as a command, for whoever starts it — a person, a build step, the console's Generate view —
 * without a Spring application around it:
 *
 * <pre>
 * testforge-testgen [--config testgen.yml] [--set key=value]… [--json]
 * </pre>
 *
 * The configuration is the same {@code forge.api-discovery.specs} and {@code forge.testgen.*} an
 * {@code application.yml} holds; a {@code --set} key without the {@code forge.} prefix is a
 * {@code forge.testgen.} key. It reads documents only and sends no request. It prints {@code report.md} (or the
 * report as one JSON line with {@code --json}) and exits with:
 *
 * <ul>
 *   <li>{@value #PASS} — every spec was generated and every target's check passed or could not run;</li>
 *   <li>{@value #FAILED} — a spec could not be generated, or a target's check failed: the report says why;</li>
 *   <li>{@value #NOTHING} — there was no spec to generate for, or the configuration could not be read;</li>
 *   <li>{@value #USAGE} — the command line is wrong.</li>
 * </ul>
 */
public final class TestgenCli {

    static final int PASS = 0;
    static final int FAILED = 1;
    static final int NOTHING = 2;
    static final int USAGE = 64;
    private static final String PREFIX = "forge.testgen.";

    private TestgenCli() {
    }

    public static void main(String[] args) {
        // the libraries log through SLF4J and the command ships no provider: its own output is the report
        System.setProperty("slf4j.internal.verbosity", "ERROR");
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        List<String> arguments = new ArrayList<>(List.of(args));
        Path config = null;
        boolean json = false;
        Map<String, Object> settings = new LinkedHashMap<>();
        for (int i = 0; i < arguments.size(); i++) {
            String argument = arguments.get(i);
            switch (argument) {
                case "--json" -> json = true;
                case "--config", "--set" -> {
                    if (i + 1 >= arguments.size()) {
                        return usage(err, argument + " needs a value");
                    }
                    String value = arguments.get(++i);
                    if (argument.equals("--config")) {
                        config = Path.of(value);
                    } else if (!value.contains("=")) {
                        return usage(err, "--set takes key=value, got " + value);
                    } else {
                        String key = value.substring(0, value.indexOf('=')).strip();
                        settings.put(key.startsWith("forge.") ? key : PREFIX + key,
                                value.substring(value.indexOf('=') + 1));
                    }
                }
                default -> {
                    return usage(err, "unknown option " + argument);
                }
            }
        }
        try {
            Binder binder = binder(config, settings);
            ApiDiscoveryProperties discovery = binder.bindOrCreate("forge.api-discovery", ApiDiscoveryProperties.class);
            TestgenProperties properties = binder.bindOrCreate("forge.testgen", TestgenProperties.class);
            TestgenReport report = new TestgenRunner(new OpenApiSpecParser(), discovery, properties).generate();
            if (report.specs().isEmpty()) {
                err.println("testgen: no spec to generate for — configure forge.api-discovery.specs");
                return NOTHING;
            }
            out.print(json ? new ObjectMapper().writeValueAsString(report) + System.lineSeparator()
                    : Files.readString(Path.of(report.reportMarkdown())));
            err.println("testgen: " + (report.healthy() ? "generated" : "failed") + " — " + report.reportMarkdown());
            return report.healthy() ? PASS : FAILED;
        } catch (org.springframework.boot.context.properties.bind.BindException | IllegalArgumentException
                 | IllegalStateException | IOException e) {
            // a binding failure says "could not bind"; what the person needs is the setting the record refused
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) {
                cause = cause.getCause();
            }
            err.println("testgen: cannot generate — " + (cause == e ? e.getMessage() : cause.getMessage()));
            return NOTHING;
        }
    }

    /** {@code --set}, then the YAML file, then system properties and the environment. */
    static Binder binder(Path config, Map<String, Object> settings) throws IOException {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("command line", settings));
        if (config != null) {
            if (!Files.isRegularFile(config)) {
                throw new IllegalStateException("No configuration at " + config);
            }
            for (PropertySource<?> source : new YamlPropertySourceLoader().load(config.toString(),
                    new FileSystemResource(config))) {
                environment.getPropertySources().addAfter("command line", source);
            }
        }
        return Binder.get(environment);
    }

    private static int usage(PrintStream err, String problem) {
        err.println("testgen: " + problem);
        err.println("usage: testforge-testgen [--config testgen.yml] [--set key=value]... [--json]");
        return USAGE;
    }
}

package io.testforge.console;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * {@code testforge-console export [project dir] [--to <file>] [--max-bytes <n>] [--forge.console.*=…]}:
 * the read-only views as one HTML file ({@link ConsoleExport}), by default
 * {@code build/testforge-console/console.html} in the project. Prints one JSON
 * line naming the file. Exit 0 when written, 64 on a usage error, 1 when the
 * file could not be written.
 */
public final class ConsoleExportCli {

    static final String DEFAULT_TO = "build/testforge-console/console.html";
    static final int USAGE = 64;
    private static final String HELP = "usage: testforge-console export [project dir] [--to <file>] [--max-bytes <n>]"
            + " [--forge.console.<property>=<value>]";

    private ConsoleExportCli() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Map<String, String> settings = new LinkedHashMap<>();
        String to = null;
        long maxBytes = ConsoleExport.DEFAULT_MAX_BYTES;
        boolean rootGiven = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String value = null;
            String name = arg;
            int eq = arg.indexOf('=');
            if (arg.startsWith("--") && eq > 0) {
                name = arg.substring(0, eq);
                value = arg.substring(eq + 1);
            }
            switch (name) {
                case "--help", "-h" -> {
                    out.println(HELP);
                    return 0;
                }
                case "--to", "--max-bytes" -> {
                    if (value == null) {
                        if (i + 1 >= args.length) {
                            return usage(err, name + " needs a value");
                        }
                        value = args[++i];
                    }
                    if (name.equals("--to")) {
                        to = value;
                    } else {
                        try {
                            maxBytes = Long.parseLong(value);
                        } catch (NumberFormatException e) {
                            return usage(err, "--max-bytes is a number of bytes");
                        }
                        if (maxBytes < 0) {
                            return usage(err, "--max-bytes is a number of bytes");
                        }
                    }
                }
                default -> {
                    if (name.startsWith("--forge.console.") && value != null) {
                        settings.put(name.substring(2), value);
                    } else if (!arg.startsWith("-") && !rootGiven) {
                        settings.put("forge.console.root", arg);
                        rootGiven = true;
                    } else {
                        return usage(err, "unknown argument " + arg);
                    }
                }
            }
        }
        ConsoleProperties properties;
        try {
            properties = new Binder(new MapConfigurationPropertySource(settings))
                    .bindOrCreate("forge.console", ConsoleProperties.class);
        } catch (RuntimeException e) {
            return usage(err, "could not read the settings: " + e.getMessage());
        }
        Path target = to == null ? properties.resolve(DEFAULT_TO) : Path.of(to).toAbsolutePath();
        ObjectMapper mapper = new ObjectMapper();
        try {
            ConsoleExport.Result result = new ConsoleExport(properties, mapper, Clock.systemUTC()).write(target, maxBytes);
            ObjectNode line = mapper.createObjectNode();
            line.put("file", result.file().toString());
            line.put("answers", result.answers());
            line.put("artifacts", result.artifacts());
            line.put("leftOut", result.leftOut());
            line.put("bytes", result.bytes());
            out.println(line);
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("testforge-console export: could not write " + target + ": " + e.getMessage());
            return 1;
        }
    }

    private static int usage(PrintStream err, String problem) {
        err.println("testforge-console export: " + problem);
        err.println(HELP);
        return USAGE;
    }
}

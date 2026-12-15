package io.testforge.console;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;

/**
 * {@code testforge-console [project dir] [--server.port=8787] [--forge.console.*=…]}: the console on
 * {@code http://127.0.0.1:8787}, reading the project directory given (the current one by default).
 * It binds to loopback only; {@code --server.address} can widen that, and the guard still answers
 * only to the names in {@code forge.console.allowed-hosts}.
 */
@SpringBootConfiguration
@EnableAutoConfiguration
public class ConsoleApplication {

    /** The launcher's settings; tests that start the console in-process use the same ones. */
    public static final Map<String, Object> DEFAULTS = Map.of(
            "forge.console.enabled", "true",
            "server.address", "127.0.0.1",
            "server.port", "8787",
            "spring.main.banner-mode", "off",
            "server.error.include-message", "always",
            "spring.mvc.problemdetails.enabled", "false");

    public static void main(String[] args) {
        if (args.length > 0 && "export".equals(args[0])) {
            ConsoleExportCli.main(java.util.Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        SpringApplication application = new SpringApplication(ConsoleApplication.class);
        application.setDefaultProperties(DEFAULTS);
        application.run(arguments(args));
    }

    /** A bare first argument is the project directory: {@code --forge.console.root=<it>}. */
    static String[] arguments(String[] args) {
        List<String> out = new ArrayList<>();
        boolean rootGiven = false;
        for (String arg : args) {
            if (!arg.startsWith("--") && !rootGiven) {
                out.add("--forge.console.root=" + arg);
                rootGiven = true;
            } else {
                out.add(arg);
            }
        }
        return out.toArray(String[]::new);
    }
}

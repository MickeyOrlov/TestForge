package io.testforge.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModulesTest {

    /** The repository root: Gradle runs the tests in the module's own directory. */
    private static final Path REPO = Path.of("..").toAbsolutePath().normalize();

    @TempDir
    Path project;

    private final ObjectMapper mapper = new ObjectMapper();

    private ConsoleModules modules() {
        return new ConsoleModules(ConsoleProperties.of(project.toString()), mapper);
    }

    @Test
    void theCatalogListsEveryModuleTheBuildIncludes() throws IOException {
        Set<String> included = new TreeSet<>();
        Matcher include = Pattern.compile("\"(core|module-[a-z0-9-]+)\"").matcher(Files.readString(REPO.resolve("settings.gradle")));
        while (include.find()) {
            included.add(include.group(1));
        }
        Set<String> catalog = new TreeSet<>();
        modules().catalog().path("modules").forEach(m -> catalog.add(m.path("id").asText()));

        assertThat(included).isNotEmpty();
        assertThat(catalog).isEqualTo(included);
    }

    @Test
    void everyPrefixInTheCatalogIsOneTheModuleBinds() throws IOException {
        List<String> missing = new ArrayList<>();
        for (JsonNode module : modules().catalog().path("modules")) {
            Path sources = REPO.resolve(module.path("id").asText()).resolve("src/main/java");
            String code;
            try (Stream<Path> files = Files.walk(sources)) {
                code = files.filter(f -> f.toString().endsWith(".java")).map(f -> {
                    try {
                        return Files.readString(f);
                    } catch (IOException e) {
                        return "";
                    }
                }).reduce("", String::concat);
            }
            for (JsonNode prefix : module.path("prefixes")) {
                if (!code.contains("\"" + prefix.asText() + "\"")) {
                    missing.add(module.path("id").asText() + " " + prefix.asText());
                }
            }
        }
        assertThat(missing).isEmpty();
    }

    @Test
    void aModuleIsUsedWhenABuildFileDependsOnIt() throws IOException {
        Files.writeString(project.resolve("build.gradle"), """
                dependencies {
                    implementation "io.testforge:core:1.4.0"
                    testImplementation "io.testforge:module-http:1.4.0"
                    testImplementation "io.testforge:module-db-contract:1.4.0"
                }
                """);
        Files.createDirectories(project.resolve("svc"));
        Files.writeString(project.resolve("svc/pom.xml"), "<artifactId>module-flow</artifactId>");
        Files.createDirectories(project.resolve("build/tmp"));
        Files.writeString(project.resolve("build/tmp/build.gradle"), "io.testforge:module-load:1.4.0");
        Files.createDirectories(project.resolve(".gradle"));
        Files.writeString(project.resolve(".gradle/build.gradle"), "io.testforge:module-kafka:1.4.0");

        JsonNode out = modules().modules();

        assertThat(module(out, "core").path("used").asBoolean()).isTrue();
        assertThat(module(out, "module-http").path("declaredIn").toString()).isEqualTo("[\"build.gradle\"]");
        assertThat(module(out, "module-flow").path("declaredIn").toString()).isEqualTo("[\"svc/pom.xml\"]");
        assertThat(module(out, "module-db-contract").path("used").asBoolean()).isTrue();
        assertThat(module(out, "module-db").path("used").asBoolean()).as("module-db-contract is not module-db").isFalse();
        assertThat(module(out, "module-load").path("used").asBoolean()).as("build output is not read").isFalse();
        assertThat(module(out, "module-kafka").path("used").asBoolean()).as("hidden directories are not read").isFalse();
        assertThat(out.path("scanned").path("buildFiles").toString()).isEqualTo("[\"build.gradle\",\"svc/pom.xml\"]");
    }

    @Test
    void settingsAreShownUnderTheirModuleWithoutACredential() throws IOException {
        Path resources = Files.createDirectories(project.resolve("api-tests/src/test/resources"));
        Files.writeString(resources.resolve("application.yml"), """
                forge:
                  http:
                    base-url: https://tester:pa55word@shop.example/api
                    retry:
                      attempts: 3
                  auth:
                    client-secret: s3cr3t-value
                    users:
                      - name: admin
                        password: hunter2-value
                  db:
                    repository-polling:
                      interval: 5s
                  typo:
                    enabled: true
                spring:
                  datasource:
                    password: not-forge
                ---
                forge:
                  load:
                    k6-binary: /usr/local/bin/k6
                """);
        Files.writeString(resources.resolve("application-ci.properties"), "forge.mock.base-url=http://127.0.0.1:8089\n");
        Files.writeString(project.resolve("quality.yml"), "forge:\n  quality:\n    min-api-coverage: 80\n");
        Files.writeString(resources.resolve("logback.yml"), "forge:\n  http:\n    ignored: true\n");

        JsonNode out = modules().modules();

        assertThat(settings(out, "module-http")).containsExactly(
                "forge.http.base-url=https://…@shop.example/api", "forge.http.retry.attempts=3");
        assertThat(settings(out, "module-auth")).containsExactly(
                "forge.auth.client-secret=(hidden)", "forge.auth.users[0].name=admin", "forge.auth.users[0].password=(hidden)");
        assertThat(settings(out, "module-db")).containsExactly("forge.db.repository-polling.interval=5s");
        assertThat(settings(out, "module-load")).containsExactly("forge.load.k6-binary=/usr/local/bin/k6");
        assertThat(settings(out, "module-mock")).containsExactly("forge.mock.base-url=http://127.0.0.1:8089");
        assertThat(settings(out, "module-quality")).containsExactly("forge.quality.min-api-coverage=80");
        assertThat(out.path("unmatchedSettings").get(0).path("key").asText()).isEqualTo("forge.typo.enabled");
        assertThat(module(out, "module-http").path("settings").get(0).path("file").asText())
                .isEqualTo("api-tests/src/test/resources/application.yml");

        String all = out.toString();
        assertThat(all).doesNotContain("pa55word", "s3cr3t", "hunter2", "not-forge", "ignored");
    }

    @Test
    void aBrokenConfigurationFileIsSkippedNotAnError() throws IOException {
        Path resources = Files.createDirectories(project.resolve("src/test/resources"));
        Files.writeString(resources.resolve("application.yml"), "forge: [unclosed\n");
        Files.writeString(resources.resolve("application-ok.yml"), "forge:\n  flow:\n    max-steps: 9\n");

        JsonNode out = modules().modules();

        assertThat(settings(out, "module-flow")).containsExactly("forge.flow.max-steps=9");
    }

    private static JsonNode module(JsonNode out, String id) {
        for (JsonNode module : out.path("modules")) {
            if (module.path("id").asText().equals(id)) {
                return module;
            }
        }
        throw new AssertionError("no module " + id);
    }

    private static List<String> settings(JsonNode out, String id) {
        List<String> shown = new ArrayList<>();
        module(out, id).path("settings").forEach(s -> shown.add(s.path("key").asText() + "=" + s.path("value").asText()));
        return shown;
    }
}

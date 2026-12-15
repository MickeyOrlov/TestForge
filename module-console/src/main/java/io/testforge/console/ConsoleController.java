package io.testforge.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The console's JSON API: read-only, each answer is a report file as the
 * module wrote it (or a listing of them), so a number on the page is the
 * number in the file.
 */
@RestController
@RequestMapping("/api")
public class ConsoleController {

    private final ConsoleFiles files;
    private final ConsoleModules modules;

    public ConsoleController(ConsoleFiles files, ConsoleModules modules) {
        this.files = files;
        this.modules = modules;
    }

    @GetMapping("/modules")
    public JsonNode modules() {
        return modules.modules();
    }

    /** This API's OpenAPI document; ConsoleContractTest holds the console to it with the contract guard. */
    @GetMapping("/openapi.yaml")
    public ResponseEntity<byte[]> openapi() throws java.io.IOException {
        try (java.io.InputStream in = ConsoleController.class.getResourceAsStream("openapi.yaml")) {
            if (in == null) {
                return ResponseEntity.notFound().build();
            }
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/yaml;charset=UTF-8"))
                    .body(in.readAllBytes());
        }
    }

    @GetMapping("/summary")
    public JsonNode summary() {
        return files.summary();
    }

    @GetMapping("/quality")
    public ResponseEntity<?> quality() {
        return found(files.quality(), "no quality.json: run testforge-quality check");
    }

    @GetMapping("/release")
    public ResponseEntity<?> release() {
        return found(files.release(), "no release.json: run testforge-quality release");
    }

    @GetMapping("/history")
    public JsonNode history() {
        return files.history();
    }

    @GetMapping("/runs")
    public JsonNode runs() {
        return files.runs();
    }

    @GetMapping("/runs/{run}")
    public ResponseEntity<?> run(@PathVariable("run") String run) {
        return found(files.manifest(run), "no run " + run);
    }

    @GetMapping("/runs/{run}/artifacts/{index}")
    public ResponseEntity<byte[]> artifact(@PathVariable("run") String run, @PathVariable("index") int index) {
        ConsoleFiles.FileContent file = files.artifact(run, index);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(file.mediaType() + ";charset=UTF-8"))
                .body(file.bytes());
    }

    @ExceptionHandler(ConsoleFiles.Unavailable.class)
    public ResponseEntity<Map<String, String>> unavailable(ConsoleFiles.Unavailable e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", e.getMessage()));
    }

    private static ResponseEntity<?> found(Optional<JsonNode> json, String missing) {
        return json.<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", missing)));
    }
}

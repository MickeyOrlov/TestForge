package io.testforge.console;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Generate: preview a generation (every file it would write, nothing written), then apply that preview. Both
 * {@code POST}s pass the guard only with the session token from the console's own page.
 */
@RestController
@RequestMapping("/api/generate")
public class GenerateController {

    private final ConsoleGenerate generate;

    public GenerateController(ConsoleGenerate generate) {
        this.generate = generate;
    }

    @GetMapping
    public Map<String, Object> state() {
        return generate.state();
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody Map<String, Object> request) {
        ConsoleGenerate.Pending preview = generate.preview(request);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", preview.id());
        out.put("spec", preview.spec());
        out.put("targets", preview.targets());
        out.put("dir", preview.shownDir());
        out.put("writable", preview.writable());
        List<Map<String, Object>> files = preview.changes().stream().map(change -> {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("path", change.path());
            file.put("action", change.action().name());
            return file;
        }).toList();
        out.put("files", files);
        out.put("diff", preview.diff());
        out.putAll(preview.details());
        return out;
    }

    @PostMapping("/{id}/apply")
    public Map<String, Object> apply(@PathVariable("id") String id) {
        return generate.apply(id);
    }

    @ExceptionHandler(ConsoleGenerate.Refused.class)
    public ResponseEntity<Map<String, String>> refused(ConsoleGenerate.Refused e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", e.getMessage()));
    }
}

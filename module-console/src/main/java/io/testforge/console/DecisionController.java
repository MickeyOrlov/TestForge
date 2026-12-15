package io.testforge.console;

import java.util.LinkedHashMap;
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
 * Decisions: preview a change (a diff, nothing written), then apply that
 * preview. Both {@code POST}s pass the guard only with the session token from
 * the console's own page.
 */
@RestController
@RequestMapping("/api/decisions")
public class DecisionController {

    private final ConsoleDecisions decisions;

    public DecisionController(ConsoleDecisions decisions) {
        this.decisions = decisions;
    }

    @GetMapping
    public Map<String, Object> state() {
        return decisions.state();
    }

    @PostMapping("/preview")
    public Map<String, Object> preview(@RequestBody Map<String, Object> request) {
        ConsoleDecisions.Pending preview = decisions.preview(request);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", preview.id());
        out.put("kind", preview.kind().name());
        out.put("file", preview.name());
        out.put("diff", preview.diff());
        out.putAll(preview.details());
        return out;
    }

    @PostMapping("/{id}/apply")
    public Map<String, Object> apply(@PathVariable("id") String id) {
        return decisions.apply(id);
    }

    @ExceptionHandler(ConsoleDecisions.Refused.class)
    public ResponseEntity<Map<String, String>> refused(ConsoleDecisions.Refused e) {
        return ResponseEntity.status(e.status()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", e.getMessage()));
    }
}

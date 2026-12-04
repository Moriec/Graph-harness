package dev.graphharness;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class HealthEndpoint {
    @GetMapping("/api/v1/health")
    Map<String, String> health() {
        return Map.of("status", "ok");
    }
}

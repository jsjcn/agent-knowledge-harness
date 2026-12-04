package cn.knowledgeharness.web;

import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ConsoleController {

    private final boolean demo;

    ConsoleController(@Value("${harness.demo.enabled:false}") boolean demo) {
        this.demo = demo;
    }

    @GetMapping("/api/console/options")
    Map<String, Boolean> options() {
        return Map.of("demo", demo);
    }
}

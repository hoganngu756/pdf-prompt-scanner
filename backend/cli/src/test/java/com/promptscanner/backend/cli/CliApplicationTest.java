package com.promptscanner.backend.cli;

import com.promptscanner.backend.config.HeuristicRuleProperties;
import com.promptscanner.backend.service.ScanOrchestrationService;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CliApplicationTest {

    @Test
    void startsTheEngineWithoutAWebServer() {
        try (ConfigurableApplicationContext context = CliApplication.start(false, "--gemini.api.key=")) {
            assertNotNull(context.getBean(ScanOrchestrationService.class));
            assertFalse(context.getBean(HeuristicRuleProperties.class).getRules().isEmpty(),
                    "the rules from core's heuristic-rules.yml should load");
        }
    }

    @Test
    void doesNotCarryTheWebStack() {
        // The tool runs on the user's machine; the server's web layer stays out of it
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("org.springframework.web.servlet.DispatcherServlet"));
        assertThrows(ClassNotFoundException.class,
                () -> Class.forName("com.promptscanner.backend.controller.ScanController"));
    }
}

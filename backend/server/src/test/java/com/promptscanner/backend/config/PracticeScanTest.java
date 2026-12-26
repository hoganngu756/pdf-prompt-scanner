package com.promptscanner.backend.config;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.service.ScanOrchestrationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class PracticeScanTest {

    @Autowired
    private ScanOrchestrationService scans;

    /** Or part of what it is there to load would be left for the first visitor. */
    @Test
    void thePracticePdfReachesTheSlowChecks() throws IOException {
        ScanResponse response = scans.orchestrateScan(
                new ClassPathResource("practice-scan.pdf").getContentAsByteArray(), false, true);

        assertFalse(response.getVisualObfuscationResult().isSafe());
        assertFalse(response.getPreviewImagesBase64().isEmpty());
    }

    @Test
    void theServerStartsEvenIfItFails() {
        ScanOrchestrationService broken = new ScanOrchestrationService(null, null, null, null) {
            @Override
            public ScanResponse orchestrateScan(byte[] pdf, boolean useLLM, boolean useHeuristics) {
                throw new IllegalStateException("test");
            }
        };

        assertDoesNotThrow(() -> new PracticeScan(broken).afterSingletonsInstantiated());
    }
}

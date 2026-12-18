package com.promptscanner.backend.controller;

import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.service.ScanOrchestrationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScanControllerConcurrencyTest {

    private final ScanOrchestrationService service = mock(ScanOrchestrationService.class);
    private final MockMultipartFile file =
            new MockMultipartFile("file", "a.pdf", "application/pdf", new byte[]{1});

    @Test
    void refusesAScanWhileEverySlotIsTakenAndAcceptsOneAfterwards() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean())).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        });
        ScanController controller = new ScanController(service, 1, Duration.ZERO);

        CompletableFuture<HttpStatus> first = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(started.await(5, TimeUnit.SECONDS));

        var refused = controller.scanPdf(file, false, true);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.getStatusCode());
        assertNotNull(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));

        finish.countDown();
        assertEquals(HttpStatus.OK, first.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, scan(controller));
    }

    @Test
    void freesTheSlotWhenAScanFails() throws Exception {
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean()))
                .thenThrow(new IllegalArgumentException("bad file"))
                .thenReturn(new ScanResponse());
        ScanController controller = new ScanController(service, 1, Duration.ZERO);

        assertEquals(HttpStatus.BAD_REQUEST, scan(controller));
        assertEquals(HttpStatus.OK, scan(controller));
    }

    private HttpStatus scan(ScanController controller) {
        try {
            return (HttpStatus) controller.scanPdf(file, false, true).getStatusCode();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}

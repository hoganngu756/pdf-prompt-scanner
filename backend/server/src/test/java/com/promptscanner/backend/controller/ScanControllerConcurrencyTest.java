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
        when(service.orchestrateScan(any(), any(), anyBoolean(), anyBoolean(), any())).thenAnswer(call -> {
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
    void givesTheSlotBackBeforeTheAiAnswerArrives() throws Exception {
        CountDownLatch waitingOnAi = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        when(service.orchestrateScan(any(), any(), anyBoolean(), anyBoolean(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(4).run();
            waitingOnAi.countDown();
            assertTrue(answer.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        }).thenReturn(new ScanResponse());
        ScanController controller = new ScanController(service, 1, Duration.ZERO);

        CompletableFuture<HttpStatus> slow = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(waitingOnAi.await(5, TimeUnit.SECONDS));

        // Still waiting on the AI, yet another scan is accepted.
        assertEquals(HttpStatus.OK, scan(controller));

        answer.countDown();
        assertEquals(HttpStatus.OK, slow.get(5, TimeUnit.SECONDS));
        // Released once, not twice: only one scan fits at a time.
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        when(service.orchestrateScan(any(), any(), anyBoolean(), anyBoolean(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(hold.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        });
        CompletableFuture<HttpStatus> third = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, scan(controller));
        hold.countDown();
        assertEquals(HttpStatus.OK, third.get(5, TimeUnit.SECONDS));
    }

    @Test
    void freesTheSlotWhenAScanFails() throws Exception {
        when(service.orchestrateScan(any(), any(), anyBoolean(), anyBoolean(), any()))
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

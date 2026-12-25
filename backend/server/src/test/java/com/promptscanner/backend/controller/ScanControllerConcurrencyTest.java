package com.promptscanner.backend.controller;

import com.promptscanner.backend.config.ServerSettings;
import com.promptscanner.backend.dto.ScanResponse;
import com.promptscanner.backend.error.RequestRefusedException;
import com.promptscanner.backend.interceptor.IpRateLimitingInterceptor;
import com.promptscanner.backend.service.ScanOrchestrationService;
import com.promptscanner.backend.service.UnscannableFileException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;

import java.time.Duration;
import java.util.List;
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

    private ScanController controllerWith(int maxConcurrent, Duration maxWait, int maxWaiting, int aiPerClient) {
        return new ScanController(service, new ServerSettings(
                new ServerSettings.Scan(maxConcurrent, maxWaiting, maxWait, 10, 1), new ServerSettings.Api(120),
                new ServerSettings.Ai(aiPerClient), new ServerSettings.Cors(List.of())));
    }

    @Test
    void refusesAScanWhileEverySlotIsTakenAndAcceptsOneAfterwards() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        });
        ScanController controller = controllerWith(1, Duration.ZERO, 10, 0);

        CompletableFuture<HttpStatus> first = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(started.await(5, TimeUnit.SECONDS));

        var refused = assertThrows(RequestRefusedException.class,
                () -> controller.scanPdf(file, false, true, from("10.0.0.2")));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refused.status());
        assertNotNull(refused.retryAfter());

        finish.countDown();
        assertEquals(HttpStatus.OK, first.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, scan(controller));
    }

    @Test
    void givesTheSlotBackBeforeTheAiAnswerArrives() throws Exception {
        CountDownLatch waitingOnAi = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(3).run();
            waitingOnAi.countDown();
            assertTrue(answer.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        }).thenReturn(new ScanResponse());
        ScanController controller = controllerWith(1, Duration.ZERO, 10, 0);

        CompletableFuture<HttpStatus> slow = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(waitingOnAi.await(5, TimeUnit.SECONDS));

        // Still waiting on the AI, yet another scan is accepted.
        assertEquals(HttpStatus.OK, scan(controller));

        answer.countDown();
        assertEquals(HttpStatus.OK, slow.get(5, TimeUnit.SECONDS));
        // Released once, not twice: only one scan fits at a time.
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(hold.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        });
        CompletableFuture<HttpStatus> third = CompletableFuture.supplyAsync(() -> scan(controller));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, scan(controller, "10.0.0.2"));
        hold.countDown();
        assertEquals(HttpStatus.OK, third.get(5, TimeUnit.SECONDS));
    }

    @Test
    void freesTheSlotWhenAScanFails() throws Exception {
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenThrow(new UnscannableFileException("bad file"))
                .thenReturn(new ScanResponse());
        ScanController controller = controllerWith(1, Duration.ZERO, 10, 0);

        assertEquals(HttpStatus.BAD_REQUEST, scan(controller));
        assertEquals(HttpStatus.OK, scan(controller));
    }

    @Test
    void refusesAtOnceWhenTheLineIsFull() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = holdScans(started);
        ScanController controller = controllerWith(1, Duration.ofSeconds(5), 1, 0);

        CompletableFuture<HttpStatus> running = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.1"));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        // The second address takes the only place in line
        CompletableFuture<HttpStatus> waiting = new CompletableFuture<>();
        Thread inLine = new Thread(() -> waiting.complete(scan(controller, "10.0.0.2")));
        inLine.start();
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (inLine.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < limit) {
            Thread.sleep(5);
        }

        long before = System.nanoTime();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, scan(controller, "10.0.0.3"));
        assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(2), "refused at once, not after waiting");

        finish.countDown();
        assertEquals(HttpStatus.OK, running.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, waiting.get(5, TimeUnit.SECONDS), "the one in line still gets its turn");
        assertEquals(HttpStatus.OK, scan(controller, "10.0.0.3"), "and its place is free again");
    }

    // ----- one scan per address at a time -----

    /** A scan that runs until the returned latch is counted down, signalling once it has started. */
    private CountDownLatch holdScans(CountDownLatch started) throws Exception {
        CountDownLatch finish = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        });
        return finish;
    }

    @Test
    void refusesASecondScanFromAnAddressWhoseFirstIsRunning() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = holdScans(started);
        // Room for two at once, so only the per-address rule can refuse it
        ScanController controller = controllerWith(2, Duration.ofSeconds(5), 10, 0);

        CompletableFuture<HttpStatus> first = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.1"));
        assertTrue(started.await(5, TimeUnit.SECONDS));

        var refused = assertThrows(RequestRefusedException.class,
                () -> controller.scanPdf(file, false, true, from("10.0.0.1")));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, refused.status());
        assertNotNull(refused.retryAfter());
        assertTrue(refused.getMessage().contains("already have a scan"), refused.getMessage());

        finish.countDown();
        assertEquals(HttpStatus.OK, first.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, scan(controller, "10.0.0.1"));
    }

    @Test
    void letsAnotherAddressScanMeanwhile() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = holdScans(started);
        ScanController controller = controllerWith(2, Duration.ofSeconds(5), 10, 0);

        CompletableFuture<HttpStatus> first = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.1"));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        CompletableFuture<HttpStatus> second = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.2"));

        finish.countDown();
        assertEquals(HttpStatus.OK, first.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, second.get(5, TimeUnit.SECONDS));
    }

    @Test
    void doesNotLetAnAddressQueueForASlotWhileItHoldsOne() throws Exception {
        // One address can't take every waiting place in line either
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = holdScans(started);
        ScanController controller = controllerWith(1, Duration.ofSeconds(5), 10, 0);

        CompletableFuture<HttpStatus> first = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.1"));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        long before = System.nanoTime();
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, scan(controller, "10.0.0.1"));
        assertTrue(System.nanoTime() - before < TimeUnit.SECONDS.toNanos(2), "refused at once, not after waiting");

        finish.countDown();
        assertEquals(HttpStatus.OK, first.get(5, TimeUnit.SECONDS));
    }

    @Test
    void freesTheAddressOnceTheAiCallIsAllThatRemains() throws Exception {
        CountDownLatch waitingOnAi = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any())).thenAnswer(call -> {
            call.<Runnable>getArgument(3).run();
            waitingOnAi.countDown();
            assertTrue(answer.await(5, TimeUnit.SECONDS));
            return new ScanResponse();
        }).thenReturn(new ScanResponse());
        ScanController controller = controllerWith(2, Duration.ZERO, 10, 0);

        CompletableFuture<HttpStatus> slow = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.1"));
        assertTrue(waitingOnAi.await(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, scan(controller, "10.0.0.1"));

        answer.countDown();
        assertEquals(HttpStatus.OK, slow.get(5, TimeUnit.SECONDS));
    }

    @Test
    void freesTheAddressWhenAScanFailsOrFindsTheServerBusy() throws Exception {
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenThrow(new UnscannableFileException("bad file"))
                .thenReturn(new ScanResponse());
        ScanController controller = controllerWith(1, Duration.ZERO, 10, 0);

        assertEquals(HttpStatus.BAD_REQUEST, scan(controller, "10.0.0.1"));
        assertEquals(HttpStatus.OK, scan(controller, "10.0.0.1"));

        // Busy: the only slot is taken by another address
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = holdScans(started);
        CompletableFuture<HttpStatus> other = CompletableFuture.supplyAsync(() -> scan(controller, "10.0.0.2"));
        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, scan(controller, "10.0.0.1"));
        finish.countDown();
        assertEquals(HttpStatus.OK, other.get(5, TimeUnit.SECONDS));
        assertEquals(HttpStatus.OK, scan(controller, "10.0.0.1"));
    }

    @Test
    void anAiAnalysisIsSpentOnlyWhenTheScanAsksForOne() throws Exception {
        // As the AI layer does: asks just before it would call Gemini
        java.util.List<Boolean> allowed = new java.util.ArrayList<>();
        org.mockito.stubbing.Answer<ScanResponse> askingForAi = call -> {
            allowed.add(call.<java.util.function.BooleanSupplier>getArgument(4).getAsBoolean());
            return new ScanResponse();
        };
        when(service.orchestrateScan(any(), anyBoolean(), anyBoolean(), any(), any()))
                .thenThrow(new UnscannableFileException("damaged"))
                .thenThrow(new IllegalStateException("our fault"))
                .thenAnswer(askingForAi);
        ScanController controller = controllerWith(1, Duration.ZERO, 10, 2);

        assertThrows(UnscannableFileException.class, () -> controller.scanPdf(file, true, true, from("10.0.0.3")));
        assertThrows(IllegalStateException.class, () -> controller.scanPdf(file, true, true, from("10.0.0.3")));
        for (int i = 0; i < 3; i++) {
            controller.scanPdf(file, true, true, from("10.0.0.3"));
        }
        controller.scanPdf(file, true, true, from("10.0.0.4"));

        // Two for the first address, whose failed scans cost nothing, and its own for the second
        assertEquals(java.util.List.of(true, true, false, true), allowed);
    }

    /** A request as the rate limiter leaves it, with the client's address resolved. */
    private static MockHttpServletRequest from(String address) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/scan");
        request.setAttribute(IpRateLimitingInterceptor.CLIENT_ADDRESS, address);
        return request;
    }

    private HttpStatus scan(ScanController controller) {
        return scan(controller, "10.0.0.9");
    }

    private HttpStatus scan(ScanController controller, String address) {
        try {
            return (HttpStatus) controller.scanPdf(file, false, true, from(address)).getStatusCode();
        } catch (RequestRefusedException e) {
            return e.status();
        } catch (UnscannableFileException e) {
            return HttpStatus.BAD_REQUEST;
        } catch (InterruptedException | java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}

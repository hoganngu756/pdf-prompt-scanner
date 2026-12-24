package com.promptscanner.backend.interceptor;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A refused scan must be refused before its upload is read. Spring parses a
 * multipart body before any interceptor runs unless told to wait, so the rate
 * limit used to let every refused client send its whole file first.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.scan.rate-limit-rpm=0",
        "app.scan.trusted-proxy-count=0"
})
@ActiveProfiles("test")
class RateLimitBeforeUploadTest {

    @LocalServerPort
    private int port;

    @Test
    void refusesAScanBeforeTheUploadArrives() throws Exception {
        String boundary = "----boundary";
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"big.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n";
        try (Socket socket = new Socket("localhost", port)) {
            // Announces 9 MB, sends only the start, and waits: a server that
            // reads the body first never answers.
            socket.setSoTimeout(5_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /api/scan HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Content-Type: multipart/form-data; boundary=" + boundary + "\r\n"
                    + "Content-Length: 9000000\r\n\r\n"
                    + head + "%PDF-1.7\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String status = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();

            assertTrue(status != null && status.startsWith("HTTP/1.1 429"), "got: " + status);
        }
    }
}

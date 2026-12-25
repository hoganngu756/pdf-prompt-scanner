package com.promptscanner.backend.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SecurityHeadersFilterTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void everyResponseIsProtected() throws Exception {
        byte[] pdf = new ClassPathResource("pdf/injected.pdf").getContentAsByteArray();
        expectProtected(multipart("/api/scan")
                .file(new MockMultipartFile("file", "a.pdf", "application/pdf", pdf)).param("useLLM", "false"), 200);
        expectProtected(multipart("/api/scan")
                .file(new MockMultipartFile("file", "a.pdf", "application/pdf", "not a PDF".getBytes())), 400);
        expectProtected(get("/api/rules"), 200);
        expectProtected(get("/api/nothing-here"), 404);
        expectProtected(delete("/api/rules"), 405);
    }

    private void expectProtected(RequestBuilder request, int status) throws Exception {
        mockMvc.perform(request)
                .andExpect(status().is(status))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));
    }
}

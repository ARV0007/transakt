package com.transakt.transakt;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Ways round the anonymous rate limits that worked before the December 2026 audit. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Transactional
@TestPropertySource(properties = {"ratelimit.login-attempts-per-minute=3", "ratelimit.signups-per-minute=3"})
class RateLimitBypassTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void flushRedis() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    private int login(String rawPath, String cloudflareIp) throws Exception {
        var request = post(URI.create(rawPath)).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("email", "nobody@shop.com", "password", "guess")));
        if (cloudflareIp != null) {
            request.header("CF-Connecting-IP", cloudflareIp);
        }
        return mockMvc.perform(request).andReturn().getResponse().getStatus();
    }

    /** %6C is "l". Spring MVC decodes it and serves the login; the filter compared the raw text. */
    @Test
    void percentEncodingThePathDoesNotSkipTheLoginLimit() throws Exception {
        int last = 0;
        for (int i = 0; i < 4; i++) {
            last = login("/api/v1/auth/%6Cogin", null);
        }
        org.assertj.core.api.Assertions.assertThat(last).isEqualTo(429);
    }

    /** With no Cloudflare in front, the header is just something the caller typed. */
    @Test
    void aForgedCloudflareHeaderDoesNotSkipTheLoginLimit() throws Exception {
        int last = 0;
        for (int i = 0; i < 4; i++) {
            last = login("/api/v1/auth/login", "203.0.113." + i);
        }
        org.assertj.core.api.Assertions.assertThat(last).isEqualTo(429);
    }

    /** Signup is open and runs BCrypt, so unlimited signups are unlimited CPU. */
    @Test
    void signupsFromOneAddressAreLimited() throws Exception {
        for (int i = 0; i < 4; i++) {
            mockMvc.perform(post("/api/v1/merchants").contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "Shop",
                                    "email", "bulk" + i + "@shop.com", "password", "hunter2"))))
                    .andExpect(status().is(i < 3 ? 200 : 429));
        }
    }
}

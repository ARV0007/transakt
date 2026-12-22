package com.transakt.transakt.auth;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String SECRET = "a-private-secret-of-at-least-32-characters";

    @Test
    void refusesToStartWithTheSecretFromThePublicRepository() {
        assertThatThrownBy(() -> new JwtService(JwtService.PUBLISHED_DEV_SECRET, 1000))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void withNoSecretEveryRunGetsItsOwnKey() {
        JwtService first = new JwtService("", 60_000);
        String token = first.generateToken("a@shop.com", "m1", "ADMIN");
        assertThat(first.extractRole(token)).isEqualTo("ADMIN");
        assertThatThrownBy(() -> new JwtService("", 60_000).extractRole(token)).isInstanceOf(JwtException.class);
    }

    /** Right key, wrong purpose: a token some other system signed is not a Transakt login. */
    @Test
    void refusesATokenThatWasNotIssuedByAndForTransakt() {
        String foreign = Jwts.builder().subject("a@shop.com").claim("role", "ADMIN").claim("merchantId", "m1")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertThatThrownBy(() -> new JwtService(SECRET, 60_000).extractRole(foreign)).isInstanceOf(JwtException.class);
    }

    @Test
    void refusesAnUnsignedToken() {
        String none = Jwts.builder().subject("a@shop.com").claim("role", "ADMIN").compact();
        assertThatThrownBy(() -> new JwtService(SECRET, 60_000).extractRole(none)).isInstanceOf(JwtException.class);
    }
}

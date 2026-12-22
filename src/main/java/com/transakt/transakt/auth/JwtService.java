package com.transakt.transakt.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Slf4j
@Service
public class JwtService {

    private final SecretKey key;
    private final long expirationMs;

    /**
     * The default this project used to ship with. It is in the public git history, so
     * anyone can sign an ADMIN token with it: refused outright, wherever it comes from.
     */
    static final String PUBLISHED_DEV_SECRET = "transakt-dev-secret-key-change-me-min-32-chars";

    static final String ISSUER = "transakt";
    static final String AUDIENCE = "transakt-api";

    public JwtService(@Value("${jwt.secret:}") String secret,
                      @Value("${jwt.expiration-ms}") long expirationMs) {
        if (PUBLISHED_DEV_SECRET.equals(secret)) {
            throw new IllegalStateException("JWT_SECRET is the old default from the public repository, which anyone "
                    + "can sign tokens with. Set a private one: openssl rand -base64 48");
        }
        if (secret == null || secret.isBlank()) {
            // Safe on a laptop, and safe if a deploy forgets the variable: nobody can know
            // the key. The cost is that a restart signs everybody out.
            log.warn("JWT_SECRET is not set - using a random key for this run. Logins will not survive a restart.");
            this.key = Jwts.SIG.HS256.key().build();
        } else {
            this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
        }
        this.expirationMs = expirationMs;
    }

    public String generateToken(String email, String merchantId, String role) {
        Date now = new Date();
        return Jwts.builder()
                .issuer(ISSUER)
                .audience().add(AUDIENCE).and()
                .subject(email)
                .claim("merchantId", merchantId)
                .claim("role", role)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + expirationMs))
                .signWith(key)
                .compact();
    }

    public String extractEmail(String token) {
        return parseClaims(token).getSubject();
    }

    public String extractRole(String token) {
        return parseClaims(token).get("role", String.class);
    }

    public String extractMerchantId(String token) {
        return parseClaims(token).get("merchantId", String.class);
    }


    private Claims parseClaims(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .requireIssuer(ISSUER)
                .requireAudience(AUDIENCE)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
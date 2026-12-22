package com.transakt.transakt.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * Signs webhook bodies, the way Stripe does: X-Transakt-Signature: t=(unix seconds),v1=(hex).
 *
 * A merchant's webhook URL is only an address. Anyone who learns it can POST "payment
 * CAPTURED" to it, and a shop that believes that ships goods nobody paid for.
 *
 * The key is the SHA-256 of the merchant's API key, in lowercase hex. Transakt stores
 * exactly that and the merchant can compute it, so there is no second secret to hand out.
 * To verify: HMAC-SHA256(key = sha256hex(apiKey), message = t + "." + rawBody), compare in
 * constant time, and refuse a t more than five minutes old so a captured call cannot be replayed.
 */
public final class WebhookSignature {

    public static final String HEADER = "X-Transakt-Signature";

    private WebhookSignature() {
    }

    public static String header(String payload, String apiKeyHash, long epochSeconds) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(apiKeyHash.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sum = mac.doFinal((epochSeconds + "." + payload).getBytes(StandardCharsets.UTF_8));
            return "t=" + epochSeconds + ",v1=" + HexFormat.of().formatHex(sum);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}

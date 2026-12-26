package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Checks {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}. */
@Component
class WebhookSignature {

    static final String HEADER = "X-Signature";
    private static final String ALGORITHM = "HmacSHA256";
    private static final Pattern FORMAT = Pattern.compile("t=(\\d{1,12}),\\s*v1=([0-9a-fA-F]{64})");

    private final PaymentProperties properties;
    private final Clock clock;

    WebhookSignature(PaymentProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    /** Takes the bytes exactly as received. Parsing and rewriting the JSON could change them. */
    void check(String header, byte[] body) {
        var match = FORMAT.matcher(header == null ? "" : header.trim());
        if (!match.matches()) {
            throw invalid();
        }
        var expected = sign(match.group(1), body);
        var actual = HexFormat.of().parseHex(match.group(2));
        // Takes the same time wherever the values differ, so the answer's timing gives nothing away.
        if (!MessageDigest.isEqual(expected, actual)) {
            throw invalid();
        }
        var age = Math.abs(clock.instant().getEpochSecond() - Long.parseLong(match.group(1)));
        if (age > properties.webhookTolerance().toSeconds()) {
            throw invalid();
        }
    }

    /** The header a sender adds. Only the mock provider sends webhooks. */
    String header(byte[] body) {
        var now = String.valueOf(clock.instant().getEpochSecond());
        return "t=" + now + ",v1=" + HexFormat.of().formatHex(sign(now, body));
    }

    private byte[] sign(String timestamp, byte[] body) {
        try {
            // A Mac is not safe to share between threads, so each check makes its own.
            var mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(properties.webhookSecret().getBytes(StandardCharsets.UTF_8), ALGORITHM));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid_signature",
                "X-Signature is missing, wrong or too old");
    }
}

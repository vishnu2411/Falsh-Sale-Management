package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class PaymentWebhookController {

    // The brief does not define the body, so accept the usual words for each result.
    private static final Set<String> SUCCEEDED = Set.of("succeeded", "success", "paid", "completed");
    private static final Set<String> FAILED = Set.of("failed", "failure", "declined");

    private record PaymentResult(String orderId, String status) {
    }

    record Received(boolean received) {
    }

    private final WebhookSignature signature;
    private final JsonMapper json;
    private final Orders orders;

    PaymentWebhookController(WebhookSignature signature, JsonMapper json, Orders orders) {
        this.signature = signature;
        this.json = json;
        this.orders = orders;
    }

    /** Answers 200 only after the result is saved. The provider sends it again after any other answer. */
    @PostMapping("/api/payments/webhook")
    Received receive(@RequestHeader(name = "X-Signature", required = false) String header,
                     @RequestBody(required = false) byte[] sent) {
        var body = sent == null ? new byte[0] : sent;
        signature.check(header, body);
        var result = parse(body);
        var paid = SUCCEEDED.contains(result.status());
        var known = OrderController.uuid(result.orderId())
                .map(id -> paid ? orders.paid(id) : orders.paymentFailed(id)).orElse(false);
        if (!known) {
            throw ApiException.notFound("Order");
        }
        return new Received(true);
    }

    private PaymentResult parse(byte[] body) {
        PaymentResult result = null;
        try {
            result = json.readValue(body, PaymentResult.class);
        } catch (JacksonException e) {
            // Falls through to the same answer as a missing field.
        }
        if (result == null || result.orderId() == null || result.status() == null
                || !(SUCCEEDED.contains(result.status()) || FAILED.contains(result.status()))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "order_id and status ('succeeded' or 'failed') are required");
        }
        return result;
    }
}

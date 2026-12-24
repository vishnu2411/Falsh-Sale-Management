package com.flashsale.checkout;

import com.flashsale.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class PaymentWebhookController {

    enum Status { succeeded, failed }

    record PaymentResult(String eventId, String orderId, String paymentId, Status status) {
    }

    private final WebhookSignature signature;
    private final JsonMapper json;

    PaymentWebhookController(WebhookSignature signature, JsonMapper json) {
        this.signature = signature;
        this.json = json;
    }

    @PostMapping("/api/payments/webhook")
    void receive(@RequestHeader(name = "X-Signature", required = false) String header,
                 @RequestBody(required = false) byte[] sent) {
        var body = sent == null ? new byte[0] : sent;
        signature.check(header, body);
        parse(body);
        throw ApiException.notBuiltYet("handling payment results", 4);
    }

    private PaymentResult parse(byte[] body) {
        PaymentResult result = null;
        try {
            result = json.readValue(body, PaymentResult.class);
        } catch (JacksonException e) {
            // Falls through to the same answer as a missing field.
        }
        if (result == null || result.eventId() == null || result.orderId() == null || result.status() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "invalid_request",
                    "event_id, order_id and status ('succeeded' or 'failed') are required");
        }
        return result;
    }
}

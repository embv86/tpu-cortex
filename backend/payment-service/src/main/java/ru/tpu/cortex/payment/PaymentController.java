package ru.tpu.cortex.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PaymentController {
    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);

    @PostMapping("/api/v1/payments")
    PaymentResponse approve(@Valid @RequestBody PaymentRequest request) {
        log.debug("Payment approved");
        return new PaymentResponse(request.orderId(), "approved");
    }

    record PaymentRequest(
            @JsonProperty("order_id") @NotBlank String orderId,
            @JsonProperty("amount_minor") @NotNull Long amountMinor,
            @NotBlank String currency) {}

    record PaymentResponse(@JsonProperty("order_id") String orderId, String status) {}
}

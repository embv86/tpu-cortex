package ru.tpu.cortex.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PaymentController {
    @PostMapping("/api/v1/payments")
    PaymentResponse approve(@Valid @RequestBody PaymentRequest request) {
        return new PaymentResponse(request.orderId(), "approved");
    }

    record PaymentRequest(
            @JsonProperty("order_id") @NotBlank String orderId,
            @JsonProperty("amount_minor") @NotNull Long amountMinor,
            @NotBlank String currency) {}

    record PaymentResponse(@JsonProperty("order_id") String orderId, String status) {}
}

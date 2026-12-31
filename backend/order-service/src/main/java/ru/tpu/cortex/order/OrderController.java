package ru.tpu.cortex.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class OrderController {
    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    private final PaymentClient payment;
    private final String podUid;

    OrderController(PaymentClient payment, @Value("${cortex.order.pod-uid}") String podUid) {
        if (podUid.isBlank()) {
            throw new IllegalArgumentException("ORDER_POD_UID must be set");
        }
        this.payment = payment;
        this.podUid = podUid;
    }

    @PostMapping("/api/v1/orders")
    OrderResponse pay(@Valid @RequestBody OrderRequest request,
                      @RequestHeader(name = "traceparent", required = false) String traceparent) {
        payment.approve(request, traceparent);
        log.debug("Order marked paid");
        return new OrderResponse(request.orderId(), "paid", podUid);
    }

    record OrderRequest(
            @JsonProperty("order_id") @NotBlank String orderId,
            @JsonProperty("amount_minor") @NotNull Long amountMinor,
            @NotBlank String currency) {}

    record OrderResponse(
            @JsonProperty("order_id") String orderId,
            String status,
            @JsonProperty("order_pod_uid") String orderPodUid) {}
}

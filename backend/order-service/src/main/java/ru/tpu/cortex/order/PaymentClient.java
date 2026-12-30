package ru.tpu.cortex.order;

import java.net.SocketTimeoutException;
import java.time.Duration;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ConnectionRequestTimeoutException;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@Component
class PaymentClient {
    private final RestClient client;

    PaymentClient(RestClient.Builder builder, HttpComponentsClientHttpRequestFactory paymentRequestFactory,
                  @Value("${cortex.payment.base-url}") String baseUrl) {
        client = builder.baseUrl(baseUrl).requestFactory(paymentRequestFactory).build();
    }

    void approve(OrderController.OrderRequest order, String traceparent) {
        PaymentResponse response;
        try {
            response = client.post()
                    .uri("/api/v1/payments")
                    .contentType(MediaType.APPLICATION_JSON)
                    .headers(headers -> {
                        if (traceparent != null) {
                            headers.set("traceparent", traceparent);
                        }
                    })
                    .body(order)
                    .retrieve()
                    .onStatus(status -> status.value() != 200, (request, result) -> {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Payment rejected the request");
                    })
                    .body(PaymentResponse.class);
        } catch (RestClientException | HttpMessageConversionException exception) {
            if (exception.contains(SocketTimeoutException.class)
                    || exception.contains(ConnectionRequestTimeoutException.class)) {
                throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Payment timed out");
            }
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Payment request failed");
        }

        if (response == null || !"approved".equals(response.status()) || !order.orderId().equals(response.orderId())) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Payment did not approve this order");
        }
    }

    record PaymentResponse(@JsonProperty("order_id") String orderId, String status) {}
}

@Configuration(proxyBeanMethods = false)
class PaymentHttpConfiguration {
    @Bean
    HttpComponentsClientHttpRequestFactory paymentRequestFactory(
            @Value("${cortex.payment.timeout}") Duration timeout) {
        if (timeout.toMillis() <= 0) {
            throw new IllegalArgumentException("PAYMENT_TIMEOUT must be at least 1 ms");
        }
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(timeout.toMillis()))
                        .build())
                .build();
        var client = HttpClients.custom()
                .setConnectionManager(connections)
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build();
        var factory = new HttpComponentsClientHttpRequestFactory(client);
        factory.setConnectionRequestTimeout(timeout);
        factory.setReadTimeout(timeout);
        return factory;
    }
}

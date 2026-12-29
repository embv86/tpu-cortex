package ru.tpu.cortex.gateway;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayProperties.class)
class OrderGatewayRoute {
    private static final String SELECTED_POD = "X-Cortex-Selected-Pod";
    private static final byte[] NO_ENDPOINT = "{\"reason\":\"no_ready_endpoint\"}".getBytes(StandardCharsets.UTF_8);

    @Bean
    RouteLocator orderRoute(RouteLocatorBuilder routes, OrderReplicaSelector selector) {
        return routes.routes()
                .route("orders", route -> route.path("/api/v1/orders").and().method(HttpMethod.POST)
                        .filters(filters -> filters
                                .filter(this::trackReservation, NettyWriteResponseFilter.WRITE_RESPONSE_FILTER_ORDER - 1)
                                .filter((exchange, chain) -> forward(exchange, chain, selector),
                                        RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1))
                        // The second filter replaces this origin before Netty opens a connection.
                        .uri("http://localhost"))
                .build();
    }

    @Bean
    HttpClientCustomizer singleAttempt() {
        return client -> client.disableRetry(true).followRedirect(false);
    }

    private Mono<Void> trackReservation(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Keep the reservation until Netty has finished writing the response, including cancellation.
        return Mono.using(RequestReservation::new,
                request -> chain.filter(exchange).contextWrite(context -> context.put(RequestReservation.class, request)),
                RequestReservation::close);
    }

    private Mono<Void> forward(ServerWebExchange exchange, GatewayFilterChain chain, OrderReplicaSelector selector) {
        return Mono.deferContextual(context -> {
            var request = context.<RequestReservation>get(RequestReservation.class);
            var replica = request.reserve(selector);
            if (replica == null) {
                var response = exchange.getResponse();
                response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return response.writeWith(Mono.just(response.bufferFactory().wrap(NO_ENDPOINT)));
            }

            var upstream = UriComponentsBuilder.fromUri(exchange.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR))
                    .host(replica.origin().getHost())
                    .port(replica.origin().getPort())
                    .build(true)
                    .toUri();
            exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, upstream);
            exchange.getResponse().beforeCommit(() -> {
                exchange.getResponse().getHeaders().set(SELECTED_POD, replica.uid());
                return Mono.empty();
            });
            var sanitized = exchange.getRequest().mutate().headers(headers -> headers.remove(SELECTED_POD)).build();
            return chain.filter(exchange.mutate().request(sanitized).build())
                    .onErrorMap(ConnectTimeoutException.class, error ->
                            new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Order connection timed out", error))
                    .onErrorMap(ReadTimeoutException.class, error ->
                            new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Order response timed out", error))
                    .onErrorMap(SocketTimeoutException.class, error ->
                            new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Order connection timed out", error))
                    .onErrorMap(IOException.class, error ->
                            new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Order is unavailable", error));
        });
    }

    private static final class RequestReservation implements AutoCloseable {
        private boolean closed;
        private OrderReplicaSelector.Reservation reservation;

        synchronized OrderReplica reserve(OrderReplicaSelector selector) {
            if (closed) {
                return null;
            }
            reservation = selector.reserve();
            return reservation == null ? null : reservation.replica();
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (reservation != null) {
                reservation.close();
                reservation = null;
            }
        }
    }
}

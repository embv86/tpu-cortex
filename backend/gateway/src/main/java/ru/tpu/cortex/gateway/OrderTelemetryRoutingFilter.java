package ru.tpu.cortex.gateway;

import java.util.List;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.web.server.ServerWebExchange;
import reactor.netty.NettyPipeline;
import reactor.netty.http.client.HttpClient;

final class OrderTelemetryRoutingFilter extends NettyRoutingFilter {
    static final String ATTEMPT_ATTRIBUTE = OrderTelemetryRoutingFilter.class.getName() + ".attempt";
    private static final String FIRST_BYTE = OrderTelemetryRoutingFilter.class.getName() + ".firstByte";
    private static final String RESPONSE = OrderTelemetryRoutingFilter.class.getName() + ".response";

    OrderTelemetryRoutingFilter(HttpClient client, ObjectProvider<List<HttpHeadersFilter>> headerFilters,
                                HttpClientProperties properties) {
        super(client, headerFilters, properties);
    }

    @Override
    protected HttpClient getHttpClient(Route route, ServerWebExchange exchange) {
        var client = super.getHttpClient(route, exchange);
        OrderAttemptRecorder.Attempt attempt = exchange.getAttribute(ATTEMPT_ATTRIBUTE);
        if (attempt == null) {
            return client;
        }
        return client.doOnRequest((request, connection) -> {
            long measurement = attempt.startMeasuringWork();
            var pipeline = connection.channel().pipeline();
            // Remove observers left on a reused connection after an incomplete exchange.
            if (pipeline.get(FIRST_BYTE) != null) {
                pipeline.remove(FIRST_BYTE);
            }
            if (pipeline.get(RESPONSE) != null) {
                pipeline.remove(RESPONSE);
            }
            pipeline.addBefore(NettyPipeline.HttpCodec, FIRST_BYTE, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext context, Object message) {
                    if (message instanceof ByteBuf bytes && bytes.isReadable()) {
                        attempt.firstByte();
                        context.pipeline().remove(this);
                    }
                    context.fireChannelRead(message);
                }
            });
            pipeline.addAfter(NettyPipeline.HttpCodec, RESPONSE, new DecodedResponse(attempt));
            attempt.addWork(measurement);
        });
    }

    private static final class DecodedResponse extends ChannelInboundHandlerAdapter {
        private final OrderAttemptRecorder.Attempt attempt;
        private boolean finalResponse;

        private DecodedResponse(OrderAttemptRecorder.Attempt attempt) {
            this.attempt = attempt;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            if (message instanceof HttpResponse headers && headers.decoderResult().isSuccess()) {
                int status = headers.status().code();
                finalResponse = status >= 200 || status == 101;
                if (finalResponse) {
                    attempt.headers(status);
                }
            }
            // A terminal signal from the reactive bridge can also follow cancellation.
            // Only the HTTP decoder can confirm that the upstream body was complete.
            if (finalResponse && message instanceof LastHttpContent end && end.decoderResult().isSuccess()) {
                attempt.finish(null);
                context.pipeline().remove(this);
            }
            context.fireChannelRead(message);
        }
    }
}

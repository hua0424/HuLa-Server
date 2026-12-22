package io.huaaichat.v2.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.v2.api.ChatRoutes;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.Map;

@Component
public class WebSocketListener implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(WebSocketListener.class);
    private final int port;
    private final ChatRoutes routes;
    private final ObjectMapper json;
    private DefaultEventExecutorGroup authWorkers;
    private EventLoopGroup acceptors;
    private EventLoopGroup connections;
    private volatile Channel listener;

    WebSocketListener(@Value("${aichat.ws.port}") int port, ChatRoutes routes, ObjectMapper json) {
        this.port = port;
        this.routes = routes;
        this.json = json;
    }

    @Override
    public void start() {
        routes.start();
        authWorkers = new DefaultEventExecutorGroup(4);
        acceptors = new NioEventLoopGroup(1);
        connections = new NioEventLoopGroup(2);
        try {
            listener = new ServerBootstrap()
                    .group(acceptors, connections)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(new IdleStateHandler(90, 0, 0),
                                    new HttpServerCodec(), new HttpObjectAggregator(8192), new UpgradeRoute());
                        }
                    })
                    .bind(port).syncUninterruptibly().channel();
            LOG.info("Netty WebSocket listener bound on port {}", port);
        } catch (RuntimeException failure) {
            stop();
            throw failure;
        }
    }

    @EventListener
    @Order(0)
    public void stopAdmission(ContextClosedEvent event) {
        AvailabilityChangeEvent.publish(event.getApplicationContext(), ReadinessState.REFUSING_TRAFFIC);
        routes.drain();
    }

    @Override
    public void stop() {
        Channel channel = listener;
        listener = null;
        if (channel != null) {
            channel.close().syncUninterruptibly();
        }
        routes.drain();
        connections.forEach(loop -> loop.submit(() -> {}).syncUninterruptibly());
        var acceptingStopped = acceptors.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        var connectionsStopped = connections.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        acceptingStopped.syncUninterruptibly();
        connectionsStopped.syncUninterruptibly();
        authWorkers.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
    }

    @Override
    public boolean isRunning() {
        Channel channel = listener;
        return channel != null && channel.isActive();
    }

    public boolean acceptsConnections() {
        return isRunning() && !routes.isDraining();
    }

    private class UpgradeRoute extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
            if (routes.isDraining()) {
                reject(context, HttpResponseStatus.SERVICE_UNAVAILABLE);
                return;
            }
            String path = request.uri();
            if (!path.equals("/ws/chat") && !path.equals("/ws/plugin")) {
                reject(context, HttpResponseStatus.NOT_FOUND);
                return;
            }
            if (!HttpMethod.GET.equals(request.method())
                    || !request.headers().containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true)) {
                reject(context, HttpResponseStatus.UPGRADE_REQUIRED);
                return;
            }
            // Each channel installs only the protocol handler for the route it matched.
            context.pipeline().addAfter(context.name(), "protocol", new WebSocketServerProtocolHandler(path, null, false, path.equals("/ws/plugin") ? 2_097_152 : 65_536));
            context.pipeline().addLast(authWorkers, "authentication",
                    new Authentication(path, request.headers().get(HttpHeaderNames.ORIGIN)));
            context.fireChannelRead(request.retain());
            context.pipeline().remove(this);
        }

        private void reject(ChannelHandlerContext context, HttpResponseStatus status) {
            context.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status))
                    .addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext context, Object event) {
            if (event instanceof IdleStateEvent) {
                context.close();
            } else {
                context.fireUserEventTriggered(event);
            }
        }
    }

    final class Authentication extends SimpleChannelInboundHandler<WebSocketFrame> {
        private final String path;
        private final String origin;
        private ChatRoutes.Connection connection;
        private volatile boolean failed;
        private volatile boolean authenticated;
        private long deadline;

        Authentication(String path, String origin) {
            this.path = path;
            this.origin = origin;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, WebSocketFrame frame) {
            if (failed) return;
            if (authenticated) {
                onAuthenticatedFrame(context, frame);
                return;
            }
            try {
                var envelope = decode(frame);
                if (!"ws.auth".equals(envelope.path("type").textValue())
                        || System.nanoTime() >= deadline) {
                    fail(context);
                    return;
                }
                String ticket = envelope.path("payload").path("ticket").textValue();
                connection = path.equals("/ws/chat") ? routes.authenticate(ticket, origin, context.channel())
                        : routes.authenticate(ticket, origin, context.channel(), "plugin");
                if (connection == null || failed || System.nanoTime() >= deadline) {
                    fail(context);
                    return;
                }
                ready();
            } catch (Exception failure) {
                fail(context);
            }
        }

        private com.fasterxml.jackson.databind.JsonNode decode(WebSocketFrame frame) throws java.io.IOException {
            if (!(frame instanceof TextWebSocketFrame text)) throw new IllegalArgumentException();
            var envelope = json.readTree(text.text());
            if (envelope == null || !envelope.path("v").isIntegralNumber() || envelope.path("v").asInt() != 2) {
                throw new IllegalArgumentException();
            }
            return envelope;
        }

        private void onAuthenticatedFrame(ChannelHandlerContext context, WebSocketFrame frame) {
            try {
                var envelope = decode(frame);
                if (path.equals("/ws/plugin") && routes.pluginFrame(connection, envelope)) return;
                if (!"ws.ping".equals(envelope.path("type").textValue()) || !envelope.path("payload").isObject()) {
                    closeFrame(context, "INVALID_ARGUMENT", 1008);
                    return;
                }
                if (routes.heartbeat(connection)) routes.write(context.channel(), "ws.pong", Map.of());
            } catch (IllegalArgumentException | java.io.IOException invalid) {
                closeFrame(context, "INVALID_ARGUMENT", 1008);
            } catch (RuntimeException unavailable) {
                closeFrame(context, "ROUTE_UNCERTAIN", 1011);
            }
        }

        private synchronized void ready() {
            if (failed) return;
            authenticated = true;
            routes.ready(connection);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext context, Object event) {
            if (event instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                context.channel().eventLoop().schedule(() -> {
                    timeout(context);
                }, 5, TimeUnit.SECONDS);
            } else if (event instanceof IdleStateEvent) {
                context.close();
            } else {
                context.fireUserEventTriggered(event);
            }
        }

        private synchronized void timeout(ChannelHandlerContext context) {
            if (!authenticated && context.channel().isActive()) fail(context);
        }

        private synchronized void fail(ChannelHandlerContext context) {
            if (failed) return;
            closeFrame(context, "WS_AUTH_FAILED", 1008);
        }

        private void closeFrame(ChannelHandlerContext context, String code, int closeCode) {
            failed = true;
            if (context.channel().isWritable()) {
                routes.write(context.channel(), "ws.error", Map.of("code", code, "message", code, "fatal", true));
            }
            context.writeAndFlush(new CloseWebSocketFrame(closeCode, code)).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            routes.remove(connection);
            context.fireChannelInactive();
        }
    }
}

package io.huaaichat.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.WriteBufferWaterMark;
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
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnRole(AichatRole.GATEWAY)
public class WebSocketListener implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(WebSocketListener.class);
    // Must stop before Spring Boot 3.4 WebServerGracefulShutdownLifecycle (DEFAULT_PHASE - 1024 = 2147482623)
    // and before LettuceConnectionFactory (phase = 0) so readiness, /internal/v2/ws/deliver-batch, and Redis DEL remain available.
    static final int SHUTDOWN_PHASE = SmartLifecycle.DEFAULT_PHASE;
    static final long DEFAULT_DRAIN_POLL_INTERVAL_MS = 500L;
    public static final int WRITE_BUFFER_LOW_WATER_MARK = 256 * 1024;
    public static final int WRITE_BUFFER_HIGH_WATER_MARK = 512 * 1024;
    static final WriteBufferWaterMark WS_WRITE_BUFFER_WATER_MARK =
            new WriteBufferWaterMark(WRITE_BUFFER_LOW_WATER_MARK, WRITE_BUFFER_HIGH_WATER_MARK);

    private final int port;
    private final WsConnectionHub hub;
    private final CoreWsCallbackPort coreCallback;
    private final ObjectMapper json;
    private final PodLeaseHeartbeat podLeaseHeartbeat;
    private final ApplicationEventPublisher events;
    private final long preWaitMs;
    private final long drainMaxMs;
    private final long pollIntervalMs;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile ExecutorService wsWorkers;
    private EventLoopGroup acceptors;
    private EventLoopGroup connections;
    private volatile Channel listener;

    @Autowired
    WebSocketListener(@Value("${aichat.ws.port}") int port,
                      WsConnectionHub hub,
                      CoreWsCallbackPort coreCallback,
                      ObjectMapper json,
                      PodLeaseHeartbeat podLeaseHeartbeat,
                      ApplicationEventPublisher events,
                      @Value("${aichat.ws.drain.pre-wait-ms:5000}") long preWaitMs,
                      @Value("${aichat.ws.drain.max-ms:15000}") long drainMaxMs) {
        this(port, hub, coreCallback, json, podLeaseHeartbeat, events, preWaitMs, drainMaxMs, DEFAULT_DRAIN_POLL_INTERVAL_MS);
    }

    public WebSocketListener(int port, WsConnectionHub hub, CoreWsCallbackPort coreCallback, ObjectMapper json,
                             PodLeaseHeartbeat podLeaseHeartbeat, ApplicationEventPublisher events,
                             long preWaitMs, long drainMaxMs, long pollIntervalMs) {
        this.port = port;
        this.hub = hub;
        this.coreCallback = coreCallback;
        this.json = json;
        this.podLeaseHeartbeat = podLeaseHeartbeat;
        this.events = events;
        this.preWaitMs = Math.max(0L, preWaitMs);
        this.drainMaxMs = Math.max(0L, drainMaxMs);
        this.pollIntervalMs = Math.max(1L, pollIntervalMs);
    }

    WebSocketListener(int port, WsConnectionHub hub, CoreWsCallbackPort coreCallback, ObjectMapper json) {
        this(port, hub, coreCallback, json, null, null, 0L, 0L, DEFAULT_DRAIN_POLL_INTERVAL_MS);
    }

    @Override
    public int getPhase() {
        return SHUTDOWN_PHASE;
    }

    @Override
    public void start() {
        stopped.set(false);
        hub.start();
        wsWorkers = Executors.newVirtualThreadPerTaskExecutor();
        acceptors = new NioEventLoopGroup(1);
        connections = new NioEventLoopGroup(2);
        try {
            listener = new ServerBootstrap()
                    .group(acceptors, connections)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WS_WRITE_BUFFER_WATER_MARK)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(new IdleStateHandler(90, 0, 0),
                                    new HttpServerCodec(), new HttpObjectAggregator(8192), new UpgradeRoute());
                        }
                    })
                    .bind(port).syncUninterruptibly().channel();
            LOG.info("Netty WebSocket listener bound on port {}", port);
            if (podLeaseHeartbeat != null) {
                podLeaseHeartbeat.start();
            }
        } catch (RuntimeException failure) {
            if (podLeaseHeartbeat != null) {
                podLeaseHeartbeat.stopRenewal();
            }
            closeNetty();
            throw failure;
        }
    }

    @Override
    public void stop() {
        if (!stopped.compareAndSet(false, true)) return;
        boolean interrupted = false;
        try {
            if (events != null) {
                AvailabilityChangeEvent.publish(events, this, ReadinessState.REFUSING_TRAFFIC);
            }
            hub.beginDrain();
            if (podLeaseHeartbeat != null) {
                podLeaseHeartbeat.stopRenewal();
            }
            int initialConnections = hub.activeConnectionCount();
            LOG.info("WS graceful drain started: readiness=REFUSING_TRAFFIC draining=true activeConnections={} preWaitMs={} drainMaxMs={}",
                    initialConnections, preWaitMs, drainMaxMs);

            if (preWaitMs > 0 && !sleepQuietly(preWaitMs)) {
                interrupted = true;
            }

            int notified = hub.broadcastDrainingReconnect();
            LOG.info("WS graceful drain broadcasted ws.reconnect(SERVER_DRAINING) notifiedConnections={}", notified);

            long drainStartNanos = System.nanoTime();
            long deadlineNanos = drainStartNanos + TimeUnit.MILLISECONDS.toNanos(drainMaxMs);
            int remaining = hub.activeConnectionCount();
            while (remaining > 0 && !interrupted) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    break;
                }
                long waitMs = Math.min(pollIntervalMs, Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L));
                if (!sleepQuietly(waitMs)) {
                    interrupted = true;
                    break;
                }
                remaining = hub.activeConnectionCount();
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - drainStartNanos);

            if (remaining > 0) {
                int forceClosed = hub.forceCloseRemainingConnections();
                LOG.info("WS graceful drain timeout: force-closed remaining connections with 1001 count={} elapsedMs={}",
                        forceClosed, elapsedMs);
            } else {
                LOG.info("WS graceful drain completed early: activeConnections=0 elapsedMs={}", elapsedMs);
            }

            if (podLeaseHeartbeat != null) {
                podLeaseHeartbeat.deleteLease();
            }
            closeNetty();
            LOG.info("WS graceful drain finished: Netty closed");
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void closeNetty() {
        Channel channel = listener;
        listener = null;
        if (channel != null) {
            channel.close().syncUninterruptibly();
        }
        if (connections != null) {
            connections.forEach(loop -> loop.submit(() -> {}).syncUninterruptibly());
        }
        var acceptingStopped = acceptors != null ? acceptors.shutdownGracefully(0, 2, TimeUnit.SECONDS) : null;
        var connectionsStopped = connections != null ? connections.shutdownGracefully(0, 2, TimeUnit.SECONDS) : null;
        if (acceptingStopped != null) {
            acceptingStopped.syncUninterruptibly();
        }
        if (connectionsStopped != null) {
            connectionsStopped.syncUninterruptibly();
        }
        ExecutorService workers = wsWorkers;
        wsWorkers = null;
        if (workers != null) {
            workers.shutdown();
            try {
                if (!workers.awaitTermination(3, TimeUnit.SECONDS)) {
                    workers.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        acceptors = null;
        connections = null;
    }

    private void executeAsync(ChannelHandlerContext context, Runnable task) {
        ExecutorService workers = wsWorkers;
        if (workers != null) {
            try {
                workers.execute(task);
            } catch (RejectedExecutionException shuttingDown) {
                context.close();
            }
        } else {
            Thread.ofVirtual().start(task);
        }
    }

    private static void runOnEventLoop(Channel channel, Runnable task) {
        if (channel.eventLoop().inEventLoop()) {
            task.run();
        } else {
            channel.eventLoop().execute(task);
        }
    }

    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException interrupted) {
            return false;
        }
    }

    @Override
    public boolean isRunning() {
        Channel channel = listener;
        return channel != null && channel.isActive();
    }

    public boolean acceptsConnections() {
        return isRunning() && !hub.isDraining();
    }

    public int boundPort() {
        Channel channel = listener;
        return channel != null && channel.localAddress() instanceof java.net.InetSocketAddress address
                ? address.getPort() : -1;
    }

    private class UpgradeRoute extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
            if (hub.isDraining()) {
                reject(context, HttpResponseStatus.SERVICE_UNAVAILABLE);
                return;
            }
            String path = request.uri();
            if (!path.equals("/ws/chat") && !path.equals("/ws/host")) {
                reject(context, HttpResponseStatus.NOT_FOUND);
                return;
            }
            if (!HttpMethod.GET.equals(request.method())
                    || !request.headers().containsValue(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET, true)) {
                reject(context, HttpResponseStatus.UPGRADE_REQUIRED);
                return;
            }
            // Each channel installs only the protocol handler for the route it matched.
            context.pipeline().addAfter(context.name(), "protocol", new WebSocketServerProtocolHandler(path, null, false, path.equals("/ws/host") ? 2_097_152 : 65_536));
            context.pipeline().addLast("authentication",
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
        private final AtomicBoolean authenticating = new AtomicBoolean(false);
        private WsConnection connection;
        private volatile boolean failed;
        private volatile boolean authenticated;
        private volatile boolean inactive;
        private long deadline;

        Authentication(String path, String origin) {
            this.path = path;
            this.origin = origin;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext context, WebSocketFrame frame) {
            if (failed || inactive) return;
            if (authenticated) {
                onAuthenticatedFrame(context, frame);
                return;
            }
            try {
                var envelope = decode(frame);
                if (!"ws.auth".equals(envelope.path("type").textValue())
                        || System.nanoTime() >= deadline
                        || !authenticating.compareAndSet(false, true)) {
                    fail(context);
                    return;
                }
                String ticket = envelope.path("payload").path("ticket").textValue();
                String targetChannel = path.equals("/ws/chat") ? "chat" : "host";
                executeAsync(context, () -> {
                    try {
                        WsConnection conn = hub.authenticate(ticket, origin, context.channel(), targetChannel, coreCallback);
                        completeAuth(context, conn);
                    } catch (Exception failure) {
                        fail(context);
                    }
                });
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
            com.fasterxml.jackson.databind.JsonNode envelope;
            try {
                envelope = decode(frame);
            } catch (IllegalArgumentException | java.io.IOException invalid) {
                closeFrame(context, "INVALID_ARGUMENT", 1008);
                return;
            }
            WsConnection conn = currentConnection();
            if (conn == null) {
                return;
            }
            String type = envelope.path("type").textValue();
            if (path.equals("/ws/host") && WsConnectionHub.isHostFrameType(type)) {
                executeAsync(context, () -> {
                    if (failed || inactive) return;
                    try {
                        if (!hub.hostFrame(conn, envelope, coreCallback)) {
                            closeFrame(context, "INVALID_ARGUMENT", 1008);
                        }
                    } catch (IllegalArgumentException invalid) {
                        closeFrame(context, "INVALID_ARGUMENT", 1008);
                    } catch (RuntimeException unavailable) {
                        closeFrame(context, "ROUTE_UNCERTAIN", 1011);
                    }
                });
                return;
            }
            if (!"ws.ping".equals(type) || !envelope.path("payload").isObject()) {
                closeFrame(context, "INVALID_ARGUMENT", 1008);
                return;
            }
            executeAsync(context, () -> {
                if (failed || inactive) return;
                try {
                    if (hub.heartbeat(conn)) {
                        hub.write(context.channel(), "ws.pong", Map.of());
                    }
                } catch (RuntimeException unavailable) {
                    closeFrame(context, "ROUTE_UNCERTAIN", 1011);
                }
            });
        }

        private synchronized WsConnection currentConnection() {
            return connection;
        }

        private void completeAuth(ChannelHandlerContext context, WsConnection conn) {
            boolean reject;
            boolean shouldFail;
            synchronized (this) {
                if (conn == null) {
                    reject = false;
                    shouldFail = true;
                } else if (failed || inactive || !context.channel().isActive() || System.nanoTime() >= deadline) {
                    reject = true;
                    shouldFail = !inactive && context.channel().isActive();
                } else {
                    connection = conn;
                    authenticated = true;
                    reject = false;
                    shouldFail = false;
                }
            }
            if (reject) {
                hub.remove(conn);
                if (shouldFail) fail(context);
                return;
            }
            if (shouldFail) {
                fail(context);
                return;
            }
            hub.ready(conn);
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

        private synchronized void closeFrame(ChannelHandlerContext context, String code, int closeCode) {
            if (failed) return;
            failed = true;
            Channel channel = context.channel();
            runOnEventLoop(channel, () -> {
                if (!channel.isActive()) return;
                if (channel.isWritable()) {
                    hub.write(channel, "ws.error", Map.of("code", code, "message", code, "fatal", true));
                }
                channel.writeAndFlush(new CloseWebSocketFrame(closeCode, code)).addListener(ChannelFutureListener.CLOSE);
            });
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            WsConnection toRemove;
            synchronized (this) {
                inactive = true;
                toRemove = connection;
                connection = null;
            }
            if (toRemove != null) {
                hub.remove(toRemove);
            }
            context.fireChannelInactive();
        }
    }
}

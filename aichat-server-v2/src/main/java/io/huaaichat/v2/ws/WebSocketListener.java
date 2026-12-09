package io.huaaichat.v2.ws;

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
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
public class WebSocketListener implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(WebSocketListener.class);
    private final int port;
    private EventLoopGroup acceptors;
    private EventLoopGroup connections;
    private volatile Channel listener;

    WebSocketListener(@Value("${aichat.ws.port}") int port) {
        this.port = port;
    }

    @Override
    public void start() {
        acceptors = new NioEventLoopGroup(1);
        connections = new NioEventLoopGroup(2);
        try {
            listener = new ServerBootstrap()
                    .group(acceptors, connections)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline().addLast(new IdleStateHandler(30, 0, 0),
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

    @Override
    public void stop() {
        Channel channel = listener;
        listener = null;
        if (channel != null) {
            channel.close().syncUninterruptibly();
        }
        var acceptingStopped = acceptors.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        var connectionsStopped = connections.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        acceptingStopped.syncUninterruptibly();
        connectionsStopped.syncUninterruptibly();
    }

    @Override
    public boolean isRunning() {
        Channel channel = listener;
        return channel != null && channel.isActive();
    }

    private static class UpgradeRoute extends SimpleChannelInboundHandler<FullHttpRequest> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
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
            context.pipeline().addAfter(context.name(), "protocol", new WebSocketServerProtocolHandler(path));
            context.pipeline().addLast(new PendingAuthentication());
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

    private static class PendingAuthentication extends SimpleChannelInboundHandler<WebSocketFrame> {
        @Override
        protected void channelRead0(ChannelHandlerContext context, WebSocketFrame frame) {
            // shortcut: #536 verifies transport, enable application frames when ticket authentication lands.
            context.writeAndFlush(new CloseWebSocketFrame(1008, "Ticket authentication unavailable"))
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
}

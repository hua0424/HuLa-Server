package io.huaaichat.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebSocketAuthenticationTest {
    @Test
    void wrongFirstFrameEmitsFatalErrorThenClose1008() throws Exception {
        var json = new ObjectMapper();
        var hub = mock(WsConnectionHub.class);
        var callback = mock(CoreWsCallbackPort.class);
        doAnswer(invocation -> {
            Channel channel = invocation.getArgument(0);
            var frame = json.createObjectNode().put("v", 2).put("type", (String) invocation.getArgument(1));
            frame.set("payload", json.valueToTree(invocation.getArgument(2)));
            channel.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(frame)));
            return null;
        }).when(hub).write(any(), anyString(), any());
        var listener = new WebSocketListener(0, hub, callback, json);
        var channel = new EmbeddedChannel(listener.new Authentication("/ws/chat", null));
        try {
            channel.pipeline().fireUserEventTriggered(new WebSocketServerProtocolHandler.HandshakeComplete(
                    "/ws/chat", new DefaultHttpHeaders(), null));
            channel.writeInbound(new TextWebSocketFrame("{\"v\":2,\"type\":\"ws.ping\",\"payload\":{}}"));
            TextWebSocketFrame error = channel.readOutbound();
            CloseWebSocketFrame close = channel.readOutbound();
            try {
                var frame = json.readTree(error.text());
                assertThat(frame.path("type").textValue()).isEqualTo("ws.error");
                assertThat(frame.path("payload").path("code").textValue()).isEqualTo("WS_AUTH_FAILED");
                assertThat(frame.path("payload").path("fatal").booleanValue()).isTrue();
                assertThat(close.statusCode()).isEqualTo(1008);
                verify(hub, never()).authenticate(any(), any(), any(), any(), any());
                verify(hub, never()).ready(any());
            } finally {
                if (error != null) error.release();
                if (close != null) close.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void wsAuthAndHostFrameExecuteOnVirtualThreadsAndCleanupOnConcurrentClose() throws Exception {
        var json = new ObjectMapper();
        var hub = mock(WsConnectionHub.class);
        var callback = mock(CoreWsCallbackPort.class);
        doAnswer(invocation -> {
            Channel channel = invocation.getArgument(0);
            var frame = json.createObjectNode().put("v", 2).put("type", (String) invocation.getArgument(1));
            frame.set("payload", json.valueToTree(invocation.getArgument(2)));
            channel.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(frame)));
            return null;
        }).when(hub).write(any(), anyString(), any());
        var listener = new WebSocketListener(0, hub, callback, json);
        var vtWorkers = Executors.newVirtualThreadPerTaskExecutor();
        ReflectionTestUtils.setField(listener, "wsWorkers", vtWorkers);
        try {
            // 1. Host ws.auth + hostFrame both run on Java 21 virtual threads.
            var authOnVirtual = new AtomicBoolean(false);
            var hostFrameOnVirtual = new AtomicBoolean(false);
            var authDone = new CountDownLatch(1);
            var hostFrameDone = new CountDownLatch(1);
            var hostCh = new EmbeddedChannel(listener.new Authentication("/ws/host", null));
            var hostConn = new WsConnection("h_1", "hs_1", "HOST", "ce_h1", hostCh);
            when(hub.authenticate(eq("t_host"), isNull(), eq(hostCh), eq("host"), eq(callback))).thenAnswer(inv -> {
                authOnVirtual.set(Thread.currentThread().isVirtual());
                return hostConn;
            });
            doAnswer(inv -> {
                authDone.countDown();
                return null;
            }).when(hub).ready(hostConn);
            when(hub.hostFrame(eq(hostConn), any(), eq(callback))).thenAnswer(inv -> {
                hostFrameOnVirtual.set(Thread.currentThread().isVirtual());
                hostFrameDone.countDown();
                return true;
            });
            hostCh.pipeline().fireUserEventTriggered(new WebSocketServerProtocolHandler.HandshakeComplete(
                    "/ws/host", new DefaultHttpHeaders(), null));
            hostCh.writeInbound(new TextWebSocketFrame("{\"v\":2,\"type\":\"ws.auth\",\"payload\":{\"ticket\":\"t_host\"}}"));
            assertThat(authDone.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(authOnVirtual.get()).isTrue();
            hostCh.runPendingTasks();

            hostCh.writeInbound(new TextWebSocketFrame("{\"v\":2,\"type\":\"run.heartbeat\",\"payload\":{\"runId\":\"r1\"}}"));
            assertThat(hostFrameDone.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(hostFrameOnVirtual.get()).isTrue();
            hostCh.finishAndReleaseAll();

            // 2. Channel closes while ws.auth is in flight -> listener cleans up conn so no route leaks.
            var authEntered = new CountDownLatch(1);
            var releaseAuth = new CountDownLatch(1);
            var closingCh = new EmbeddedChannel(listener.new Authentication("/ws/chat", null));
            var chatConn = new WsConnection("u_1", "s_1", "WINDOWS", "ce_u1", closingCh);
            when(hub.authenticate(eq("t_close"), isNull(), eq(closingCh), eq("chat"), eq(callback))).thenAnswer(inv -> {
                authEntered.countDown();
                releaseAuth.await(2, TimeUnit.SECONDS);
                return chatConn;
            });
            closingCh.pipeline().fireUserEventTriggered(new WebSocketServerProtocolHandler.HandshakeComplete(
                    "/ws/chat", new DefaultHttpHeaders(), null));
            closingCh.writeInbound(new TextWebSocketFrame("{\"v\":2,\"type\":\"ws.auth\",\"payload\":{\"ticket\":\"t_close\"}}"));
            assertThat(authEntered.await(2, TimeUnit.SECONDS)).isTrue();
            closingCh.close().syncUninterruptibly();
            releaseAuth.countDown();
            verify(hub, timeout(2000)).remove(chatConn);
        } finally {
            vtWorkers.shutdownNow();
        }
    }
}

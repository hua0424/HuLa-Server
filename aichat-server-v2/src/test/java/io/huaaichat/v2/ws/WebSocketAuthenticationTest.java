package io.huaaichat.v2.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.v2.api.ChatRoutes;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebSocketAuthenticationTest {
    @Test
    void wrongFirstFrameEmitsFatalErrorThenClose1008() throws Exception {
        var json = new ObjectMapper();
        var routes = mock(ChatRoutes.class);
        doAnswer(invocation -> {
            Channel channel = invocation.getArgument(0);
            var frame = json.createObjectNode().put("v", 2).put("type", (String) invocation.getArgument(1));
            frame.set("payload", json.valueToTree(invocation.getArgument(2)));
            channel.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(frame)));
            return null;
        }).when(routes).write(any(), anyString(), any());
        var listener = new WebSocketListener(0, routes, json);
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
                verify(routes, never()).authenticate(any(), any(), any());
                verify(routes, never()).ready(any());
            } finally {
                if (error != null) error.release();
                if (close != null) close.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}

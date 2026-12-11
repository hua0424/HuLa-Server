package io.huaaichat.v2.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.v2.api.ChatRoutes;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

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
            channel.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(Map.of(
                    "v", 2, "type", invocation.getArgument(1), "payload", invocation.getArgument(2)))));
            return null;
        }).when(routes).write(any(), anyString(), any());
        var server = new WebSocketListener(0, routes, json);
        server.start();
        var http = HttpClient.newHttpClient();
        try {
            Channel channel = (Channel) ReflectionTestUtils.getField(server, "listener");
            int port = ((InetSocketAddress) channel.localAddress()).getPort();
            var text = new CompletableFuture<String>();
            var closeCode = new CompletableFuture<Integer>();
            var ws = http.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws/chat"),
                    new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                            text.complete(data.toString());
                            socket.request(1);
                            return null;
                        }

                        @Override
                        public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
                            closeCode.complete(statusCode);
                            return null;
                        }
                    }).get(5, TimeUnit.SECONDS);
            ws.sendText("{\"v\":2,\"type\":\"ws.ping\",\"payload\":{}}", true).get(5, TimeUnit.SECONDS);
            var frame = json.readTree(text.get(5, TimeUnit.SECONDS));
            assertThat(frame.path("type").textValue()).isEqualTo("ws.error");
            assertThat(frame.path("payload").path("code").textValue()).isEqualTo("WS_AUTH_FAILED");
            assertThat(frame.path("payload").path("fatal").booleanValue()).isTrue();
            assertThat(closeCode.get(5, TimeUnit.SECONDS)).isEqualTo(1008);
            verify(routes, never()).authenticate(any(), any(), any());
            verify(routes, never()).ready(any());
            ws.abort();
        } finally {
            http.shutdownNow();
            server.stop();
        }
    }
}

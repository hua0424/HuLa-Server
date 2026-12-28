package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.ws.CoreWsCallbackPort;
import io.huaaichat.ws.WebSocketListener;
import io.huaaichat.ws.WsConnectionHub;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.huaaichat.api.ChatApi.fields;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HotPipelineHardeningTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void messageArchiveConsumerSplitsBatchesBeforeExceeding2MiBAndCommitsOnceAfterAllFlushed() {
        var db = mock(JdbcTemplate.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        var consumer = mock(DefaultLitePullConsumer.class);

        // High count limit (500) and long interval (30s) so ONLY the 2 MiB byte budget triggers splitting!
        var archive = new MessageArchiveConsumer(db, tx, outbox, consumer,
                "aichat_v2_events", "aichat_v2_archive", 30_000L, 500,
                MessageArchiveConsumer.DEFAULT_MAX_BATCH_BYTES, "core-1");

        // Each message is ~60 KiB UTF-8; 36 messages exceed 2 MiB and must split into 2 DB batches,
        // with consumer.commitSync() invoked ONCE only after ALL batches succeed.
        String bigPayload = "中".repeat(20_000); // 60,000 UTF-8 bytes
        for (int i = 1; i <= 36; i++) {
            var event = json.valueToTree(fields(
                    "eventId", "ev_" + i,
                    "roomId", "r_1",
                    "message", fields(
                            "messageId", "m_" + i,
                            "seq", Integer.toString(i),
                            "senderId", "u_1",
                            "senderType", "HUMAN",
                            "kind", i == 36 ? "MIXED" : "TEXT",
                            "body", i == 36
                                    ? fields("text", bigPayload, "attachments", List.of(
                                    fields("kind", "IMAGE", "attachmentId", "att_1", "fileName", "a.png",
                                            "contentType", "image/png", "byteSize", 10)))
                                    : fields("text", bigPayload),
                            "mentions", List.of(),
                            "committedAt", "2026-12-25T10:00:00.000Z")));
            assertThat(archive.enqueue(event)).isTrue();
        }
        assertThat(archive.bufferedCount()).isEqualTo(36);
        assertThat(archive.shouldFlush(System.currentTimeMillis())).isTrue();
        verify(consumer, never()).commitSync();

        int flushed = archive.flushBufferedAndCommit();
        assertThat(flushed).isEqualTo(36);
        assertThat(archive.bufferedCount()).isZero();
        assertThat(archive.bufferedBytes()).isZero();

        var argsCaptor = ArgumentCaptor.forClass(Object[].class);
        var ordered = inOrder(db, consumer);
        ordered.verify(db, times(2)).update(contains("INSERT INTO chat_message"), argsCaptor.capture());
        ordered.verify(consumer, times(1)).commitSync();
        int firstBatchCount = argsCaptor.getAllValues().get(0).length / 12;
        int secondBatchCount = argsCaptor.getAllValues().get(1).length / 12;
        assertThat(firstBatchCount).isGreaterThan(30).isLessThan(36);
        assertThat(firstBatchCount + secondBatchCount).isEqualTo(36);
    }

    @Test
    void pollOnceRetainsAllRecordsOnTransientBatchFailureAndRetriesWithoutDataLoss() {
        var db = mock(JdbcTemplate.class);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        var outbox = new Outbox(db, json, mock(ApplicationEventPublisher.class), "aichat_v2_events");
        var consumer = mock(DefaultLitePullConsumer.class);

        // Small custom byte limit (500 bytes) so [m1, m2] splits into two 1-record DB batches.
        var archive = new MessageArchiveConsumer(db, tx, outbox, consumer,
                "aichat_v2_events", "aichat_v2_archive", 30_000L, 500, 500L, "core-1");

        var m1 = new MessageExt();
        m1.setBody(outbox.encode(fields("eventId", "e1", "roomId", "r_1", "message", fields(
                "messageId", "m_1", "seq", "1", "senderId", "u_1", "senderType", "HUMAN",
                "kind", "TEXT", "body", fields("text", "x".repeat(250)), "committedAt", "2026-12-25T10:00:00Z")))
                .getBytes(StandardCharsets.UTF_8));
        var m2 = new MessageExt();
        m2.setBody(outbox.encode(fields("eventId", "e2", "roomId", "r_1", "message", fields(
                "messageId", "m_2", "seq", "2", "senderId", "u_1", "senderType", "HUMAN",
                "kind", "TEXT", "body", fields("text", "y".repeat(250)), "committedAt", "2026-12-25T10:00:01Z")))
                .getBytes(StandardCharsets.UTF_8));

        when(consumer.poll(anyLong())).thenReturn(List.of(m1, m2));
        // 1st DB batch succeeds (m1), 2nd DB batch fails transiently (m2): m1 removed, m2 MUST remain, NO commitSync!
        when(db.update(contains("INSERT INTO chat_message"), any(Object[].class)))
                .thenReturn(1)
                .thenThrow(new QueryTimeoutException("mysql busy on batch 2"))
                .thenReturn(1);

        assertThatThrownBy(archive::pollOnce).isInstanceOf(QueryTimeoutException.class);
        verify(consumer, times(1)).poll(anyLong());
        verify(consumer, never()).commitSync();
        assertThat(archive.bufferedCount()).isEqualTo(1);
        assertThat(archive.bufferedBytes()).isGreaterThan(0L);
        assertThat(archive.shouldFlush(System.currentTimeMillis())).isTrue();

        // Next pollOnce hits backpressure (NO new poll), finishes flushing m2, and calls commitSync() ONCE!
        archive.pollOnce();
        verify(consumer, times(1)).poll(anyLong());
        verify(consumer, times(1)).commitSync();
        assertThat(archive.bufferedCount()).isZero();
        assertThat(archive.bufferedBytes()).isZero();
    }

    @Test
    void webSocketListenerConfigures256KiBTo512KiBWriteBufferWaterMark() throws Exception {
        assertThat(WebSocketListener.WRITE_BUFFER_LOW_WATER_MARK).isEqualTo(256 * 1024);
        assertThat(WebSocketListener.WRITE_BUFFER_HIGH_WATER_MARK).isEqualTo(512 * 1024);

        var hub = mock(WsConnectionHub.class);
        var listener = new WebSocketListener(0, hub, mock(CoreWsCallbackPort.class), json, null, null, 0L, 0L, 10L);
        listener.start();
        var clientGroup = new NioEventLoopGroup(1);
        try {
            int port = listener.boundPort();
            assertThat(port).isPositive();
            var latch = new CountDownLatch(1);
            var waterMark = new AtomicReference<WriteBufferWaterMark>();
            // Verify listener starts with childOption configured and accepts connections cleanly.
            var client = new Bootstrap()
                    .group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    waterMark.set(ctx.channel().config().getWriteBufferWaterMark());
                                    latch.countDown();
                                }
                            });
                        }
                    })
                    .connect(new InetSocketAddress("127.0.0.1", port)).sync().channel();
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
            client.close().sync();
        } finally {
            clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            listener.stop();
        }

        // Also inspect WebSocketListener source for explicit ChannelOption.WRITE_BUFFER_WATER_MARK childOption wiring.
        String wsSource = Files.readString(Path.of("src/main/java/io/huaaichat/ws/WebSocketListener.java"));
        assertThat(wsSource).contains(".childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WS_WRITE_BUFFER_WATER_MARK)");
    }

    @Test
    void nginxTemplateAlignsWsReadTimeout120sAndApiClientMaxBodySize5m() throws Exception {
        String nginxConf = Files.readString(Path.of("nginx/templates/default.conf.template"));
        assertThat(nginxConf)
                .contains("client_max_body_size 5m;")
                .doesNotContain("client_max_body_size 52m;")
                .containsPattern("location ~ \\^/ws/\\(chat\\|host\\)\\$[\\s\\S]*?proxy_read_timeout 120s;")
                .doesNotContain("proxy_read_timeout 70s;");
    }
}

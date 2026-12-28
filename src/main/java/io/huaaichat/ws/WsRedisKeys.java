package io.huaaichat.ws;

import java.time.Duration;

public final class WsRedisKeys {
    public static final String PREFIX = "aichat:v2:";
    public static final String WSTICKET_PREFIX = PREFIX + "wsticket:";
    public static final String UCONNS_PREFIX = PREFIX + "uconns:";
    public static final String CONN_PREFIX = PREFIX + "conn:";
    public static final String HCONN_PREFIX = PREFIX + "hconn:";
    public static final String POD_PREFIX = PREFIX + "pod:";

    public static final int DELIVER_BATCH_MAX_ITEMS = 1000;
    public static final long DEFAULT_DELIVER_TIMEOUT_MS = 2500L;
    public static final Duration CONNECTION_TTL = Duration.ofSeconds(90);
    public static final Duration PROGRESS_FORWARD_TIMEOUT = Duration.ofSeconds(2);

    private WsRedisKeys() {}

    public static String wsTicketKey(String ticket) {
        return WSTICKET_PREFIX + ticket;
    }

    public static String userConnsKey(String actor) {
        return UCONNS_PREFIX + actor;
    }

    public static String connectionKey(String actor, String epoch) {
        return CONN_PREFIX + actor + ":" + epoch;
    }

    public static String hostConnKey(String hostId) {
        return HCONN_PREFIX + hostId;
    }

    public static String podKey(String podUid) {
        return POD_PREFIX + podUid;
    }

    public static int rpcSeconds(String type) {
        return "host.scan.request".equals(type) || "host.models.request".equals(type) ? 45 : 8;
    }
}

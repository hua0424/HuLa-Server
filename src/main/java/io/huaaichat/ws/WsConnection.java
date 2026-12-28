package io.huaaichat.ws;

import io.netty.channel.Channel;

public record WsConnection(String actor, String session, String clientType, String epoch, Channel channel) {
    public boolean isHost() {
        return "HOST".equals(clientType);
    }

    public HostIdentity toHostIdentity() {
        return new HostIdentity(actor, session, epoch);
    }
}

package io.huaaichat.v2.api;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ProxyAddressTest {
    @Test
    void usesForwardedAddressOnlyWithProxyAuthentication() {
        var sessions = new HumanSession(null, null, "", true, "proxy-secret");
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        request.addHeader("X-Aichat-Client-IP", "203.0.113.5");
        request.addHeader("X-Forwarded-For", "203.0.113.6");
        assertThat(sessions.clientAddress(request)).isEqualTo("192.0.2.1");
        request.addHeader("X-Aichat-Proxy-Secret", "proxy-secret");
        assertThat(sessions.clientAddress(request)).isEqualTo("203.0.113.5");
        assertThat(new HumanSession(null, null, "", true, "").clientAddress(request)).isEqualTo("192.0.2.1");
    }
}

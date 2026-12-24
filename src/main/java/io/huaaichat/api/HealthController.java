package io.huaaichat.api;

import io.huaaichat.AichatRole;
import io.huaaichat.ws.WebSocketListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

@RestController
class HealthController {
    private final ApplicationAvailability availability;
    private final AichatRole role;
    private final ObjectProvider<DataSource> dataSource;
    private final ObjectProvider<WebSocketListener> webSocket;
    private final ObjectProvider<StringRedisTemplate> redis;

    @Autowired
    HealthController(ApplicationAvailability availability,
                     AichatRole role,
                     ObjectProvider<DataSource> dataSource,
                     ObjectProvider<WebSocketListener> webSocket,
                     ObjectProvider<StringRedisTemplate> redis) {
        this.availability = availability;
        this.role = role;
        this.dataSource = dataSource;
        this.webSocket = webSocket;
        this.redis = redis;
    }

    @GetMapping("/health/live")
    ResponseEntity<Health> live() {
        return health(availability.getLivenessState() == LivenessState.CORRECT);
    }

    @GetMapping("/health/ready")
    ResponseEntity<Health> ready() {
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
            return health(false);
        }
        boolean up = switch (role) {
            case CORE -> databaseAvailable();
            case GATEWAY -> webSocketAvailable() && redisAvailable();
            case ALL -> databaseAvailable() && webSocketAvailable() && redisAvailable();
        };
        return health(up);
    }

    private boolean databaseAvailable() {
        DataSource ds = dataSource.getIfAvailable();
        if (ds == null) {
            return false;
        }
        try (Connection connection = ds.getConnection()) {
            return connection.isValid(1);
        } catch (SQLException unavailable) {
            return false;
        }
    }

    private boolean webSocketAvailable() {
        WebSocketListener listener = webSocket.getIfAvailable();
        return listener != null && listener.acceptsConnections();
    }

    private boolean redisAvailable() {
        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            return false;
        }
        try {
            String pong = template.execute((RedisCallback<String>) connection -> connection.ping());
            return "PONG".equalsIgnoreCase(pong);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private ResponseEntity<Health> health(boolean up) {
        return ResponseEntity.status(up ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Health(up ? "UP" : "DOWN"));
    }

    record Health(String status) {}
}

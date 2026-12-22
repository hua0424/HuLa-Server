package io.huaaichat.v2.api;

import io.huaaichat.v2.ws.WebSocketListener;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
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
    private final DataSource dataSource;
    private final WebSocketListener webSocket;

    HealthController(ApplicationAvailability availability, DataSource dataSource, WebSocketListener webSocket) {
        this.availability = availability;
        this.dataSource = dataSource;
        this.webSocket = webSocket;
    }

    @GetMapping("/health/live")
    ResponseEntity<Health> live() {
        return health(availability.getLivenessState() == LivenessState.CORRECT);
    }

    @GetMapping("/health/ready")
    ResponseEntity<Health> ready() {
        return health(availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC
                && webSocket.acceptsConnections() && databaseAvailable());
    }

    private boolean databaseAvailable() {
        try (Connection connection = dataSource.getConnection()) {
            return connection.isValid(1);
        } catch (SQLException unavailable) {
            return false;
        }
    }

    private ResponseEntity<Health> health(boolean up) {
        return ResponseEntity.status(up ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Health(up ? "UP" : "DOWN"));
    }

    record Health(String status) {}
}

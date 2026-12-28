package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "V2_M2_DISPOSABLE_JDBC_URL", matches = ".+")
class AccountSearchAndRegisterDatabaseTest {
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            System.getenv("V2_M2_DISPOSABLE_JDBC_URL"), System.getenv("V2_M2_DISPOSABLE_JDBC_USER"),
            System.getenv("V2_M2_DISPOSABLE_JDBC_PASSWORD")));
    private final ObjectMapper json = new ObjectMapper();
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final HumanSession sessions = mock(HumanSession.class);
    private final AvatarController avatars = mock(AvatarController.class);
    private final AccountController accounts = new AccountController(db, sessions, null, avatars, true);
    private final RealtimeRouter routes = mock(RealtimeRouter.class);
    private final Hosts hosts = new Hosts(db, sessions, routes, null, new Outbox(db, json, null, "fixture"));
    private final Bots instances = new Bots(db, sessions, avatars, hosts);

    private void inTransaction(Runnable test) {
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(status -> {
            status.setRollbackOnly();
            when(sessions.require(request)).thenReturn(
                    new HumanSession.Session("session", ChatApi.id("u_"), "H5", Instant.MAX, Map.of()));
            test.run();
        });
    }

    private String register(String username) {
        var result = accounts.register(json.createObjectNode().put("username", username)
                .put("password", "test-password").put("displayName", "星河594"), request);
        assertEquals(201, result.getStatusCode().value());
        return json.valueToTree(result.getBody()).path("account").get("id").asText();
    }

    private String createBot() {
        var input = json.createObjectNode().put("displayName", "星河594");
        String host = json.valueToTree(hosts.create(input, request)).at("/host/hostId").asText();
        db.update("UPDATE bot_host SET active_connection_epoch='online' WHERE host_id=?", host);
        when(routes.hostRoute(host)).thenReturn(json.createObjectNode().put("connectionEpoch", "online"));
        return json.valueToTree(instances.create(input.put("hostId", host), request)).at("/bot/botId").asText();
    }

    private List<String> search(String query) {
        return json.valueToTree(accounts.search(query, "", 100, request)).findValuesAsText("id");
    }

    @Test void onlyFullIdsMatchHumansAndEnabledBots() {
        inTransaction(() -> {
            String human = register("pilot594");
            String bot = createBot();
            assertEquals(List.of(human), search(human));
            assertEquals(List.of(bot), search(bot));
            assertFalse(search("a").contains(bot));
            assertFalse(search("u").contains(human));
        });
    }

    @Test void sharedDisplayNameOnlyFindsActiveAccounts() {
        inTransaction(() -> {
            String human = register("pilot594");
            String bot = createBot();
            assertEquals(List.of(bot, human), search("星河"));
            instances.patch(bot, json.createObjectNode().put("enabled", false), request);
            assertEquals(List.of(human), search("星河"));
            String deleted = createBot();
            instances.delete(deleted, request);
            assertEquals(List.of(human), search("星河"));
        });
    }

    @Test void registrationReservesAccountIdPrefixesAfterNormalization() {
        inTransaction(() -> {
            for (String username : List.of("bot_robot", "u_pilot", " BOT_robot ", "H_robot", "U_pilot")) {
                var error = assertThrows(ChatApi.Problem.class, () -> register(username));
                assertEquals(400, error.status);
                assertEquals("INVALID_ARGUMENT", error.getMessage());
            }
            assertTrue(register("ac_robot").startsWith("u_"));
        });
    }
}

package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AccountClientTypeTest {
    private static final String PASSWORD_HASH = new BCryptPasswordEncoder(4).encode("secret-pass");

    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate db;
    private HumanSession sessions;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        db = mock(JdbcTemplate.class);
        sessions = mock(HumanSession.class);
        when(sessions.clientAddress(any())).thenReturn("127.0.0.1");
        when(sessions.cookie(anyString(), any())).thenReturn(ResponseCookie.from("aichat_session", "tok").build());

        AccountController controller = new AccountController(
                db, sessions, mock(ApplicationEventPublisher.class), mock(AvatarController.class), true);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ChatErrors())
                .build();
    }

    @Test
    void loginAllowsIosClientTypeAndIssuesNativeAccessToken() throws Exception {
        stubLoginAccount("u_ios", "alice", "Alice");

        ObjectNode payload = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass")
                .put("clientType", "IOS")
                .put("deviceLabel", "iPhone 16 Pro");

        mvc.perform(post("/api/v2/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.account.id").value("u_ios"))
                .andExpect(jsonPath("$.account.username").value("alice"))
                .andExpect(jsonPath("$.sessionId", startsWith("s_")))
                .andExpect(jsonPath("$.expiresAt").isString())
                .andExpect(jsonPath("$.accessToken").isString())
                .andExpect(jsonPath("$.csrfToken").doesNotExist());

        verify(sessions, never()).checkOrigin(any());

        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(db).update(contains("INSERT INTO login_session"), argsCaptor.capture());
        Object[] insertArgs = argsCaptor.getValue();
        assertThat(insertArgs).hasSize(7);
        assertThat((String) insertArgs[0]).startsWith("s_");
        assertThat(insertArgs[2]).isEqualTo("IOS");
        assertThat(insertArgs[3]).isEqualTo("iPhone 16 Pro");
        assertThat(insertArgs[4]).isInstanceOf(Timestamp.class);
        assertThat(insertArgs[5]).isEqualTo("u_ios");
        assertThat(insertArgs[6]).isEqualTo(PASSWORD_HASH);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WINDOWS", "ANDROID", "IOS", "H5"})
    void loginAllowsAllSupportedClientTypes(String clientType) throws Exception {
        stubLoginAccount("u_1", "alice", "Alice");

        ObjectNode payload = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass")
                .put("clientType", clientType);

        var actions = mvc.perform(post("/api/v2/auth/login")
                        .header("Origin", "https://chat.example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.account.id").value("u_1"))
                .andExpect(jsonPath("$.sessionId", startsWith("s_")));

        if ("H5".equals(clientType)) {
            actions.andExpect(jsonPath("$.csrfToken").isString())
                    .andExpect(jsonPath("$.accessToken").doesNotExist())
                    .andExpect(header().exists(HttpHeaders.SET_COOKIE));
            verify(sessions).checkOrigin("https://chat.example.com");
        } else {
            actions.andExpect(jsonPath("$.accessToken").isString())
                    .andExpect(jsonPath("$.csrfToken").doesNotExist())
                    .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
            verify(sessions, never()).checkOrigin(any());
        }
    }

    @Test
    void registerAllowsIosClientTypeWithNativeTauriOrigin() throws Exception {
        when(db.update(contains("INSERT INTO account"), any(), eq("iosuser"), eq("iOS User"), anyString()))
                .thenReturn(1);
        when(db.queryForMap(contains("FROM account WHERE id=?"), anyString()))
                .thenAnswer(inv -> accountRow(inv.getArgument(1, String.class), "iosuser", "iOS User"));

        ObjectNode payload = json.createObjectNode()
                .put("username", "iosuser")
                .put("password", "secret-pass")
                .put("displayName", "iOS User")
                .put("clientType", "IOS");

        mvc.perform(post("/api/v2/auth/register")
                        .header("Origin", "tauri://localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.account.id", startsWith("u_")))
                .andExpect(jsonPath("$.account.username").value("iosuser"))
                .andExpect(jsonPath("$.account.displayName").value("iOS User"));

        verify(sessions, never()).checkOrigin(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"MACOS", "IPAD", "PLUGIN", "HOST", "", " ", "ios", "IOS ", " IOS"})
    void loginRejectsUnsupportedClientTypeWith400InvalidArgument(String invalidClientType) throws Exception {
        ObjectNode payload = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass")
                .put("clientType", invalidClientType);

        mvc.perform(post("/api/v2/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

        verifyNoInteractions(db);
    }

    @Test
    void loginRejectsMissingNullAndNonStringClientTypeWith400InvalidArgument() throws Exception {
        ObjectNode missing = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass");
        ObjectNode explicitNull = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass")
                .putNull("clientType");
        ObjectNode nonString = json.createObjectNode()
                .put("username", "alice")
                .put("password", "secret-pass")
                .put("clientType", 123);

        for (ObjectNode payload : List.of(missing, explicitNull, nonString)) {
            mvc.perform(post("/api/v2/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload.toString()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));
        }

        verifyNoInteractions(db);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MACOS", "IPAD", "PLUGIN", "HOST", "", " ", "ios", "IOS ", " IOS"})
    void registerRejectsUnsupportedClientTypeWith400InvalidArgument(String invalidClientType) throws Exception {
        ObjectNode payload = json.createObjectNode()
                .put("username", "iosuser")
                .put("password", "secret-pass")
                .put("displayName", "iOS User")
                .put("clientType", invalidClientType);

        mvc.perform(post("/api/v2/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload.toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));

        verifyNoInteractions(db);
    }

    @Test
    void registerRejectsExplicitNullAndNonStringClientTypeWith400InvalidArgument() throws Exception {
        ObjectNode explicitNull = json.createObjectNode()
                .put("username", "iosuser")
                .put("password", "secret-pass")
                .put("displayName", "iOS User")
                .putNull("clientType");
        ObjectNode nonString = json.createObjectNode()
                .put("username", "iosuser")
                .put("password", "secret-pass")
                .put("displayName", "iOS User")
                .put("clientType", 42);

        for (ObjectNode payload : List.of(explicitNull, nonString)) {
            mvc.perform(post("/api/v2/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload.toString()))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_ARGUMENT"));
        }

        verifyNoInteractions(db);
    }

    @SuppressWarnings("unchecked")
    private void stubLoginAccount(String userId, String username, String displayName) {
        when(db.query(contains("SELECT id,password_hash FROM account"), any(RowMapper.class), eq(username)))
                .thenAnswer(inv -> {
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getString(1)).thenReturn(userId);
                    when(rs.getString(2)).thenReturn(PASSWORD_HASH);
                    return List.of(inv.<RowMapper<?>>getArgument(1).mapRow(rs, 0));
                });
        when(db.update(contains("INSERT INTO login_session"), any(Object[].class))).thenReturn(1);
        when(db.queryForMap(contains("FROM account WHERE id=?"), eq(userId)))
                .thenReturn(accountRow(userId, username, displayName));
    }

    private static Map<String, Object> accountRow(String id, String username, String displayName) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("username", username);
        row.put("display_name", displayName);
        row.put("avatar_url", null);
        row.put("description", null);
        row.put("account_type", "HUMAN");
        return row;
    }
}

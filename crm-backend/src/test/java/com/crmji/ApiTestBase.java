package com.crmji;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public abstract class ApiTestBase {
    protected static final String PW = "Passw0rd!234";
    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper om;

    /** Schema owner connection: bypasses Row-Level Security, used only to inspect or prepare data in tests. */
    protected static JdbcTemplate owner;
    @BeforeAll static void ownerConnection() {
        owner = new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://localhost:5432/crm_test", "crm_owner", "CrmOwner@123"));
    }

    public record Session(String token, String refresh, UUID tenantId, UUID userId, String email) {}
    public record Resp(int status, JsonNode body, byte[] raw) {
        public String text(String field) { return body.path(field).asText(null); }
        public UUID id() { return UUID.fromString(body.path("id").asText()); }
    }

    protected String uniq() { return UUID.randomUUID().toString().substring(0, 8); }

    protected Session register(String org) throws Exception {
        String email = "admin-" + uniq() + "@test.example";
        Resp r = send(HttpMethod.POST, "/api/v1/auth/register-tenant", null, java.util.Map.of("organizationName", org, "adminName", "Admin " + org, "email", email, "password", PW));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return fromTokens(r, email);
    }
    private Session fromTokens(Resp r, String email) throws Exception {
        String token = r.text("accessToken");
        Resp me = send(HttpMethod.GET, "/api/v1/auth/me", new Session(token, null, null, null, email), null);
        return new Session(token, r.text("refreshToken"), UUID.fromString(me.body().path("tenant").path("id").asText()), UUID.fromString(me.text("userId")), email);
    }

    /** Admin invites a user with the given roles; returns that user's session after accepting the invitation. */
    protected Session addUser(Session admin, String fullName, String... roles) throws Exception {
        String email = fullName.toLowerCase().replace(' ', '.') + "-" + uniq() + "@test.example";
        Resp inv = send(HttpMethod.POST, "/api/v1/users/invite", admin, java.util.Map.of("email", email, "fullName", fullName, "roleCodes", List.of(roles)));
        assertThat(inv.status()).as(inv.body().toString()).isEqualTo(201);
        Resp acc = send(HttpMethod.POST, "/api/v1/auth/accept-invite", null, java.util.Map.of("token", inv.text("inviteToken"), "password", PW));
        assertThat(acc.status()).as(acc.body().toString()).isEqualTo(200);
        return fromTokens(acc, email);
    }

    protected Session login(String email, String password) throws Exception {
        Resp r = send(HttpMethod.POST, "/api/v1/auth/login", null, java.util.Map.of("email", email, "password", password));
        assertThat(r.status()).isEqualTo(200);
        return fromTokens(r, email);
    }

    protected Resp send(HttpMethod m, String path, Session s, Object body) throws Exception {
        MockHttpServletRequestBuilder b = MockMvcRequestBuilders.request(m, path);
        if (s != null) b.header("Authorization", "Bearer " + s.token());
        if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsBytes(body));
        return exec(b);
    }
    protected Resp get(String path, Session s) throws Exception { return send(HttpMethod.GET, path, s, null); }
    protected Resp post(String path, Session s, Object body) throws Exception { return send(HttpMethod.POST, path, s, body); }
    protected Resp patch(String path, Session s, Object body) throws Exception { return send(HttpMethod.PATCH, path, s, body); }
    protected Resp delete(String path, Session s) throws Exception { return send(HttpMethod.DELETE, path, s, null); }

    protected Resp upload(Session s, String filename, byte[] content, String visibility) throws Exception {
        MockMultipartFile f = new MockMultipartFile("file", filename, "application/octet-stream", content);
        var b = MockMvcRequestBuilders.multipart("/api/v1/documents").file(f).param("visibility", visibility);
        if (s != null) b.header("Authorization", "Bearer " + s.token());
        return exec(b);
    }
    protected Resp upload(Session s, String filename, byte[] content, String visibility, UUID ticketId) throws Exception {
        MockMultipartFile f = new MockMultipartFile("file", filename, "application/octet-stream", content);
        var b = MockMvcRequestBuilders.multipart("/api/v1/documents").file(f).param("visibility", visibility).param("ticketId", ticketId.toString());
        if (s != null) b.header("Authorization", "Bearer " + s.token());
        return exec(b);
    }
    protected Resp exec(MockHttpServletRequestBuilder b) throws Exception {
        MvcResult r = mvc.perform(b).andReturn();
        byte[] raw = r.getResponse().getContentAsByteArray();
        JsonNode body = null;
        String ct = r.getResponse().getContentType();
        if (raw.length > 0 && ct != null && ct.contains("json")) body = om.readTree(raw);
        return new Resp(r.getResponse().getStatus(), body == null ? om.createObjectNode() : body, raw);
    }

    // -- data helpers
    protected UUID lead(Session s, String name, String email) throws Exception {
        Resp r = post("/api/v1/leads", s, java.util.Map.of("name", name, "email", email, "phone", "+91 90000 " + (10000 + (int) (Math.random() * 89999)), "company", name + " Pvt Ltd"));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.id();
    }
    protected UUID account(Session s, String name) throws Exception {
        Resp r = post("/api/v1/accounts", s, java.util.Map.of("name", name));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.id();
    }
    protected UUID defaultStage(Session s, int index) throws Exception {
        return UUID.fromString(get("/api/v1/pipelines", s).body().get(0).path("stages").get(index).path("id").asText());
    }
    protected long auditCount(UUID tenant, String action) {
        return owner.queryForObject("SELECT count(*) FROM audit.audit_logs WHERE tenant_id = ? AND action = ?", Long.class, tenant, action);
    }
}

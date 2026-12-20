package io.brightwater.memberapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.api-key=route-test-key", "spring.datasource.url=jdbc:h2:mem:route-tests;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class ApiRoutesTest {
    @LocalServerPort int port;
    @Autowired MergeService merge;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void seedSyntheticRecords() {
        jdbc.update("DELETE FROM claim_records");
        jdbc.update("DELETE FROM member_records");
        jdbc.update("DELETE FROM source_metadata");
        ObjectNode page = mapper.createObjectNode().put("snapshot_date", "2026-12-11");
        ObjectNode member = page.putArray("data").addObject();
        member.put("mbr_id", "TEST-1").put("care_manager", "Manager A").put("risk_score", 2.4)
                .put("enrollment_status", "active").put("first_name", "Example");
        member.putArray("open_gaps").add("GAP");
        member.putObject("contact_prefs").put("do_not_contact", false).put("phone", true).put("sms", false);
        ObjectNode claims = mapper.createObjectNode();
        claims.putArray("data").addObject().put("mbr_id", "TEST-1").put("code", "C1")
                .put("service_date", "2026-12-01").put("received_date", "2026-12-10");
        ObjectNode metadata = mapper.createObjectNode();
        metadata.putObject("fields").put("risk_score", "higher is riskier");
        merge.merge("brightwater", new S3ExportReader.ExportSet(
                List.of(new S3ExportReader.SourceJson("page.json", page)),
                new S3ExportReader.SourceJson("claims.json", claims), new S3ExportReader.SourceJson("metadata.json", metadata)));
    }

    @Test
    void exposesAuthenticatedExportRoutesAndGoldenClaims() throws Exception {
        assertThat(get("/healthz", false).statusCode()).isEqualTo(200);
        assertThat(get("/readyz", false).statusCode()).isEqualTo(200);
        assertThat(get("/v1/members?page=1", false).statusCode()).isEqualTo(401);

        JsonNode page = json(get("/v1/members?page=1", true));
        assertThat(page.path("page").asInt()).isEqualTo(1);
        assertThat(page.path("data").size()).isEqualTo(1);
        assertThat(page.path("data").get(0).path("claim_count").asInt()).isEqualTo(1);
        assertThat(page.path("data").get(0).path("recent_claims").size()).isEqualTo(1);
        assertThat(json(get("/v1/members/TEST-1", true)).path("mbr_id").asText()).isEqualTo("TEST-1");
        assertThat(json(get("/v1/claims/recent", true)).path("data").size()).isEqualTo(1);
        assertThat(json(get("/v1/metadata", true)).path("fields").has("risk_score")).isTrue();
        assertThat(json(get("/v1/tenants/brightwater/members?care_manager=Manager%20A", true)).path("data").size()).isEqualTo(1);
        assertThat(json(get("/v1/tenants/brightwater/care-managers/Manager%20A/priority", true))
                .path("data").get(0).path("priority_rank").asInt()).isEqualTo(1);
        assertThat(json(get("/v1/admin/tenants/brightwater/status", true)).path("member_count").asInt()).isEqualTo(1);
    }

    private HttpResponse<String> get(String path, boolean authenticated) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (authenticated) request.header("X-API-Key", "route-test-key");
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void acceptsV2PageAndUpdatesExistingWorklist() throws Exception {
        String body = """
                {"api_version":"v2","data":[{"member_id":"TEST-1","assigned_cm":"New Manager",
                "hcc_risk":3.1,"status":"active","source_updated_at":"2026-12-16T00:00:00Z",
                "gaps":[{"measure":"CLOSED","status":"closed"}],"consent":{"outreach":"revoked","channels":[]}}]}
                """;
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/admin/tenants/brightwater/ingest/members"))
                .header("X-API-Key", "route-test-key").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        JsonNode member = json(get("/v1/members/TEST-1", true));
        assertThat(member.path("source_version").asText()).isEqualTo("v2");
        assertThat(member.path("care_manager").asText()).isEqualTo("New Manager");
        assertThat(member.path("contact_prefs").path("do_not_contact").asBoolean()).isTrue();
        assertThat(json(get("/v1/tenants/brightwater/care-managers/New%20Manager/priority", true)).path("eligible_count").asInt()).isZero();
        assertThat(json(get("/v1/claims/recent", true)).path("data").size()).isEqualTo(1);
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).isEqualTo(200);
        return mapper.readTree(response.body());
    }
}

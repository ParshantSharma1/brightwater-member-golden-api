package io.brightwater.memberapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:overlap-tests;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class SchemaOverlapTest {
    @Autowired ObjectMapper mapper;
    @Autowired MergeService merge;
    @Autowired PriorityService priority;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach void clear() {
        jdbc.update("DELETE FROM member_records");
    }

    @Test void newerV2RevocationAndReassignmentSurviveBothArrivalOrders() throws Exception {
        JsonNode v1 = mapper.readTree("""
                {"snapshot_date":"2026-12-11","data":[{"mbr_id":"M1","care_manager":"Old",
                "risk_score":2,"enrollment_status":"active","open_gaps":["A"],
                "contact_prefs":{"do_not_contact":false,"phone":true,"sms":false}}]}
                """);
        JsonNode v2 = mapper.readTree("""
                {"api_version":"v2","data":[{"member_id":"M1","assigned_cm":"New","hcc_risk":3,
                "status":"active","source_updated_at":"2026-12-16T12:00:00Z",
                "gaps":[{"measure":"A","status":"closed"},{"measure":"B","status":"open"}],
                "consent":{"outreach":"revoked","channels":[]},
                "last_outreach":{"at":"2026-12-15T10:00:00Z","outcome":"reached"}}]}
                """);
        merge.merge("first", page(v1));
        merge.merge("first", page(v2));
        merge.merge("first", page(v1));
        merge.merge("second", page(v2));
        merge.merge("second", page(v1));
        for (String tenant : List.of("first", "second")) {
            Map<String, Object> row = jdbc.queryForMap("SELECT care_manager, source_version, do_not_contact, open_gaps_count FROM member_records WHERE tenant_id=? AND member_id='M1'", tenant);
            assertThat(row.get("CARE_MANAGER")).isEqualTo("New");
            assertThat(row.get("SOURCE_VERSION")).isEqualTo("v2");
            assertThat(row.get("DO_NOT_CONTACT")).isEqualTo(true);
            assertThat(row.get("OPEN_GAPS_COUNT")).isEqualTo(1);
            assertThat(priority.forCareManager(tenant, "Old", 10).get("eligible_count")).isEqualTo(0);
            assertThat(priority.forCareManager(tenant, "New", 10).get("eligible_count")).isEqualTo(0);
        }
    }

    @Test void equalTimePrefersV2AndOlderV2CannotOverwriteNewerV1() throws Exception {
        JsonNode v1 = mapper.readTree("""
                {"snapshot_date":"2026-12-11","data":[{"mbr_id":"M1","care_manager":"Old"}]}
                """);
        JsonNode v2 = mapper.readTree("""
                {"api_version":"v2","data":[{"member_id":"M1","assigned_cm":"New",
                "source_updated_at":"2026-12-11T00:00:00Z"}]}
                """);
        merge.merge("a", page(v1)); merge.merge("a", page(v2));
        merge.merge("b", page(v2)); merge.merge("b", page(v1));
        assertThat(jdbc.queryForList("SELECT source_version FROM member_records WHERE member_id='M1'", String.class))
                .containsExactlyInAnyOrder("v2", "v2");
        ((com.fasterxml.jackson.databind.node.ObjectNode) v2.path("data").get(0)).put("source_updated_at", "2026-11-02T00:00:00Z");
        merge.merge("c", page(v1)); merge.merge("c", page(v2));
        assertThat(jdbc.queryForObject("SELECT source_version FROM member_records WHERE tenant_id='c'", String.class)).isEqualTo("v1");
    }

    @Test void disabledVersionAndUnknownConsentFailClosed() throws Exception {
        var disabled = new MemberSchemaAdapter(mapper, new ClassPathResource("corvana-schema.json"), "none");
        JsonNode row = mapper.readTree("""
                {"member_id":"M1","source_updated_at":"2026-12-16T00:00:00Z","consent":{"outreach":"unknown"}}
                """);
        assertThat(disabled.normalize("v2", row, null)).isNull();
        var enabled = new MemberSchemaAdapter(mapper, new ClassPathResource("corvana-schema.json"), "v2");
        assertThat(enabled.normalize("v2", row, null).payload().path("contact_prefs").path("do_not_contact").isNull()).isTrue();
    }

    @Test void newVersionCanBeConfiguredWithoutChangingJava() throws Exception {
        String config = """
                {"versionPath":"/api_version","defaultVersion":"v1","precedence":["v1","v3"],
                "versions":{"v3":{"timestamp":"/changed","fields":{"mbr_id":"/id","care_manager":"/owner"},
                "consent":{"status":"/permission","channels":"/channels","granted":"yes","revoked":"no",
                "channelNames":{"phone":"call","sms":"text","mail":"post"}},
                "gaps":{"array":"/gaps","measure":"/code","status":"/state","open":"O","closed":"C"}}}}
                """;
        var adapter = new MemberSchemaAdapter(mapper, new ByteArrayResource(config.getBytes(StandardCharsets.UTF_8)), "v3");
        var normalized = adapter.normalize("v3", mapper.readTree("""
                {"id":"M3","owner":"CM","changed":"2026-12-16T00:00:00Z","permission":"yes",
                "channels":["call"],"gaps":[{"code":"A","state":"O"}]}
                """), null);
        assertThat(normalized.id()).isEqualTo("M3");
        assertThat(normalized.payload().path("contact_prefs").path("phone").asBoolean()).isTrue();
        assertThat(normalized.payload().path("open_gaps").get(0).asText()).isEqualTo("A");
    }

    @Test void unknownSchemaIsQuarantinedAndCanBeReplayedAfterMappingApproval() throws Exception {
        JsonNode page = mapper.readTree("""
                {"api_version":"v3","data":[{"member_id":"M9","assigned_cm":"New",
                "source_updated_at":"2026-12-20T00:00:00Z",
                "consent":{"outreach":"revoked","channels":[]},"gaps":[]}]}
                """);
        assertThat(merge.merge("quarantine-test", page(page)).rejectedRows()).isEqualTo(1);
        merge.merge("quarantine-test", page(page));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM schema_quarantine WHERE tenant_id=?", Integer.class,
                "quarantine-test")).isEqualTo(1);
        String key = jdbc.queryForObject("SELECT page_key FROM schema_quarantine WHERE tenant_id=?",
                String.class, "quarantine-test");
        var config = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(
                new ClassPathResource("corvana-schema.json").getInputStream());
        ((com.fasterxml.jackson.databind.node.ArrayNode) config.path("precedence")).add("v3");
        ((com.fasterxml.jackson.databind.node.ObjectNode) config.path("versions"))
                .set("v3", config.path("versions").path("v2").deepCopy());
        var adapter = new MemberSchemaAdapter(mapper,
                new ByteArrayResource(mapper.writeValueAsBytes(config)), "v3");
        var approved = new MergeService(jdbc, mapper, adapter);
        assertThat(approved.replayQuarantine("quarantine-test", key).membersAdded()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM schema_quarantine WHERE tenant_id=?", Integer.class,
                "quarantine-test")).isZero();
        assertThat(jdbc.queryForObject("SELECT do_not_contact FROM member_records WHERE tenant_id=? AND member_id=?",
                Boolean.class, "quarantine-test", "M9")).isTrue();
    }

    private S3ExportReader.ExportSet page(JsonNode page) {
        return new S3ExportReader.ExportSet(List.of(new S3ExportReader.SourceJson("test", page)), null, null);
    }
}

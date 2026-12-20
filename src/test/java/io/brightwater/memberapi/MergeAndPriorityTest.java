package io.brightwater.memberapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"app.api-key=test-key", "spring.datasource.url=jdbc:h2:mem:merge-tests;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class MergeAndPriorityTest {
    @Autowired MergeService merge;
    @Autowired PriorityService priority;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void clearDatabase() {
        jdbc.update("DELETE FROM claim_records");
        jdbc.update("DELETE FROM member_records");
        jdbc.update("DELETE FROM source_metadata");
        jdbc.update("DELETE FROM ingestion_runs");
    }

    @Test
    void latestEventWinsInEitherArrivalOrder() {
        var old = exports(page("2026-12-10", member("M1", 1.2, false, "active", true)), emptyClaims());
        var newer = exports(page("2026-12-11", member("M1", 3.1, false, "active", true)), emptyClaims());
        merge.merge("tenant-a", old);
        merge.merge("tenant-a", newer);
        merge.merge("tenant-b", newer);
        merge.merge("tenant-b", old);

        assertThat(risk("tenant-a", "M1")).isEqualTo(3.1);
        assertThat(risk("tenant-b", "M1")).isEqualTo(3.1);
        assertThat(count("member_records", "tenant-a")).isEqualTo(1);
        assertThat(count("member_records", "tenant-b")).isEqualTo(1);
    }

    @Test
    void equalTimeConflictsHaveAnOrderIndependentWinner() {
        var first = exports(page("2026-12-11", member("M1", 1.2, false, "active", true)), emptyClaims());
        var second = exports(page("2026-12-11", member("M1", 2.4, false, "active", true)), emptyClaims());
        merge.merge("tenant-a", first);
        merge.merge("tenant-a", second);
        merge.merge("tenant-b", second);
        merge.merge("tenant-b", first);
        assertThat(risk("tenant-a", "M1")).isEqualTo(risk("tenant-b", "M1"));
        assertThat(count("member_records", "tenant-a")).isEqualTo(1);
    }

    @Test
    void replayDoesNotDuplicateMembersOrClaims() {
        ObjectNode claims = mapper.createObjectNode();
        claims.putArray("data").addObject().put("mbr_id", "M1").put("code", "A1")
                .put("service_date", "2026-12-01").put("received_date", "2026-12-03").put("note", "synthetic");
        var data = exports(page("2026-12-11", member("M1", 2.0, false, "active", true)), claims);
        merge.merge("brightwater", data);
        ImportResult replay = merge.merge("brightwater", data);
        assertThat(replay.membersAdded()).isZero();
        assertThat(replay.membersUpdated()).isZero();
        assertThat(replay.claimsAdded()).isZero();
        assertThat(replay.claimsDuplicates()).isEqualTo(1);
        assertThat(count("member_records", "brightwater")).isEqualTo(1);
        assertThat(count("claim_records", "brightwater")).isEqualTo(1);
    }

    @Test
    void priorityRespectsConsentAndEnrollmentAndRanksByRisk() {
        var data = exports(page("2026-12-11",
                member("LOW", 1.0, false, "active", true),
                member("HIGH", 3.0, false, "active", true),
                member("OPTED_OUT", 5.0, true, "active", true),
                member("DECEASED", 6.0, false, "deceased", true),
                member("NO_CHANNEL", 7.0, false, "active", false)), emptyClaims());
        merge.merge("brightwater", data);
        Map<String, Object> result = priority.forCareManager("brightwater", "Manager A", 20);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.get("data");
        assertThat(rows).extracting(row -> row.get("mbr_id")).containsExactly("HIGH", "LOW");
        assertThat(result.get("eligible_count")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, Integer> excluded = (Map<String, Integer>) result.get("excluded_counts");
        assertThat(excluded.values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(3);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_DATA_DIR", matches = ".+")
    void suppliedExportFilesCanBeReplayed() throws IOException {
        Path directory = Path.of(System.getenv("TEST_DATA_DIR"));
        List<S3ExportReader.SourceJson> pages = new ArrayList<>();
        try (var paths = Files.list(directory)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().matches("members_page_\\d+\\.json"))
                    .sorted(Comparator.comparing(Path::toString)).toList()) {
                pages.add(new S3ExportReader.SourceJson(path.getFileName().toString(), mapper.readTree(path.toFile())));
            }
        }
        var claims = new S3ExportReader.SourceJson("recent_claims.json", mapper.readTree(directory.resolve("recent_claims.json").toFile()));
        var metadata = new S3ExportReader.SourceJson("metadata.json", mapper.readTree(directory.resolve("metadata.json").toFile()));
        var data = new S3ExportReader.ExportSet(pages, claims, metadata);
        ImportResult initial = merge.merge("brightwater", data);
        ImportResult replay = merge.merge("brightwater", data);
        assertThat(pages).hasSize(5);
        assertThat(initial.membersAdded()).isEqualTo(112);
        assertThat(initial.claimsAdded()).isEqualTo(8);
        assertThat(replay.membersAdded()).isZero();
        assertThat(replay.membersUpdated()).isZero();
        assertThat(replay.claimsAdded()).isZero();
        assertThat(count("member_records", "brightwater")).isEqualTo(112);
        assertThat(count("claim_records", "brightwater")).isEqualTo(8);
    }

    private double risk(String tenant, String member) {
        return jdbc.queryForObject("SELECT risk_score FROM member_records WHERE tenant_id=? AND member_id=?", Double.class, tenant, member);
    }

    private int count(String table, String tenant) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE tenant_id=?", Integer.class, tenant);
    }

    private ObjectNode member(String id, double risk, boolean optOut, String status, boolean channel) {
        ObjectNode row = mapper.createObjectNode();
        row.put("mbr_id", id).put("care_manager", "Manager A").put("risk_score", risk).put("enrollment_status", status);
        row.putArray("open_gaps").add("GAP");
        row.putNull("last_contact_at");
        row.putObject("contact_prefs").put("do_not_contact", optOut).put("phone", channel).put("sms", false);
        return row;
    }

    private ObjectNode page(String date, JsonNode... members) {
        ObjectNode page = mapper.createObjectNode().put("snapshot_date", date);
        ArrayNode data = page.putArray("data");
        for (JsonNode member : members) data.add(member);
        return page;
    }

    private ObjectNode emptyClaims() {
        ObjectNode claims = mapper.createObjectNode();
        claims.putArray("data");
        return claims;
    }

    private S3ExportReader.ExportSet exports(JsonNode page, JsonNode claims) {
        ObjectNode metadata = mapper.createObjectNode();
        metadata.putObject("fields");
        return new S3ExportReader.ExportSet(List.of(new S3ExportReader.SourceJson("members.json", page)),
                new S3ExportReader.SourceJson("claims.json", claims), new S3ExportReader.SourceJson("metadata.json", metadata));
    }
}

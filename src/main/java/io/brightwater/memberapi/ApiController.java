package io.brightwater.memberapi;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping
public class ApiController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final PriorityService priorityService;
    private final S3IngestionService ingestionService;
    private final MergeService mergeService;
    private final String defaultTenant;

    public ApiController(JdbcTemplate jdbc, ObjectMapper mapper, PriorityService priorityService,
                         S3IngestionService ingestionService, MergeService mergeService,
                         @Value("${app.default-tenant:brightwater}") String defaultTenant) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.priorityService = priorityService;
        this.ingestionService = ingestionService;
        this.mergeService = mergeService;
        this.defaultTenant = defaultTenant;
    }

    @GetMapping("/healthz")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, String>> ready() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return ResponseEntity.ok(Map.of("status", "ready"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "not_ready"));
        }
    }

    @GetMapping("/v1/members")
    public Map<String, Object> exportMembers(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(required = false, name = "care_manager") String careManager,
            @RequestParam(required = false) String q,
            @RequestParam(required = false, name = "enrollment_status") String enrollmentStatus) {
        if (page < 1 || page > 1_000_000) throw new IllegalArgumentException("Invalid page");
        int pageSize = 25;
        Map<String, Object> result = searchMembers(defaultTenant, careManager, enrollmentStatus, q,
                (page - 1) * pageSize, pageSize);
        @SuppressWarnings("unchecked")
        Map<String, Object> pagination = (Map<String, Object>) result.get("pagination");
        int total = ((Number) pagination.get("total")).intValue();
        int totalPages = (total + pageSize - 1) / pageSize;
        if (totalPages > 0 && page > totalPages) throw new NotFoundException();
        java.sql.Date snapshot = jdbc.queryForObject("SELECT MAX(snapshot_date) FROM member_records WHERE tenant_id=?",
                java.sql.Date.class, defaultTenant);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("snapshot_date", snapshot == null ? null : snapshot.toLocalDate().toString());
        response.put("page", page);
        response.put("page_size", pageSize);
        response.put("total_pages", totalPages);
        response.put("next_page", page < totalPages ? page + 1 : null);
        response.put("data", result.get("data"));
        return response;
    }

    @GetMapping("/v1/members/{memberId}")
    public Map<String, Object> getDefaultMember(@PathVariable String memberId) {
        return getMember(defaultTenant, memberId);
    }

    @GetMapping("/v1/claims/recent")
    public Map<String, Object> exportRecentClaims(
            @RequestParam(required = false, name = "member_id") String memberId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "25") int limit) {
        return recentClaims(defaultTenant, memberId, offset, limit);
    }

    @GetMapping("/v1/metadata")
    public Map<String, Object> metadata() {
        List<String> rows = jdbc.query("SELECT payload FROM source_metadata WHERE tenant_id=?",
                (rs, rowNum) -> rs.getString("payload"), defaultTenant);
        Map<String, Object> source = rows.isEmpty() ? Map.of() : parsePayload(rows.getFirst());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("api_version", "v1");
        response.put("tenant_id", defaultTenant);
        response.put("endpoints", List.of("GET /v1/members?page=1", "GET /v1/members/{memberId}",
                "GET /v1/claims/recent", "GET /v1/metadata",
                "GET /v1/tenants/{tenantId}/members", "GET /v1/tenants/{tenantId}/care-managers/{careManager}/priority"));
        response.put("fields", source.getOrDefault("fields", Map.of()));
        response.put("merge_policy", Map.of("member_key", "tenant_id + mbr_id", "event_time", "record event_time or snapshot_date at UTC midnight",
                "equal_time", "canonical payload order", "claim_key", "SHA-256 of tenant and canonical claim payload"));
        return response;
    }

    @GetMapping("/v1/tenants/{tenantId}/members/{memberId}")
    public Map<String, Object> getMember(@PathVariable String tenantId, @PathVariable String memberId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT tenant_id, member_id, event_time, payload, data_quality_status, source_version
                FROM member_records WHERE tenant_id=? AND member_id=?
                """, this::mapMember, tenantId, memberId);
        if (rows.isEmpty()) throw new NotFoundException();
        attachClaims(tenantId, rows);
        return rows.getFirst();
    }

    @GetMapping("/v1/tenants/{tenantId}/members")
    public Map<String, Object> searchMembers(
            @PathVariable String tenantId,
            @RequestParam(required = false, name = "care_manager") String careManager,
            @RequestParam(required = false, name = "enrollment_status") String enrollmentStatus,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "25") int limit) {
        validatePage(offset, limit);
        StringBuilder where = new StringBuilder(" WHERE tenant_id=?");
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (careManager != null && !careManager.isBlank()) {
            where.append(" AND care_manager=?");
            args.add(careManager);
        }
        if (enrollmentStatus != null && !enrollmentStatus.isBlank()) {
            where.append(" AND enrollment_status=?");
            args.add(enrollmentStatus);
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND LOWER(payload) LIKE ?");
            args.add("%" + q.toLowerCase() + "%");
        }
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM member_records" + where, Integer.class, args.toArray());
        args.add(limit);
        args.add(offset);
        List<Map<String, Object>> data = jdbc.query("""
                SELECT tenant_id, member_id, event_time, payload, data_quality_status, source_version
                FROM member_records
                """ + where + " ORDER BY member_id LIMIT ? OFFSET ?", this::mapMember, args.toArray());
        attachClaims(tenantId, data);
        return Map.of("tenant_id", tenantId, "data", data,
                "pagination", Map.of("offset", offset, "limit", limit, "total", total == null ? 0 : total));
    }

    @GetMapping("/v1/tenants/{tenantId}/care-managers/{careManager}/priority")
    public Map<String, Object> priorityList(
            @PathVariable String tenantId,
            @PathVariable String careManager,
            @RequestParam(defaultValue = "100") int limit) {
        validatePage(0, limit);
        Map<String, Object> result = priorityService.forCareManager(tenantId, careManager, limit);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> data = (List<Map<String, Object>>) result.get("data");
        attachClaims(tenantId, data);
        return result;
    }

    @GetMapping("/v1/tenants/{tenantId}/claims/recent")
    public Map<String, Object> recentClaims(
            @PathVariable String tenantId,
            @RequestParam(required = false, name = "member_id") String memberId,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "25") int limit) {
        validatePage(offset, limit);
        String where = " WHERE tenant_id=?";
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        if (memberId != null && !memberId.isBlank()) {
            where += " AND member_id=?";
            args.add(memberId);
        }
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM claim_records" + where, Integer.class, args.toArray());
        args.add(limit);
        args.add(offset);
        List<Map<String, Object>> data = jdbc.query("""
                SELECT tenant_id, claim_key, member_id, service_date, received_date, payload
                FROM claim_records
                """ + where + " ORDER BY received_date DESC, claim_key LIMIT ? OFFSET ?", this::mapClaim, args.toArray());
        return Map.of("tenant_id", tenantId, "data", data,
                "pagination", Map.of("offset", offset, "limit", limit, "total", total == null ? 0 : total));
    }

    @PostMapping("/v1/admin/tenants/{tenantId}/ingest")
    public Map<String, Object> importFromS3(@PathVariable String tenantId) {
        return ingestionService.importConfiguredFiles(tenantId);
    }

    @PostMapping("/v1/admin/tenants/{tenantId}/ingest/members")
    public Map<String, Object> importMemberPage(@PathVariable String tenantId, @RequestBody JsonNode page) {
        if (!page.isObject() || !page.path("data").isArray()) throw new IllegalArgumentException("Invalid member page");
        return ingestionService.importFiles(tenantId, "api:member-page", () -> new S3ExportReader.ExportSet(
                List.of(new S3ExportReader.SourceJson("api:member-page", page)), null, null));
    }

    @GetMapping("/v1/admin/tenants/{tenantId}/schema-quarantine")
    public List<Map<String, Object>> quarantineStatus(@PathVariable String tenantId) {
        return jdbc.query("""
                SELECT page_key, reason, created_at FROM schema_quarantine
                WHERE tenant_id=? ORDER BY created_at DESC LIMIT 100
                """, (rs, n) -> Map.of("page_key", rs.getString("page_key"), "reason", rs.getString("reason"),
                "created_at", rs.getTimestamp("created_at").toInstant().toString()), tenantId);
    }

    @PostMapping("/v1/admin/tenants/{tenantId}/schema-quarantine/{pageKey}/replay")
    public ImportResult replayQuarantine(@PathVariable String tenantId, @PathVariable String pageKey) {
        return mergeService.replayQuarantine(tenantId, pageKey);
    }

    @GetMapping("/v1/admin/tenants/{tenantId}/status")
    public Map<String, Object> status(@PathVariable String tenantId) {
        long members = jdbc.queryForObject("SELECT COUNT(*) FROM member_records WHERE tenant_id=?", Long.class, tenantId);
        long claims = jdbc.queryForObject("SELECT COUNT(*) FROM claim_records WHERE tenant_id=?", Long.class, tenantId);
        long qualityIssues = jdbc.queryForObject("SELECT COUNT(*) FROM member_records WHERE tenant_id=? AND data_quality_status<>'valid'", Long.class, tenantId);
        List<Map<String, Object>> runs = jdbc.query("""
                SELECT run_id, status, started_at, finished_at, source_keys, rows_seen, members_added,
                    members_updated, members_unchanged, claims_added, claims_updated, claims_duplicates, rejected_rows, conflict_ties, failure_code
                FROM ingestion_runs WHERE tenant_id=? ORDER BY started_at DESC LIMIT 1
                """, this::mapRun, tenantId);
        return Map.of("tenant_id", tenantId, "member_count", members, "claim_count", claims,
                "data_quality_member_count", qualityIssues, "last_run", runs.isEmpty() ? Map.of() : runs.getFirst());
    }

    private Map<String, Object> mapMember(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> result = parsePayload(rs.getString("payload"));
        result.put("tenant_id", rs.getString("tenant_id"));
        result.put("mbr_id", rs.getString("member_id"));
        result.put("event_time", rs.getTimestamp("event_time").toInstant().toString());
        result.put("data_quality_status", rs.getString("data_quality_status"));
        result.put("source_version", rs.getString("source_version"));
        return result;
    }

    private Map<String, Object> mapClaim(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> result = parsePayload(rs.getString("payload"));
        result.put("tenant_id", rs.getString("tenant_id"));
        result.put("claim_key", rs.getString("claim_key"));
        return result;
    }

    private void attachClaims(String tenantId, List<Map<String, Object>> members) {
        if (members.isEmpty()) return;
        List<Object> args = new ArrayList<>();
        args.add(tenantId);
        members.forEach(member -> args.add(member.get("mbr_id")));
        String placeholders = String.join(",", Collections.nCopies(members.size(), "?"));
        List<Map<String, Object>> claims = jdbc.query("""
                SELECT tenant_id, claim_key, member_id, payload, claim_count FROM (
                    SELECT tenant_id, claim_key, member_id, payload,
                        COUNT(*) OVER (PARTITION BY member_id) AS claim_count,
                        ROW_NUMBER() OVER (PARTITION BY member_id ORDER BY received_date DESC, claim_key) AS rn
                    FROM claim_records WHERE tenant_id=? AND member_id IN (
                """ + placeholders + ") ) ranked WHERE rn<=20 ORDER BY member_id, rn", (rs, rowNum) -> {
                    Map<String, Object> claim = mapClaim(rs, rowNum);
                    claim.put("_member_id", rs.getString("member_id"));
                    claim.put("_claim_count", rs.getInt("claim_count"));
                    return claim;
                }, args.toArray());
        Map<String, List<Map<String, Object>>> byMember = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (Map<String, Object> claim : claims) {
            String member = (String) claim.remove("_member_id");
            int count = (Integer) claim.remove("_claim_count");
            byMember.computeIfAbsent(member, ignored -> new ArrayList<>()).add(claim);
            counts.put(member, count);
        }
        for (Map<String, Object> member : members) {
            String id = (String) member.get("mbr_id");
            member.put("recent_claims", byMember.getOrDefault(id, List.of()));
            member.put("claim_count", counts.getOrDefault(id, 0));
        }
    }

    private Map<String, Object> mapRun(ResultSet rs, int rowNum) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("run_id", rs.getString("run_id"));
        result.put("status", rs.getString("status"));
        result.put("started_at", instant(rs.getTimestamp("started_at")));
        result.put("finished_at", instant(rs.getTimestamp("finished_at")));
        result.put("source_keys", rs.getString("source_keys"));
        result.put("rows_seen", rs.getInt("rows_seen"));
        result.put("members_added", rs.getInt("members_added"));
        result.put("members_updated", rs.getInt("members_updated"));
        result.put("members_unchanged", rs.getInt("members_unchanged"));
        result.put("claims_added", rs.getInt("claims_added"));
        result.put("claims_updated", rs.getInt("claims_updated"));
        result.put("claims_duplicates", rs.getInt("claims_duplicates"));
        result.put("rejected_rows", rs.getInt("rejected_rows"));
        result.put("conflict_ties", rs.getInt("conflict_ties"));
        result.put("failure_code", rs.getString("failure_code"));
        return result;
    }

    private Map<String, Object> parsePayload(String payload) {
        try {
            return mapper.readValue(payload, new TypeReference<>() {});
        } catch (IOException e) {
            throw new IllegalStateException("Stored record could not be decoded");
        }
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static void validatePage(int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("offset must be non-negative and limit must be 1..100");
    }

    public static class NotFoundException extends RuntimeException {}
}

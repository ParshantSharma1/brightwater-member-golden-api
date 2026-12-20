package io.brightwater.memberapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MergeService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final MemberSchemaAdapter schemas;

    public MergeService(JdbcTemplate jdbc, ObjectMapper mapper, MemberSchemaAdapter schemas) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.schemas = schemas;
    }

    @Transactional
    public synchronized ImportResult merge(String tenantId, S3ExportReader.ExportSet exports) {
        lockTenant(tenantId);
        int rowsSeen = 0;
        int added = 0;
        int updated = 0;
        int unchanged = 0;
        int rejected = 0;
        int conflictTies = 0;

        List<MemberEvent> events = new ArrayList<>();
        for (S3ExportReader.SourceJson source : exports.memberPages()) {
            JsonNode document = source.document();
            if (!document.path("data").isArray()) {
                quarantine(tenantId, document, "invalid_envelope");
                rejected++;
                continue;
            }
            String version = schemas.version(document);
            if (!schemas.enabled(version)) {
                quarantine(tenantId, document, "unsupported_schema");
                rejected += Math.max(1, document.path("data").size());
                continue;
            }
            JsonNode snapshotNode = document.get("snapshot_date");
            boolean pageQuarantined = false;
            for (JsonNode row : document.path("data")) {
                rowsSeen++;
                MemberSchemaAdapter.Normalized normalized = schemas.normalize(version, row, snapshotNode);
                if (normalized == null) {
                    if (!pageQuarantined) {
                        quarantine(tenantId, document, "invalid_member");
                        pageQuarantined = true;
                    }
                    rejected++;
                    continue;
                }
                events.add(new MemberEvent(normalized.id(), normalized.snapshot(), normalized.time(),
                        canonical(normalized.payload()), normalized.version()));
            }
        }

        // Sort before merging so duplicate rows in one batch do not depend on file order.
        events.sort(Comparator.comparing(MemberEvent::memberId)
                .thenComparing(MemberEvent::eventTime)
                .thenComparingInt(event -> schemas.precedence(event.version()))
                .thenComparing(MemberEvent::payload));
        for (MemberEvent event : events) {
            MemberState current = findMember(tenantId, event.memberId());
            if (current == null) {
                insertMember(tenantId, event);
                added++;
            } else if (event.eventTime().isAfter(current.eventTime())) {
                updateMember(tenantId, event);
                updated++;
            } else if (event.eventTime().isBefore(current.eventTime())) {
                unchanged++;
            } else if (event.payload().equals(current.payload()) && event.version().equals(current.version())) {
                unchanged++;
            } else {
                conflictTies++;
                int versionOrder = Integer.compare(schemas.precedence(event.version()), schemas.precedence(current.version()));
                // Prefer the configured schema at equal event times, then canonical JSON.
                if (versionOrder > 0 || (versionOrder == 0 && event.payload().compareTo(current.payload()) > 0)) {
                    updateMember(tenantId, event);
                    updated++;
                } else {
                    unchanged++;
                }
            }
        }

        int claimsSeen = 0;
        int claimsAdded = 0;
        int claimsUpdated = 0;
        int claimsDuplicates = 0;
        JsonNode claimRows = exports.claims() == null ? null : exports.claims().document().path("data");
        if (claimRows != null) {
        if (!claimRows.isArray()) {
            rejected++;
        } else {
            for (JsonNode claim : claimRows) {
                claimsSeen++;
                if (!claim.isObject() || claim.path("mbr_id").asText("").isBlank()) {
                    rejected++;
                    continue;
                }
                String payload = canonical(claim);
                String sourceClaimId = claim.path("claim_id").asText("").trim();
                String claimKey = sha256(tenantId + "\n" + (sourceClaimId.isEmpty() ? payload : "id:" + sourceClaimId));
                LocalDate serviceDate = parseDate(claim.get("service_date"));
                LocalDate receivedDate = parseDate(claim.get("received_date"));
                Instant claimTime = claim.has("event_time") ? parseInstant(claim.get("event_time"))
                        : receivedDate == null ? null : receivedDate.atStartOfDay(ZoneOffset.UTC).toInstant();
                if (claimTime == null) {
                    rejected++;
                    continue;
                }
                List<ExistingMember> existingClaims = jdbc.query(
                        "SELECT event_time, payload FROM claim_records WHERE tenant_id=? AND claim_key=?",
                        (rs, rowNum) -> new ExistingMember(rs.getTimestamp("event_time").toInstant(), rs.getString("payload")),
                        tenantId, claimKey);
                if (!existingClaims.isEmpty()) {
                    ExistingMember existing = existingClaims.getFirst();
                    if (claimTime.isAfter(existing.eventTime()) || (claimTime.equals(existing.eventTime())
                            && payload.compareTo(existing.payload()) > 0)) {
                        jdbc.update("""
                                UPDATE claim_records SET member_id=?, event_time=?, service_date=?, received_date=?, payload=?
                                WHERE tenant_id=? AND claim_key=?
                                """, claim.path("mbr_id").asText().trim(), Timestamp.from(claimTime), sqlDate(serviceDate),
                                sqlDate(receivedDate), payload, tenantId, claimKey);
                        claimsUpdated++;
                        if (claimTime.equals(existing.eventTime()) && !payload.equals(existing.payload())) conflictTies++;
                    } else {
                        claimsDuplicates++;
                        if (claimTime.equals(existing.eventTime()) && !payload.equals(existing.payload())) conflictTies++;
                    }
                } else {
                    jdbc.update("""
                            INSERT INTO claim_records(tenant_id, claim_key, member_id, event_time, service_date, received_date, payload)
                            VALUES (?, ?, ?, ?, ?, ?, ?)
                            """, tenantId, claimKey, claim.path("mbr_id").asText().trim(), Timestamp.from(claimTime),
                            sqlDate(serviceDate), sqlDate(receivedDate), payload);
                    claimsAdded++;
                }
            }
        }
        }

        if (exports.metadata() != null) {
        JsonNode safeMetadata = safeMetadata(exports.metadata().document());
        int metadataUpdated = jdbc.update("UPDATE source_metadata SET payload=?, updated_at=CURRENT_TIMESTAMP WHERE tenant_id=?",
                canonical(safeMetadata), tenantId);
        if (metadataUpdated == 0) {
            jdbc.update("INSERT INTO source_metadata(tenant_id, payload, updated_at) VALUES (?, ?, CURRENT_TIMESTAMP)",
                    tenantId, canonical(safeMetadata));
        }
        }

        return new ImportResult(rowsSeen, added, updated, unchanged, claimsSeen, claimsAdded, claimsUpdated,
                claimsDuplicates, rejected, conflictTies);
    }

    // Retain the original page for controlled replay after a mapping is fixed.
    // The hash is tenant-scoped and never logged with the payload.
    private void quarantine(String tenantId, JsonNode document, String reason) {
        String payload = canonical(document);
        String key = sha256(tenantId + "\n" + payload);
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM schema_quarantine WHERE tenant_id=? AND page_key=?", Integer.class, tenantId, key);
        if (count == null || count == 0) {
            jdbc.update("""
                    INSERT INTO schema_quarantine(tenant_id, page_key, reason, payload, created_at)
                    VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
                    """, tenantId, key, reason, payload);
        }
    }

    @Transactional
    public synchronized ImportResult replayQuarantine(String tenantId, String key) {
        lockTenant(tenantId);
        List<String> pages = jdbc.query(
                "SELECT payload FROM schema_quarantine WHERE tenant_id=? AND page_key=?",
                (rs, rowNum) -> rs.getString("payload"), tenantId, key);
        if (pages.isEmpty()) throw new ApiController.NotFoundException();
        JsonNode page = readTree(pages.getFirst());
        ImportResult result = merge(tenantId, new S3ExportReader.ExportSet(
                List.of(new S3ExportReader.SourceJson("quarantine", page)), null, null));
        if (result.rejectedRows() == 0) {
            jdbc.update("DELETE FROM schema_quarantine WHERE tenant_id=? AND page_key=?", tenantId, key);
        }
        return result;
    }

    private MemberState findMember(String tenantId, String memberId) {
        List<MemberState> rows = jdbc.query("SELECT event_time, payload, source_version FROM member_records WHERE tenant_id = ? AND member_id = ?",
                (rs, rowNum) -> new MemberState(rs.getTimestamp("event_time").toInstant(), rs.getString("payload"), rs.getString("source_version")), tenantId, memberId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void lockTenant(String tenantId) {
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            if (connection.getMetaData().getDatabaseProductName().equalsIgnoreCase("PostgreSQL")) {
                try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
                    statement.setString(1, "member-golden-api:" + tenantId);
                    statement.execute();
                }
            }
            return null;
        });
    }

    private void insertMember(String tenantId, MemberEvent event) {
        jdbc.update(memberSql(), memberValues(tenantId, event));
    }

    private void updateMember(String tenantId, MemberEvent event) {
        Object[] values = memberValues(tenantId, event);
        jdbc.update("""
                UPDATE member_records SET event_time=?, snapshot_date=?, payload=?, care_manager=?, enrollment_status=?,
                    risk_score=?, open_gaps_count=?, last_contact_at=?, consent_known=?, do_not_contact=?,
                    phone_allowed=?, sms_allowed=?, data_quality_status=?, mail_allowed=?, source_version=?, updated_at=CURRENT_TIMESTAMP
                WHERE tenant_id=? AND member_id=?
                """, values[2], values[3], values[4], values[5], values[6], values[7], values[8], values[9],
                values[10], values[11], values[12], values[13], values[14], values[15], values[16], tenantId, event.memberId());
    }

    private String memberSql() {
        return """
                INSERT INTO member_records(tenant_id, member_id, event_time, snapshot_date, payload, care_manager,
                    enrollment_status, risk_score, open_gaps_count, last_contact_at, consent_known, do_not_contact,
                    phone_allowed, sms_allowed, data_quality_status, mail_allowed, source_version, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                """;
    }

    private Object[] memberValues(String tenantId, MemberEvent event) {
        JsonNode row = readTree(event.payload());
        JsonNode prefs = row.path("contact_prefs");
        Boolean doNotContact = boolOrNull(prefs.get("do_not_contact"));
        Boolean phone = boolOrNull(prefs.get("phone"));
        Boolean sms = boolOrNull(prefs.get("sms"));
        Boolean mail = boolOrNull(prefs.get("mail"));
        boolean consentKnown = doNotContact != null && phone != null && sms != null;
        String status = row.path("enrollment_status").asText(null);
        Double risk = row.path("risk_score").isNumber() ? row.path("risk_score").asDouble() : null;
        int gaps = row.path("open_gaps").isArray() ? row.path("open_gaps").size() : -1;
        Instant lastContact = parseInstant(row.path("last_contact_at"));
        String quality = qualityStatus(row, consentKnown, risk, gaps, status);
        return new Object[]{tenantId, event.memberId(), Timestamp.from(event.eventTime()), sqlDate(event.snapshotDate()),
                event.payload(), blankToNull(row.path("care_manager").asText(null)), status, risk,
                gaps < 0 ? null : gaps, lastContact == null ? null : Timestamp.from(lastContact), consentKnown,
                doNotContact, phone, sms, quality, mail, event.version()};
    }

    private static String qualityStatus(JsonNode row, boolean consentKnown, Double risk, int gaps, String status) {
        List<String> issues = new ArrayList<>();
        if (row.path("care_manager").asText("").isBlank()) issues.add("missing_care_manager");
        if (risk == null || !Double.isFinite(risk)) issues.add("invalid_risk_score");
        if (gaps < 0) issues.add("invalid_open_gaps");
        if (!consentKnown) issues.add("unknown_consent");
        if (status == null || !List.of("active", "pending", "deceased").contains(status)) issues.add("invalid_enrollment_status");
        return issues.isEmpty() ? "valid" : String.join(",", issues);
    }

    private JsonNode safeMetadata(JsonNode document) {
        ObjectNode safe = JsonNodeFactory.instance.objectNode();
        for (String key : List.of("api_version", "endpoints", "pagination", "rate_limit", "fields")) {
            if (document.has(key)) safe.set(key, document.get(key));
        }
        return safe;
    }

    private String canonical(JsonNode node) {
        try {
            return mapper.writeValueAsString(sortRecursively(node));
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to serialize source record");
        }
    }

    private JsonNode sortRecursively(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.fields().forEachRemaining(entry -> sorted.put(entry.getKey(), sortRecursively(entry.getValue())));
            ObjectNode result = JsonNodeFactory.instance.objectNode();
            sorted.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            var result = JsonNodeFactory.instance.arrayNode();
            node.forEach(child -> result.add(sortRecursively(child)));
            return result;
        }
        return node;
    }

    private JsonNode readTree(String value) {
        try {
            return mapper.readTree(value);
        } catch (IOException e) {
            throw new IllegalStateException("Stored member record is invalid JSON");
        }
    }

    private static LocalDate parseDate(JsonNode node) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) return null;
        try {
            return LocalDate.parse(node.asText());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Instant parseInstant(JsonNode node) {
        if (node == null || node.isNull() || !node.isTextual() || node.asText().isBlank()) return null;
        try {
            return Instant.parse(node.asText());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static java.sql.Date sqlDate(LocalDate date) {
        return date == null ? null : java.sql.Date.valueOf(date);
    }

    private static Boolean boolOrNull(JsonNode node) {
        return node != null && node.isBoolean() ? node.asBoolean() : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }

    private record MemberEvent(String memberId, LocalDate snapshotDate, Instant eventTime, String payload, String version) {}
    private record MemberState(Instant eventTime, String payload, String version) {}
    private record ExistingMember(Instant eventTime, String payload) {}
}

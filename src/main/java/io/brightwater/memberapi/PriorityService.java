package io.brightwater.memberapi;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class PriorityService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Set<String> allowedChannels;

    public PriorityService(JdbcTemplate jdbc, ObjectMapper mapper,
                           @Value("${app.priority.allowed-channels:phone,sms,mail}") String channels) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.allowedChannels = Arrays.stream(channels.split(",")).map(String::trim).collect(Collectors.toUnmodifiableSet());
    }

    public Map<String, Object> forCareManager(String tenantId, String careManager, int limit) {
        List<MemberCandidate> all = jdbc.query("""
                SELECT member_id, payload, data_quality_status, enrollment_status, risk_score,
                    open_gaps_count, last_contact_at, consent_known, do_not_contact, phone_allowed, sms_allowed, mail_allowed, source_version
                FROM member_records WHERE tenant_id=? AND care_manager=?
                """, this::mapCandidate, tenantId, careManager);

        Map<String, Integer> excluded = new HashMap<>();
        List<MemberCandidate> eligible = new ArrayList<>();
        for (MemberCandidate candidate : all) {
            String reason = exclusionReason(candidate);
            if (reason == null) eligible.add(candidate);
            else excluded.merge(reason, 1, Integer::sum);
        }

        eligible.sort(Comparator
                .comparingInt((MemberCandidate c) -> "active".equals(c.status()) ? 0 : 1)
                .thenComparing(MemberCandidate::riskScore, Comparator.reverseOrder())
                .thenComparing(MemberCandidate::openGaps, Comparator.reverseOrder())
                .thenComparing(MemberCandidate::lastContact, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(MemberCandidate::memberId));

        List<Map<String, Object>> ranked = new ArrayList<>();
        int count = Math.min(limit, eligible.size());
        for (int i = 0; i < count; i++) {
            MemberCandidate candidate = eligible.get(i);
            Map<String, Object> row = new LinkedHashMap<>(candidate.payload());
            row.put("tenant_id", tenantId);
            row.put("source_version", candidate.version());
            row.put("priority_rank", i + 1);
            row.put("priority_reasons", reasons(candidate));
            ranked.add(row);
        }

        return Map.of(
                "tenant_id", tenantId,
                "care_manager", careManager,
                "eligible_count", eligible.size(),
                "returned_count", count,
                "excluded_counts", excluded,
                "priority_order", List.of("active before pending", "risk_score descending", "open_gaps count descending", "oldest or missing last_contact_at first", "mbr_id ascending"),
                "data", ranked);
    }

    private MemberCandidate mapCandidate(ResultSet rs, int rowNum) throws SQLException {
        String payload = rs.getString("payload");
        Map<String, Object> parsed;
        try {
            parsed = mapper.readValue(payload, new TypeReference<>() {});
        } catch (IOException e) {
            parsed = Map.of();
        }
        Double risk = rs.getObject("risk_score", Double.class);
        Integer gaps = rs.getObject("open_gaps_count", Integer.class);
        Timestamp timestamp = rs.getTimestamp("last_contact_at");
        Boolean doNotContact = rs.getObject("do_not_contact", Boolean.class);
        Boolean phone = rs.getObject("phone_allowed", Boolean.class);
        Boolean sms = rs.getObject("sms_allowed", Boolean.class);
        Boolean mail = rs.getObject("mail_allowed", Boolean.class);
        return new MemberCandidate(rs.getString("member_id"), parsed, rs.getString("data_quality_status"),
                rs.getString("enrollment_status"), risk, gaps, timestamp == null ? null : timestamp.toInstant(),
                rs.getBoolean("consent_known"), doNotContact, phone, sms, mail, rs.getString("source_version"));
    }

    private String exclusionReason(MemberCandidate c) {
        if (!"valid".equals(c.qualityStatus())) return "data_quality";
        if (!c.consentKnown()) return "consent_unknown";
        if (Boolean.TRUE.equals(c.doNotContact())) return "opted_out";
        boolean channel = (allowedChannels.contains("phone") && Boolean.TRUE.equals(c.phoneAllowed()))
                || (allowedChannels.contains("sms") && Boolean.TRUE.equals(c.smsAllowed()))
                || (allowedChannels.contains("mail") && Boolean.TRUE.equals(c.mailAllowed()));
        if (!channel) return "no_allowed_channel";
        if ("deceased".equals(c.status())) return "deceased";
        if (!"active".equals(c.status()) && !"pending".equals(c.status())) return "invalid_enrollment_status";
        if (c.riskScore() == null || c.openGaps() == null) return "data_quality";
        return null;
    }

    private List<String> reasons(MemberCandidate c) {
        List<String> reasons = new ArrayList<>();
        if ("pending".equals(c.status())) reasons.add("pending_enrollment_after_active_members");
        reasons.add("higher_risk_score_first");
        if (c.openGaps() > 0) reasons.add("open_care_gaps=" + c.openGaps());
        reasons.add(c.lastContact() == null ? "no_recorded_contact" : "least_recent_contact_first");
        return reasons;
    }

    private record MemberCandidate(String memberId, Map<String, Object> payload, String qualityStatus,
                                   String status, Double riskScore, Integer openGaps, Instant lastContact,
                                   boolean consentKnown, Boolean doNotContact, Boolean phoneAllowed, Boolean smsAllowed,
                                   Boolean mailAllowed, String version) {}
}

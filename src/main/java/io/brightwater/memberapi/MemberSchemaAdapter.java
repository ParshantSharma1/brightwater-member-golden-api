package io.brightwater.memberapi;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

/** Maps reviewed vendor schemas into the stable member API representation. */
@Component
public class MemberSchemaAdapter {
    private final JsonNode mapping;
    private final Set<String> enabled;
    private final ObjectMapper mapper;

    public MemberSchemaAdapter(ObjectMapper mapper,
            @Value("${app.schema.mapping-file}") Resource resource,
            @Value("${app.schema.enabled-versions:v2}") String versions) throws IOException {
        this.mapper = mapper;
        try (InputStream input = resource.getInputStream()) {
            this.mapping = mapper.readTree(input);
        }
        if (!mapping.path("versions").isObject() || !mapping.path("precedence").isArray()) {
            throw new IllegalArgumentException("Invalid schema mapping configuration");
        }
        this.enabled = new HashSet<>();
        Arrays.stream(versions.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(enabled::add);
        if (precedence("v1") < 0) throw new IllegalArgumentException("Schema precedence must include v1");
        Set<String> ordered = new HashSet<>();
        for (JsonNode version : mapping.path("precedence")) {
            if (!version.isTextual() || version.asText().isBlank() || !ordered.add(version.asText()))
                throw new IllegalArgumentException("Schema precedence must contain unique version names");
        }
        validatePointer(mapping.path("versionPath"));
        for (String version : enabled) {
            if ("none".equals(version)) continue;
            if (!mapping.path("versions").has(version) || precedence(version) < 0) {
                throw new IllegalArgumentException("Enabled schema must have a mapping and precedence");
            }
            if (!"v1".equals(version)) validateSpec(mapping.path("versions").path(version));
        }
    }

    private static void validateSpec(JsonNode spec) {
        validatePointer(spec.path("timestamp"));
        JsonNode fields = spec.path("fields");
        if (!fields.isObject() || !fields.has("mbr_id"))
            throw new IllegalArgumentException("Schema mapping requires a member identifier");
        Set<String> canonical = Set.of("mbr_id", "first_name", "last_name", "sex", "birth_year",
                "preferred_language", "phone", "care_manager", "risk_score", "enrollment_status",
                "last_contact_at", "last_contact_outcome");
        fields.fields().forEachRemaining(field -> {
            if (!canonical.contains(field.getKey())) throw new IllegalArgumentException("Unknown canonical field");
            validatePointer(field.getValue());
        });
        for (String name : new String[]{"status", "channels"}) validatePointer(spec.path("consent").path(name));
        for (String name : new String[]{"array", "measure", "status"}) validatePointer(spec.path("gaps").path(name));
        for (String name : new String[]{"granted", "revoked"})
            if (spec.path("consent").path(name).asText("").isBlank())
                throw new IllegalArgumentException("Missing consent value");
        for (String name : new String[]{"open", "closed"})
            if (spec.path("gaps").path(name).asText("").isBlank())
                throw new IllegalArgumentException("Missing gap status value");
    }

    private static void validatePointer(JsonNode value) {
        if (!value.isTextual() || !value.asText().startsWith("/"))
            throw new IllegalArgumentException("Schema mapping requires JSON pointers");
        JsonPointer.compile(value.asText());
    }

    public boolean enabled(String version) {
        return "v1".equals(version) || (enabled.contains(version) && mapping.path("versions").has(version));
    }

    public String version(JsonNode document) {
        return document.at(mapping.path("versionPath").asText("/api_version"))
                .asText(mapping.path("defaultVersion").asText("v1"));
    }

    public int precedence(String version) {
        int index = 0;
        for (JsonNode item : mapping.path("precedence")) {
            if (version.equals(item.asText())) return index;
            index++;
        }
        return -1;
    }

    public Normalized normalize(String version, JsonNode row, JsonNode snapshotNode) {
        if (!enabled(version) || !row.isObject()) return null;
        LocalDate snapshot = date(snapshotNode);
        if ("v1".equals(version)) {
            Instant time = row.has("event_time") ? instant(row.get("event_time"))
                    : snapshot == null ? null : snapshot.atStartOfDay(ZoneOffset.UTC).toInstant();
            String id = row.path("mbr_id").asText("").trim();
            return snapshot == null || time == null || id.isEmpty() ? null
                    : new Normalized(id, snapshot, time, version, row);
        }
        JsonNode spec = mapping.path("versions").path(version);
        Instant time = instant(pointer(row, spec.path("timestamp")));
        if (time == null || !spec.path("fields").isObject()) return null;
        ObjectNode normalized = mapper.createObjectNode();
        spec.path("fields").fields().forEachRemaining(field -> {
            JsonNode value = pointer(row, field.getValue());
            if (!value.isMissingNode()) normalized.set(field.getKey(), value);
        });
        String id = normalized.path("mbr_id").asText("").trim();
        if (id.isEmpty()) return null;
        normalized.put("event_time", time.toString());
        normalizeConsent(row, spec.path("consent"), normalized);
        normalizeGaps(row, spec.path("gaps"), normalized);
        return new Normalized(id, time.atZone(ZoneOffset.UTC).toLocalDate(), time, version, normalized);
    }

    private void normalizeConsent(JsonNode row, JsonNode spec, ObjectNode normalized) {
        JsonNode status = pointer(row, spec.path("status"));
        JsonNode channels = pointer(row, spec.path("channels"));
        ObjectNode prefs = normalized.putObject("contact_prefs");
        boolean revoked = status.isTextual() && status.asText().equals(spec.path("revoked").asText());
        boolean granted = status.isTextual() && status.asText().equals(spec.path("granted").asText());
        if (!revoked && !(granted && channels.isArray())) {
            prefs.putNull("do_not_contact");
            prefs.putNull("phone");
            prefs.putNull("sms");
            prefs.putNull("mail");
            return;
        }
        prefs.put("do_not_contact", revoked);
        for (String channel : new String[]{"phone", "sms", "mail"}) {
            String vendorName = spec.path("channelNames").path(channel).asText("");
            boolean allowed = granted && !vendorName.isEmpty() && contains(channels, vendorName);
            prefs.put(channel, allowed);
        }
    }

    private void normalizeGaps(JsonNode row, JsonNode spec, ObjectNode normalized) {
        JsonNode gaps = pointer(row, spec.path("array"));
        if (!gaps.isArray()) { normalized.putNull("open_gaps"); return; }
        ArrayNode open = mapper.createArrayNode();
        for (JsonNode gap : gaps) {
            String status = pointer(gap, spec.path("status")).asText("");
            String measure = pointer(gap, spec.path("measure")).asText("");
            if (measure.isBlank() || !(status.equals(spec.path("open").asText())
                    || status.equals(spec.path("closed").asText()))) {
                normalized.putNull("open_gaps");
                return;
            }
            if (status.equals(spec.path("open").asText())) open.add(measure);
        }
        normalized.set("open_gaps", open);
    }

    private static JsonNode pointer(JsonNode node, JsonNode path) {
        return path.isTextual() && path.asText().startsWith("/") ? node.at(path.asText())
                : com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static boolean contains(JsonNode array, String value) {
        for (JsonNode item : array) if (item.isTextual() && value.equals(item.asText())) return true;
        return false;
    }

    private static Instant instant(JsonNode node) {
        try { return node != null && node.isTextual() ? Instant.parse(node.asText()) : null; }
        catch (RuntimeException e) { return null; }
    }

    private static LocalDate date(JsonNode node) {
        try { return node != null && node.isTextual() ? LocalDate.parse(node.asText()) : null; }
        catch (RuntimeException e) { return null; }
    }

    public record Normalized(String id, LocalDate snapshot, Instant time, String version, JsonNode payload) {}
}

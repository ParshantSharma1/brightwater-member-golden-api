package io.brightwater.memberapi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class S3IngestionService {
    private static final Logger log = LoggerFactory.getLogger(S3IngestionService.class);
    private final S3ExportReader exportReader;
    private final MergeService mergeService;
    private final JdbcTemplate jdbc;
    private final String sourceKeys;

    public S3IngestionService(
            S3ExportReader exportReader,
            MergeService mergeService,
            JdbcTemplate jdbc,
            @Value("${app.s3.member-keys:members_page_1.json,members_page_2.json,members_page_3.json,members_page_4.json,members_page_5.json}") String memberKeys,
            @Value("${app.s3.claims-key:recent_claims.json}") String claimsKey,
            @Value("${app.s3.metadata-key:metadata.json}") String metadataKey) {
        this.exportReader = exportReader;
        this.mergeService = mergeService;
        this.jdbc = jdbc;
        this.sourceKeys = memberKeys + "," + claimsKey + "," + metadataKey;
    }

    public Map<String, Object> importConfiguredFiles(String tenantId) {
        return importFiles(tenantId, sourceKeys, exportReader::read);
    }

    public Map<String, Object> importFiles(String tenantId, String keys, ExportReader reader) {
        String runId = UUID.randomUUID().toString();
        Instant started = Instant.now();
        jdbc.update("INSERT INTO ingestion_runs(run_id, tenant_id, status, started_at, source_keys) VALUES (?, ?, 'running', ?, ?)",
                runId, tenantId, java.sql.Timestamp.from(started), keys);
        try {
            ImportResult result = mergeService.merge(tenantId, reader.read());
            Instant finished = Instant.now();
            jdbc.update("""
                    UPDATE ingestion_runs SET status='succeeded', finished_at=?, rows_seen=?, members_added=?,
                        members_updated=?, members_unchanged=?, claims_added=?, claims_updated=?, claims_duplicates=?,
                        rejected_rows=?, conflict_ties=? WHERE run_id=?
                    """, java.sql.Timestamp.from(finished), result.rowsSeen(), result.membersAdded(),
                    result.membersUpdated(), result.membersUnchanged(), result.claimsAdded(), result.claimsUpdated(), result.claimsDuplicates(),
                    result.rejectedRows(), result.conflictTies(), runId);
            log.info("event=import_completed run_id={} tenant_id={} rows_seen={} members_added={} members_updated={} claims_added={} claims_duplicates={} rejected_rows={} conflict_ties={}",
                    runId, tenantId, result.rowsSeen(), result.membersAdded(), result.membersUpdated(), result.claimsAdded(),
                    result.claimsDuplicates(), result.rejectedRows(), result.conflictTies());
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("run_id", runId);
            response.put("tenant_id", tenantId);
            response.put("status", "succeeded");
            response.put("started_at", started);
            response.put("finished_at", finished);
            response.put("result", result);
            return response;
        } catch (Exception e) {
            jdbc.update("UPDATE ingestion_runs SET status='failed', finished_at=?, failure_code=? WHERE run_id=?",
                    java.sql.Timestamp.from(Instant.now()), e.getClass().getSimpleName(), runId);
            log.warn("event=import_failed run_id={} tenant_id={} failure_code={}", runId, tenantId, e.getClass().getSimpleName());
            throw new ImportFailedException(runId);
        }
    }

    @FunctionalInterface
    public interface ExportReader {
        S3ExportReader.ExportSet read() throws Exception;
    }

    public static class ImportFailedException extends RuntimeException {
        public ImportFailedException(String runId) {
            super("Import failed; inspect admin status using run " + runId);
        }
    }
}

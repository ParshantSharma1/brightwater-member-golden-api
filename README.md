# Member Golden Records API

A Java 21 service that imports member pages, recent claims, and a field dictionary from private S3 objects. It maintains one member record per tenant and member ID, links recent claims, and provides consent-aware care manager priority lists. Brightwater is the default tenant.

## Run locally

Install Java 21 and Maven 3.9 or later. The default H2 database is in memory and is intended for local development.

```powershell
$env:APP_API_KEY = 'choose-a-long-random-local-key'
mvn clean test
mvn spring-boot:run
```

The service listens on port 8080 by default. Use the same key in the `X-API-Key` header for every `/v1` route. Health endpoints are public.

```powershell
Invoke-RestMethod http://localhost:8080/healthz
Invoke-RestMethod http://localhost:8080/readyz
$headers = @{ 'X-API-Key' = $env:APP_API_KEY }
Invoke-RestMethod -Headers $headers 'http://localhost:8080/v1/members?page=1'
```

The supplied synthetic exports are bundled in `src/main/resources/demo`. Set `DEMO_SEED=true` before starting the service to import them into the Brightwater tenant. The Render blueprint enables this for the demonstration. Each startup replays the same exports safely and records the run in the status endpoint. With v2 enabled, the demo contains 113 members and 8 claims. Leave `DEMO_SEED` unset for production and use a separate database for the demo.

For the synthetic demo only, send `X-API_key: brightwater-demo-key` or `X-API-Key: brightwater-demo-key`. This public key permits read-only Brightwater demo routes. Some proxies strip underscores, so use `X-API-Key` if needed. Imports are disabled in demo mode. Never enable demo mode on a database containing real member data.

Without a seed or import, the database is empty. To import from S3, set `S3_BUCKET`, `AWS_REGION`, and credentials through the AWS SDK default credential chain. The default object keys are the five `members_page_N.json` files, `recent_claims.json`, and `metadata.json`. Override them with `S3_MEMBERS_KEYS`, `S3_CLAIMS_KEY`, and `S3_METADATA_KEY`. Separate member keys with commas.

```powershell
$env:S3_BUCKET = 'your-private-bucket'
$env:AWS_REGION = 'us-east-1'
Invoke-RestMethod -Method Post -Headers $headers 'http://localhost:8080/v1/admin/tenants/brightwater/ingest'
```

Grant the service only `s3:GetObject` for the configured object keys. Keep the bucket private. Supply credentials through the deployment secret store or an IAM role. Only the assignment's synthetic demo exports belong in this public repository. Never commit credentials or real member exports.

## API

### Corvana schema cutover

Member pages with no `api_version` retain the v1 format. A v2 page declares `api_version: "v2"`. The adapter maps vendor fields into the existing v1 response and priority fields, including assigned care manager, risk, open gaps, outreach history and consent. Only open gaps count. Revoked or unknown consent excludes outreach. Existing v1 routes and stored records remain readable. Responses add `source_version`.

The latest source event wins. V2 uses `source_updated_at`; v1 uses `event_time` or the snapshot date at UTC midnight. Equal times use the configured version precedence, then canonical JSON order. A v2 event older than the v1 snapshot cannot replace it. The snapshot fallback is an approximation that requires vendor confirmation.

For authenticated deployments with demo mode off, `POST /v1/admin/tenants/{tenantId}/ingest/members` accepts one v1 or v2 JSON page. It preserves claims and metadata. S3 imports also accept mixed page versions through `S3_MEMBERS_KEYS`. Importing the same page again is safe. Priority queries read the updated database directly.

`CORVANA_MAPPING_FILE` can point to a reviewed JSON mapping file using a Spring resource location. The bundled `corvana-schema.json` defines JSON pointers, consent values and channel names, gap statuses, and version precedence. Add a compatible version there and include it in `CORVANA_SCHEMA_VERSIONS` as a comma-separated list. New transformation semantics may require code and tests. `PRIORITY_ALLOWED_CHANNELS` limits eligible channels to a comma-separated subset of `phone,sms,mail`.

### Schema evolution and recovery

The merge key is tenant plus member ID, across pages, imports and service instances. A database transaction locks the tenant during a merge. Arrival order has no effect on the final record. A later v1 event can replace v2 only when its source time is newer. At equal times the configured version precedence wins, followed by canonical JSON ordering for conflicts within a version. Missing v1 event times use the snapshot date. Confirm that fallback with the vendor before production.

Mappings support renamed and nested fields, timestamp paths, consent values and channels, and gap status mappings. The golden API fields remain stable. Set the page version explicitly for every new format. Unknown or disabled versions and invalid member pages are retained in a restricted quarantine table rather than overwriting good records. Valid rows from a partially invalid page can still merge. After reviewing a mapping, deploy it, enable the version, then use the authenticated admin routes:

- `GET /v1/admin/tenants/{tenantId}/schema-quarantine` lists page keys and reasons without payloads.
- `POST /v1/admin/tenants/{tenantId}/schema-quarantine/{pageKey}/replay` retries the stored page. Successful replay removes it from quarantine; unsuccessful replay keeps it for review.

Quarantine pages contain member data. Restrict database and admin access, encrypt storage, and establish retention and deletion policies. Mappings are reviewed configuration, not automatically generated from vendor prose. New structures or business rules beyond supported mappings require code and tests. Unversioned pages are treated as v1 for compatibility, so vendors must identify new versions explicitly.

To stop accepting mapped versions, set `CORVANA_SCHEMA_VERSIONS=none` and restart. Existing v2 records remain in place. Restoring earlier data requires a backup or a corrective source event. Demo mode disables administrative imports and exposes only synthetic read-only data.

All routes below require `X-API-Key`.

| Method and route | Behavior |
| --- | --- |
| `GET /v1/members?page=1` | Default tenant, 25 records per page. Returns pagination fields and golden members. |
| `GET /v1/members/{memberId}` | Look up a member in the default tenant. |
| `GET /v1/claims/recent` | Recent claims, with optional `member_id`, `offset`, and `limit` up to 100. |
| `GET /v1/metadata` | API routes, source field dictionary, and merge rules. |
| `GET /v1/tenants/{tenantId}/members` | Search with `q` and filter with `care_manager` or `enrollment_status`. Supports `offset` and `limit` up to 100. |
| `GET /v1/tenants/{tenantId}/members/{memberId}` | Look up a tenant member with linked claims. |
| `GET /v1/tenants/{tenantId}/claims/recent` | Tenant-scoped claims with the same filters. |
| `GET /v1/tenants/{tenantId}/care-managers/{careManager}/priority` | Ranked eligible members for a care manager. Supports `limit` up to 100. |
| `POST /v1/admin/tenants/{tenantId}/ingest` | Read the configured S3 files and merge them into the specified tenant. |
| `GET /v1/admin/tenants/{tenantId}/status` | Current counts, data quality count, and most recent import result. |

Member responses include `recent_claims` and `claim_count`. The response contains up to 20 linked claims per member. Use the claims endpoint to retrieve additional pages. `/healthz` reports process liveness and `/readyz` checks database connectivity.

## Merge and priority rules

The member key is `(tenant_id, mbr_id)`. An explicit record `event_time` takes precedence. The supplied pages lack a general record event time, so their `snapshot_date` is interpreted as midnight UTC. A newer event replaces the member snapshot, and an older event is ignored. Equal times with different payloads use canonical JSON order as a deterministic tie-break. The import status counts these ties for review.

Claims with a `claim_id` use that ID within the tenant and the latest event time. The supplied claims lack an ID, so the service hashes the tenant and canonical claim payload. Exact replays deduplicate. For claims without IDs, `received_date` provides the fallback event time. A corrected claim without a stable ID can appear as a new claim.

Priority lists exclude deceased members, members who opted out, members without an allowed phone or SMS channel, and records with missing or invalid fields needed for prioritization. Active members precede pending members. Within each group, the order is higher risk score, more open gaps, oldest or missing contact time, then member ID. The risk scale is left unchanged. The list reports exclusion counts.

## Tests

`mvn clean test` runs synthetic merge, priority, and HTTP route tests. To include the supplied export files, set `TEST_DATA_DIR` to the directory containing all seven JSON files before running the command.

```powershell
$env:TEST_DATA_DIR = 'C:\Users\DELL1\Downloads\test_data'
mvn clean test
```

The supplied-data test checks 112 members, 8 claims, and a second import with no new or updated records. Set `TEST_DATA_DIR` to `src/main/resources/demo` to test the bundled synthetic exports.

## Deployment

Build the image with `docker build -t member-golden-api .`. Configure a PostgreSQL database through `DATABASE_URL` using a `postgres://` or `postgresql://` connection string. Set `APP_API_KEY` and the S3 variables in the hosting platform's secret settings. The `render.yaml` blueprint defines a Docker web service and PostgreSQL database on free plans. Render free PostgreSQL expires after 30 days, so use a paid database or another managed PostgreSQL service for longer retention.

The service starts with an in-memory database when `DATABASE_URL` is absent. Set it for any hosted deployment that needs persistent records. After deployment, call the authenticated ingest endpoint, then inspect the status endpoint.

## Assumptions and defects

- The supplied member pages are complete snapshots. A newer snapshot replaces the whole member payload. An explicit `event_time` is preferred when present.
- Equal-time conflicts have no source sequence. Canonical JSON order makes the result repeatable, and the conflict count identifies cases for review.
- The source has no claim ID. Payload hashing cannot identify a corrected claim as the same event without a stable source ID.
- Consent is interpreted conservatively from `do_not_contact`, `phone`, and `sms`. Missing consent fields exclude a member from the priority list.
- One API key currently grants access to all configured tenants and admin routes. Production use needs tenant authorization, separate admin privileges, key rotation, and an audit policy.
- The importer reads whole S3 objects into memory. The first implementation targets the supplied export sizes. Large files need streaming and bounded batches.
- Schema creation runs at startup. Production changes need versioned migrations, backups, and recovery procedures.

## Cut list

The initial release excludes a worklist UI, automated outreach, source API polling, claim correction without source IDs, and historical member versions. The status endpoint supplies operational counts and the last run.

## Scaling note

For larger exports, stream S3 objects in bounded batches and use a durable job queue with checkpoints per object. Store source IDs and versions alongside each event so corrections can be applied precisely. Partition processing by tenant and member ID, and retain the database uniqueness constraints. PostgreSQL advisory locks serialize imports for one tenant today. A larger deployment could use partitioned workers and conditional upserts to allow more parallelism. Add indexes and cursor pagination for high-volume member searches, and precompute priority views when care manager lists become expensive. Monitor import duration, rejected rows, conflict ties, duplicate claims, and database load. Use encrypted storage, tenant scoped authorization, restricted access to logs, and tested backup recovery before handling production data.

## AI usage

ChatGPT assisted with the Java implementation, API design, merge and priority rules, tests, and this README. The implementation was exercised with synthetic route tests and the supplied synthetic export files. Only synthetic assignment data is bundled for the demo.

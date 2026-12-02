# Data import runbook

## Before importing

- Confirm the registered source belongs to the correct organization and store scope.
- Use the current dataset template and UTF-8 CSV. Uploads are limited to 20 MiB, 100,000 records, 100 columns and 4,096 code points per field. Two uploads can be parsed concurrently. Ordinary datasets activate atomically up to 500 rows; an opening accepts up to 2,000 distinct positions as one complete store count.
- The mapping screen shows each selected field's server-provided maximum length. For `source_reference`, the limit is 200 UTF-16 code units for opening stock and 256 for daily sales or availability, after trimming surrounding whitespace. This is separate from the CSV parser's 4,096-code-point field limit; longer mapped values are rejected and never truncated.
- Daily sales and availability imports accept only closed dates before the store-local current date; current-day and future aggregates are rejected. `knownAt` remains server-assigned and records when the observation became known.
- For lot and opening-stock imports, map the manufacturer identity key when a product has lots sharing a code. A code-only reference is rejected when it cannot identify one canonical lot.
- Opening stock is for a configured onboarding store. Count the complete physical scope, include explicit zero quantities, record the source document and store-local cutover instant, and have a different authorized person review and approve the exact count.

## Review, activate and recover

1. Open the run and verify its source, dataset, store and filename before mapping columns.
   Raw CSV cells are visible only to currently authorized import preparers; read-only store access exposes no raw rows. Issue exports contain safe messages and never source cell values.
2. Validate the mapping and resolve every blocking issue in the issue list. Fix the source or mapping and validate again; do not use SQL to repair an import.
3. Review the exact preview. Acknowledge its warnings only after review. For opening stock, submit the complete-count manifest and obtain independent approval.
4. Activate only the reviewed run. If the response is lost, reload the durable run status and inspect its recorded outcome before retrying. Exact retries return the saved result. Equivalent content in a new run is marked `DUPLICATE` and links to the original outcome without repeating business writes or publishing another activation event.
5. For a recoverable failure, use the saved retry target shown on the run. Abort only before activation has started; abort preserves the evidence and does not undo committed business data.
6. If Kafka is unavailable, check integration health and the import outbox pending/oldest-age metrics. Do not activate the run again. The committed event remains durable for relay after Kafka recovers; confirm the event is delivered and the run reaches its expected state.
7. For a reconciled opening, check the run and reconciliation result before normal inventory work. Correct a post-cutover quantity through an audited inventory adjustment with evidence; correct historical sales or availability through an appended, reasoned history correction. Never rewrite the opening manifest or import history.

## Retention and backup

Uploaded CSV bytes and staged rows live in PostgreSQL, not a public file path. An inactive nonterminal run is automatically audited as aborted after 30 days without a state change; runs committing an activation are not expired. Terminal runs retain raw bytes for at least 90 days and staged cells for at least 365 days from the later of payload creation and terminal transition, including opening-count files. Detailed preview resolution JSON is compacted after 365 days from the later of manifest creation and terminal transition; row keys, canonical/logical hashes, planned actions, resolution digests and manifest remain. A row digest verifies supplied original resolution content; it cannot reconstruct compacted details. Current, committing and recoverable previews are never compacted. `preview_bytes` is the bounded, reclaimable resolution-payload budget and is decremented in the same transaction as compaction and its aggregate audit receipt. Durable manifest and row-proof usage is measured separately in `evidence_bytes`; monitor its growth, database capacity and backups because proof is retained. Each one-minute cycle has a 30-second and 20-batch cap, with at most 2,000 staged rows and 5,000 preview payload rows per batch; the 100,000-row staging fixture drains within five cycles and verifies quota reuse. Backlog, oldest eligible age and aggregate preview/evidence byte gauges contain no tenant labels. Source identity, provenance, approved opening manifests, audit, activation, ledger and correction history remain durable after payload purge. Include the PostgreSQL database in backups; there is no separate private-file store to copy.

Run the local disposable end-to-end backup/restore smoke with:

```powershell
python scripts/integration-check.py --data-import-e2e-only complete-store --data-import-backup-restore --port 18081
```

It creates an isolated Compose project, activates a synthetic complete-store workflow, advances the terminal preview past retention, confirms exact quota recovery and restart idempotency, then restores a custom-format database dump into a temporary database and compares retained row proof, accounting, raw/staged fingerprints and cutover/ledger/outbox/reconciliation evidence. It removes the temporary database and Compose volume. This is a local integrity smoke; it does not establish production backup schedules, recovery objectives or cloud recovery.

The 2026-11-28 local product capacity check used a 75,670-byte synthetic file; upload, mapping, validation, preview and confirmation took 6.775 seconds, and PostgreSQL activation of 500 products took 13.532 seconds. A 501-record run was rejected before creating products. The upload boundary test accepted 128 KiB and rejected 128 KiB + 1 byte under its test-specific limit; the application default remains 20 MiB.

The 2026-11-29 local full-store capacity test activated 2,000 distinct positions from a 90,985-byte synthetic count across 2 products, 4 lots and 500 locations. Upload and mapping took 0.791 seconds, validation 6.187 seconds, preview 6.891 seconds, and activation with reconciliation 19.414 seconds (reconciliation 3.807 seconds). The test environment was Windows 11, PostgreSQL 18.6 with 128 MiB shared buffers, 12 reported processors and a 512 MiB Java heap. The exact 2,000-position activation and rollback after an injected write failure both passed. These are single local measurements, not a timing gate, percentile or production estimate.

The same day, the isolated complete-store backup/restore smoke created an 827,406-byte dump, restored all compared evidence including three staged rows and two movement lines, and finished the dump/restore comparison in 6.41 seconds. This only demonstrates local database-level recovery for that synthetic run.

For a disposable local baseline reset only, run `docker compose down --volumes --remove-orphans` and then follow the README startup steps. This deletes that Compose database and its local records.

## Metrics

Authenticated operators can inspect `/api/metrics`. Import processing duration is split by the fixed `parse`, `validate` and `activate` operations and `success`/`failure`; recovery replays are split only by `upload`, `activation` and `abort`. `stockrescue.data-import.activations.pending` counts ready, committing and recoverable activation runs. Retention metrics expose eligible backlog, oldest age, retained preview payload bytes, durable evidence bytes and aggregate purged payload rows. Existing import outbox metrics expose pending and oldest age, and `stockrescue.data-import.outbox.stale.claims` counts lease-fenced updates that no longer own the claim. Metrics contain no organization, user, run, filename or row-value labels.

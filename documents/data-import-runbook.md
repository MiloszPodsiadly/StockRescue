# Data import runbook

## Before importing

- Confirm the registered source belongs to the correct organization and store scope.
- Use the current dataset template and UTF-8 CSV. Uploads are limited to 20 MiB, 100,000 records, 100 columns and 4,096 code points per field. Two uploads can be parsed concurrently; activation is limited to 500 records.
- Opening stock is for a configured onboarding store. Count the complete physical scope, include explicit zero quantities, record the source document and store-local cutover instant, and have a different authorized person review and approve the exact count.

## Review, activate and recover

1. Open the run and verify its source, dataset, store and filename before mapping columns.
2. Validate the mapping and resolve every blocking issue in the issue list. Fix the source or mapping and validate again; do not use SQL to repair an import.
3. Review the exact preview. Acknowledge its warnings only after review. For opening stock, submit the complete-count manifest and obtain independent approval.
4. Activate only the reviewed run. If the response is lost, reload the durable run status and inspect its recorded outcome before retrying. The exact activation is idempotent.
5. For a recoverable failure, use the saved retry target shown on the run. Abort only before activation has started; abort preserves the evidence and does not undo committed business data.
6. If Kafka is unavailable, check integration health and the import outbox pending/oldest-age metrics. Do not activate the run again. The committed event remains durable for relay after Kafka recovers; confirm the event is delivered and the run reaches its expected state.
7. For a reconciled opening, check the run and reconciliation result before normal inventory work. Correct a post-cutover quantity through an audited inventory adjustment with evidence; correct historical sales or availability through an appended, reasoned history correction. Never rewrite the opening manifest or import history.

## Retention and backup

Uploaded CSV bytes and staged rows live in PostgreSQL, not a public file path. Terminal runs retain raw bytes for 90 days and staged cells for 365 days before bounded purge, including opening-count files. Source identity, provenance, approved opening manifests, audit, activation, ledger and correction history remain durable after payload purge. Include the PostgreSQL database in backups; there is no separate private-file store to copy.

Run the local disposable end-to-end backup/restore smoke with:

```powershell
python scripts/integration-check.py --data-import-e2e-only complete-store --data-import-backup-restore --port 18081
```

It creates an isolated Compose project, activates a synthetic complete-store workflow, restores a custom-format database dump into a temporary database, compares raw/staged fingerprints and cutover/ledger/outbox/reconciliation evidence, then removes the temporary database and Compose volume. This is a local integrity smoke; it does not establish production backup schedules, recovery objectives or cloud recovery.

The 2026-11-28 local capacity check used a 75,670-byte synthetic product file; upload, mapping, validation, preview and confirmation took 6.775 seconds, and PostgreSQL activation of 500 products took 13.532 seconds. The 501-record run was rejected before creating products. The upload boundary test accepted 128 KiB and rejected 128 KiB + 1 byte under its test-specific limit; the application default remains 20 MiB. These are single local measurements, not a timing gate, percentile or production estimate.

The same day, the isolated complete-store backup/restore smoke created an 827,406-byte dump, restored all compared evidence including three staged rows and two movement lines, and finished the dump/restore comparison in 6.41 seconds. This only demonstrates local database-level recovery for that synthetic run.

For a disposable local baseline reset only, run `docker compose down --volumes --remove-orphans` and then follow the README startup steps. This deletes that Compose database and its local records.

## Metrics

Authenticated operators can inspect `/api/metrics`. Import processing duration is split by the fixed `parse`, `validate` and `activate` operations and `success`/`failure`; recovery replays are split only by `upload`, `activation` and `abort`. `stockrescue.data-import.activations.pending` counts ready, committing and recoverable activation runs. Existing import outbox metrics expose pending and oldest age, and `stockrescue.data-import.outbox.stale.claims` counts lease-fenced updates that no longer own the claim. Metrics contain no organization, user, run, filename or row-value labels.

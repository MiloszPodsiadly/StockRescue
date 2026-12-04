#!/usr/bin/env python
"""Run checks against a fresh Compose project that is isolated from developer data."""

import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path
from datetime import datetime, timedelta, timezone
from http.cookiejar import CookieJar
from urllib.error import HTTPError, URLError
from urllib.request import HTTPCookieProcessor, Request, build_opener, urlopen
from uuid import UUID, uuid4


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def write_private_environment_file(path, contents):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    if os.name != "nt":
        os.chmod(path.parent, 0o700)

    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8", newline="\n") as environment:
            descriptor = None
            if os.name == "nt":
                identity = subprocess.run(
                    ["whoami"],
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    timeout=10,
                )
                principal = identity.stdout.strip()
                if identity.returncode or not principal:
                    raise PermissionError(
                        "Could not resolve the current Windows ACL principal"
                    )
                acl = subprocess.run(
                    [
                        "icacls",
                        str(path),
                        "/inheritance:r",
                        "/grant:r",
                        f"{principal}:(F)",
                    ],
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    timeout=10,
                )
                if acl.returncode:
                    raise PermissionError(
                        "Could not restrict the integration env file ACL"
                    )
            else:
                os.chmod(path, 0o600)
                require(
                    path.stat().st_mode & 0o777 == 0o600
                    and path.parent.stat().st_mode & 0o077 == 0,
                    "Integration env file or .tools directory is not private",
                )
            environment.write(contents)
            environment.flush()
            os.fsync(environment.fileno())
    except BaseException as error:
        if descriptor is not None:
            try:
                os.close(descriptor)
            except OSError as cleanup_error:
                error.add_note(f"Could not close the integration env file: {cleanup_error}")
        try:
            path.unlink(missing_ok=True)
        except OSError as cleanup_error:
            error.add_note(
                f"Could not remove the partial integration env file {path}: {cleanup_error}"
            )
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--browser", action="store_true")
    isolated_e2e = parser.add_mutually_exclusive_group()
    isolated_e2e.add_argument(
        "--inventory-recovery-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the inventory recovery browser test",
    )
    isolated_e2e.add_argument(
        "--operational-configuration-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the scheduled lane configuration browser test",
    )
    isolated_e2e.add_argument(
        "--store-configuration-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run the store, zone archive and operational configuration browser tests",
    )
    isolated_e2e.add_argument(
        "--browser-suite-only",
        action="store_true",
        help="build an isolated Compose project and run the full non-cold-start browser suite",
    )
    isolated_e2e.add_argument(
        "--inventory-ledger-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run the inventory ledger browser scenario",
    )
    isolated_e2e.add_argument(
        "--transfer-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the stock transfer browser journey",
    )
    isolated_e2e.add_argument(
        "--staff-access-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the staff invitation and access browser journey",
    )
    isolated_e2e.add_argument(
        "--operator-journey-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the organization operator browser journey",
    )
    isolated_e2e.add_argument(
        "--catalog-e2e-only",
        nargs="?",
        const="all",
        choices=("all", "recovery"),
        help="build an isolated Compose project and run catalog browser workflows (all or the loss-of-acknowledgement recovery scenario)",
    )
    isolated_e2e.add_argument(
        "--data-import-e2e-only",
        nargs="?",
        const="all",
        choices=("all", "product-recovery", "complete-store"),
        help="build an isolated Compose project and run data-import browser workflows (all, product-recovery, or complete-store)",
    )
    isolated_e2e.add_argument(
        "--data-import-upload-recovery-e2e-only",
        action="store_true",
        help="build an isolated Compose project and run only the upload-intent response-loss browser recovery test",
    )
    parser.add_argument(
        "--data-import-backup-restore",
        action="store_true",
        help="after the complete-store data-import workflow, restore a database dump and verify cutover evidence",
    )
    parser.add_argument(
        "--keep-on-failure",
        action="store_true",
        help="retain this run's isolated Compose project and generated env file for debugging",
    )
    arguments = parser.parse_args()
    if arguments.data_import_backup_restore and arguments.data_import_e2e_only != "complete-store":
        parser.error("--data-import-backup-restore requires --data-import-e2e-only complete-store")

    def terminate(signum, _frame):
        raise SystemExit(128 + signum)

    for signal_name in ("SIGINT", "SIGTERM", "SIGBREAK"):
        signum = getattr(signal, signal_name, None)
        if signum is not None:
            signal.signal(signum, terminate)

    root = Path(__file__).resolve().parents[1]
    os.chdir(root)
    project = f"stockrescue-check-{uuid4().hex[:16]}"
    working = root / ".tools"
    diagnostic_directory = Path(os.environ.get("RUNNER_TEMP") or working) / "stockrescue-compose-diagnostics"
    working.mkdir(exist_ok=True)
    environment_file = working / f"{project}.env"
    postgres_admin_password = uuid4().hex
    database_password = uuid4().hex
    retention_delay = "DATA_IMPORT_RETENTION_DELAY=1s\n" if arguments.data_import_backup_restore else ""
    write_private_environment_file(
        environment_file,
        f"POSTGRES_ADMIN_PASSWORD={postgres_admin_password}\n"
        f"DATABASE_PASSWORD={database_password}\nWEB_PORT={arguments.port}\n{retention_delay}",
    )
    compose = ["docker", "compose", "--env-file", str(environment_file), "-p", project]
    base_url = f"http://127.0.0.1:{arguments.port}"
    sensitive_values = (postgres_admin_password, database_password)

    def redact(text):
        for secret in sensitive_values:
            text = text.replace(secret, "[REDACTED]")
        text = re.sub(
            r"(?im)(\b(?:authorization|proxy-authorization|cookie|set-cookie|x-csrf-token)\s*:\s*).*$",
            r"\1[REDACTED]",
            text,
        )
        text = re.sub(
            r"(?i)([\"']?[A-Za-z0-9_.-]*(?:authorization|proxy-authorization|cookie|set-cookie|x-csrf-token|csrf-token|password|passwd|secret|token|api[_-]?key|client[_-]?secret|access[_-]?token|refresh[_-]?token|payload|request[_-]?body|response[_-]?body|reason|evidence[_-]?(?:reference|data)|email|full[_-]?name|sku|lot[_-]?code|supplier[_-]?key)[A-Za-z0-9_.-]*[\"']?\s*[:=]\s*)(\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'|[^\s,;}\]]+)",
            lambda match: f'{match.group(1)}"[REDACTED]"',
            text,
        )
        text = re.sub(
            r"(?im)^.*(?:request|response)\s+body\s*[:=].*$",
            "[REDACTED HTTP BODY]",
            text,
        )
        text = re.sub(r"(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+", "Bearer [REDACTED]", text)
        text = re.sub(r"(://[^:/@\s]+:)[^@\s]+@", r"\1[REDACTED]@", text)
        return text

    def save_diagnostic(contents, append=False):
        diagnostic = diagnostic_directory / f"{project}-failure.log"
        try:
            contents = redact(contents)
            if append and diagnostic.exists():
                with diagnostic.open("a", encoding="utf-8", newline="\n") as output:
                    output.write(contents)
                if os.name != "nt":
                    os.chmod(diagnostic, 0o600)
            else:
                contents = (
                    f"scenario: {project}\n"
                    f"captured_at_utc: {datetime.now(timezone.utc).isoformat()}\n"
                    + contents
                )
                write_private_environment_file(diagnostic, contents)
        except Exception:
            return None
        return diagnostic

    def diagnostic_text(value):
        if value is None:
            return ""
        if isinstance(value, bytes):
            return value.decode("utf-8", errors="replace")
        return value

    def execute(command, failure_expected=False, timeout=240, input_text=None):
        try:
            result = subprocess.run(
                command,
                check=False,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                input=input_text,
                timeout=timeout,
            )
        except subprocess.TimeoutExpired as error:
            command_label = redact(" ".join(str(part) for part in command))
            captured = diagnostic_text(error.stdout) + diagnostic_text(error.stderr)
            diagnostic = save_diagnostic(
                f"Command timed out after {timeout}s: {command_label}\n{captured}\n"
            )
            detail = (
                f"diagnostic log is in {diagnostic}"
                if diagnostic
                else "diagnostic could not be written"
            )
            raise TimeoutError(f"Infrastructure check command timed out; {detail}") from error
        if not failure_expected and result.returncode:
            diagnostic = save_diagnostic(result.stdout + result.stderr)
            detail = (
                f"diagnostic log is in {diagnostic}"
                if diagnostic
                else "diagnostic could not be written"
            )
            raise RuntimeError(
                f"Infrastructure check command failed; {detail}"
            )
        if failure_expected and result.returncode == 0:
            diagnostic = save_diagnostic(result.stdout + result.stderr)
            detail = (
                f"diagnostic log is in {diagnostic}"
                if diagnostic
                else "diagnostic could not be written"
            )
            raise AssertionError(
                f"A command expected to fail unexpectedly succeeded; {detail}"
            )
        return result

    def run(*command, **options):
        return execute(compose + list(command), **options)

    def verify_data_import_backup_restore():
        restore_database = f"stockrescue_restore_{uuid4().hex[:12]}"
        query = """
            WITH opening_run AS (
                SELECT org_id,id,source_id,store_id,reconciliation_run_id
                FROM stockrescue.data_import_run
                WHERE dataset_type='OPENING_STOCK' AND status='RECONCILED'
                ORDER BY updated_at DESC,id DESC LIMIT 1
            ), product_run AS (
                SELECT org_id,id,source_id
                FROM stockrescue.data_import_run
                WHERE dataset_type='PRODUCTS' AND status IN ('COMMITTED','RECONCILED')
                ORDER BY updated_at DESC,id DESC LIMIT 1
            ), relevant_run AS (
                SELECT org_id,id FROM opening_run
                UNION ALL
                SELECT org_id,id FROM product_run
            )
            SELECT json_build_object(
                'opening_runs',(SELECT count(*) FROM opening_run),
                'product_runs',(SELECT count(*) FROM product_run),
                'files',(SELECT count(*) FROM stockrescue.data_import_file f
                    JOIN relevant_run r ON r.org_id=f.org_id AND r.id=f.run_id),
                'retained_files',(SELECT count(*) FROM stockrescue.data_import_file f
                    JOIN relevant_run r ON r.org_id=f.org_id AND r.id=f.run_id
                    WHERE f.content IS NOT NULL AND octet_length(f.content)=f.byte_size),
                'raw_file_fingerprint',(SELECT md5(coalesce(string_agg(
                    encode(f.raw_sha256,'hex') || ':' || md5(encode(f.content,'hex')),'|' ORDER BY f.run_id),''))
                    FROM stockrescue.data_import_file f JOIN relevant_run r ON r.org_id=f.org_id AND r.id=f.run_id),
                'staging_rows',(SELECT count(*) FROM stockrescue.data_import_staging_row s
                    JOIN relevant_run r ON r.org_id=s.org_id AND r.id=s.run_id),
                'staging_fingerprint',(SELECT md5(coalesce(string_agg(
                    coalesce(s.raw_values::text,'<purged>'),'|' ORDER BY s.run_id,s.record_number),''))
                    FROM stockrescue.data_import_staging_row s JOIN relevant_run r ON r.org_id=s.org_id AND r.id=s.run_id),
                'product_source_identities',(SELECT count(*) FROM stockrescue.data_import_source_identity i
                    JOIN stockrescue.data_import_provenance p ON p.org_id=i.org_id AND p.source_identity_id=i.id
                    JOIN product_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'product_provenance_rows',(SELECT count(*) FROM stockrescue.data_import_provenance p
                    JOIN product_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'product_identity_fingerprint',(SELECT md5(coalesce(string_agg(
                    i.dataset_type || ':' || i.external_id || ':' || encode(p.raw_sha256,'hex') || ':' || encode(p.normalized_sha256,'hex'),
                    '|' ORDER BY i.external_id,p.revision),'')) FROM stockrescue.data_import_source_identity i
                    JOIN stockrescue.data_import_provenance p ON p.org_id=i.org_id AND p.source_identity_id=i.id
                    JOIN product_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'opening_preview_manifests',(SELECT count(*) FROM stockrescue.data_import_preview_manifest p
                    JOIN opening_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'preview_manifest_fingerprint',(SELECT md5(coalesce(string_agg(
                    encode(p.preview_digest,'hex') || ':' || encode(p.normalized_sha256,'hex') || ':' ||
                    coalesce(p.manifest->>'resolutionEvidenceSha256',''),
                    '|' ORDER BY p.id),'')) FROM stockrescue.data_import_preview_manifest p
                    JOIN opening_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'opening_preview_rows',(SELECT count(*) FROM stockrescue.data_import_preview_row p
                    JOIN opening_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'opening_preview_payload_rows_retained',(SELECT count(*) FROM stockrescue.data_import_preview_row p
                    JOIN opening_run r ON r.org_id=p.org_id AND r.id=p.run_id WHERE p.resolution IS NOT NULL),
                'opening_preview_proof_fingerprint',(SELECT md5(coalesce(string_agg(
                    p.record_number::text || ':' || encode(p.canonical_sha256,'hex') || ':' ||
                    encode(p.logical_identity_sha256,'hex') || ':' || p.plan_action || ':' ||
                    encode(p.resolution_sha256,'hex'), '|' ORDER BY p.record_number),''))
                    FROM stockrescue.data_import_preview_row p JOIN opening_run r ON r.org_id=p.org_id AND r.id=p.run_id),
                'preview_usage',(SELECT u.preview_bytes FROM stockrescue.data_import_storage_usage u
                    JOIN opening_run r ON r.org_id=u.org_id),
                'evidence_usage',(SELECT u.evidence_bytes FROM stockrescue.data_import_storage_usage u
                    JOIN opening_run r ON r.org_id=u.org_id),
                'preview_purge_receipts',(SELECT count(*) FROM stockrescue.audit_entry a
                    JOIN opening_run r ON r.org_id=a.org_id WHERE a.resource_type='data-import-preview-retention'
                    AND a.action='IMPORT_PREVIEW_PAYLOAD_PURGED'),
                'opening_manifests',(SELECT count(*) FROM stockrescue.data_import_manifest m
                    JOIN opening_run r ON r.org_id=m.org_id AND r.id=m.run_id),
                'opening_manifest_fingerprint',(SELECT md5(coalesce(string_agg(
                    m.source_document_type || ':' || m.source_document_reference || ':' || m.store_timezone || ':' ||
                    m.cutover_at::text || ':' || m.complete_physical_scope::text || ':' || m.declared_position_count::text || ':' ||
                    m.declared_physical_units::text || ':' || encode(m.scope_digest,'hex'),
                    '|' ORDER BY m.revision),'')) FROM stockrescue.data_import_manifest m
                    JOIN opening_run r ON r.org_id=m.org_id AND r.id=m.run_id),
                'opening_approvals',(SELECT count(*) FROM stockrescue.data_import_cutover_approval a
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'approval_fingerprint',(SELECT md5(coalesce(string_agg(
                    encode(a.preview_digest,'hex') || ':' || encode(a.scope_digest,'hex') || ':' || a.confirmed::text,
                    '|' ORDER BY a.approved_at),'')) FROM stockrescue.data_import_cutover_approval a
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'activation_outcomes',(SELECT count(*) FROM stockrescue.data_import_activation_outcome a
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'outcome_fingerprint',(SELECT md5(coalesce(string_agg(a.outcome::text,'|' ORDER BY a.run_id),''))
                    FROM stockrescue.data_import_activation_outcome a JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'cutover_activations',(SELECT count(*) FROM stockrescue.data_import_cutover_activation a
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'opening_activation_fingerprint',(SELECT md5(coalesce(string_agg(
                    encode(a.preview_digest,'hex') || ':' || encode(a.scope_digest,'hex') || ':' || a.declared_position_count::text,
                    '|' ORDER BY a.run_id),'')) FROM stockrescue.data_import_cutover_activation a
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'import_outbox_events',(SELECT count(*) FROM stockrescue.data_import_outbox_event e
                    JOIN opening_run r ON r.org_id=e.org_id AND r.id=e.run_id),
                'import_outbox_event_fingerprint',(SELECT md5(coalesce(string_agg(
                    e.event_type || ':' || e.schema_version::text || ':' || md5(e.payload::text),
                    '|' ORDER BY e.id),'')) FROM stockrescue.data_import_outbox_event e
                    JOIN opening_run r ON r.org_id=e.org_id AND r.id=e.run_id),
                'import_outbox_deliveries',(SELECT count(*) FROM stockrescue.data_import_outbox_delivery d
                    JOIN opening_run r ON r.org_id=d.org_id AND r.id=d.run_id),
                'import_outbox_delivery_fingerprint',(SELECT md5(coalesce(string_agg(
                    d.attempt_count::text || ':' || d.claim_version::text || ':' || (d.published_at IS NOT NULL)::text || ':' ||
                    (d.parked_at IS NOT NULL)::text || ':' || coalesce(d.last_error_code,''),
                    '|' ORDER BY d.event_id),'')) FROM stockrescue.data_import_outbox_delivery d
                    JOIN opening_run r ON r.org_id=d.org_id AND r.id=d.run_id),
                'inventory_commands',(SELECT count(*) FROM stockrescue.inventory_command_receipt c
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=c.org_id
                        AND a.store_id=c.store_id AND a.inventory_command_id=c.id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'inventory_command_fingerprint',(SELECT md5(coalesce(string_agg(
                    c.operation || ':' || encode(c.payload_digest,'hex'), '|' ORDER BY c.id),''))
                    FROM stockrescue.inventory_command_receipt c
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=c.org_id
                        AND a.store_id=c.store_id AND a.inventory_command_id=c.id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'stock_movements',(SELECT count(*) FROM stockrescue.stock_movement m
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=m.org_id
                        AND a.store_id=m.store_id AND a.movement_id=m.id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'stock_movement_fingerprint',(SELECT md5(coalesce(string_agg(
                    m.operation || ':' || md5(m.reason || ':' || m.evidence_reference), '|' ORDER BY m.id),''))
                    FROM stockrescue.stock_movement m
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=m.org_id
                        AND a.store_id=m.store_id AND a.movement_id=m.id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'stock_movement_lines',(SELECT count(*) FROM stockrescue.stock_movement_line l
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=l.org_id
                        AND a.store_id=l.store_id AND a.movement_id=l.movement_id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'stock_movement_line_fingerprint',(SELECT md5(coalesce(string_agg(
                    l.position_version::text || ':' || l.delta_on_hand::text || ':' || l.delta_reserved::text || ':' ||
                    l.delta_quarantined::text || ':' || l.delta_other_blocked::text || ':' || l.initialization_after || ':' || l.trust_after,
                    '|' ORDER BY l.position_id),'')) FROM stockrescue.stock_movement_line l
                    JOIN stockrescue.data_import_cutover_activation a ON a.org_id=l.org_id
                        AND a.store_id=l.store_id AND a.movement_id=l.movement_id
                    JOIN opening_run r ON r.org_id=a.org_id AND r.id=a.run_id),
                'reconciliation_runs',(SELECT count(*) FROM stockrescue.inventory_reconciliation_run c
                    JOIN opening_run r ON r.org_id=c.org_id AND r.store_id=c.store_id
                        AND r.reconciliation_run_id=c.id),
                'reconciliation_results',(SELECT count(*) FROM stockrescue.inventory_reconciliation_result c
                    JOIN opening_run r ON r.org_id=c.org_id AND r.store_id=c.store_id
                        AND r.reconciliation_run_id=c.run_id),
                'reconciliation_fingerprint',(SELECT md5(coalesce(string_agg(
                    c.severity || ':' || c.finding_code || ':' || c.position_version::text || ':' ||
                    md5(c.expected_buckets::text || ':' || c.observed_buckets::text),
                    '|' ORDER BY c.position_id),'')) FROM stockrescue.inventory_reconciliation_result c
                    JOIN opening_run r ON r.org_id=c.org_id AND r.store_id=c.store_id
                        AND r.reconciliation_run_id=c.run_id)
            )
        """

        def postgres(stage, arguments, input_bytes=None, timeout=120):
            result = subprocess.run(
                compose + ["exec", "-T", "postgres", *arguments],
                check=False,
                capture_output=True,
                input=input_bytes,
                timeout=timeout,
            )
            if result.returncode:
                raise RuntimeError(
                    f"Local data-import backup/restore failed during {stage} (exit {result.returncode})"
                )
            return result.stdout

        def snapshot(database):
            output = postgres("snapshot query", [
                "psql", "-U", "stockrescue_admin", "-d", database, "-A", "-t", "-c", query,
            ]).decode("utf-8", errors="strict").strip()
            return json.loads(output)

        payload_before = postgres("pre-compaction payload accounting", [
            "psql", "-v", "ON_ERROR_STOP=1", "-U", "stockrescue_admin", "-d", "stockrescue", "-A", "-t", "-c",
            "WITH target AS (SELECT org_id,id FROM stockrescue.data_import_run "
            "WHERE dataset_type='OPENING_STOCK' AND status='RECONCILED' "
            "ORDER BY updated_at DESC,id DESC LIMIT 1) "
            "SELECT json_build_object('payloadBytes',(SELECT coalesce(sum(octet_length(p.resolution::text)),0) "
            "FROM stockrescue.data_import_preview_row p JOIN target r ON r.org_id=p.org_id AND r.id=p.run_id), "
            "'previewBytes',(SELECT u.preview_bytes FROM stockrescue.data_import_storage_usage u "
            "JOIN target r ON r.org_id=u.org_id))"
        ]).decode("utf-8", errors="strict").strip()
        payload_before = json.loads(payload_before)
        require(payload_before["payloadBytes"] > 0, "Complete-store workflow did not retain preview payload")
        postgres("age terminal preview for the retention smoke", [
            "psql", "-v", "ON_ERROR_STOP=1", "-U", "stockrescue_admin", "-d", "stockrescue", "-c", """
                BEGIN;
                CREATE TEMP TABLE selected_preview_run ON COMMIT DROP AS
                    SELECT org_id,id,clock_timestamp()-INTERVAL '366 days' AS aged_at
                    FROM stockrescue.data_import_run
                    WHERE dataset_type='OPENING_STOCK' AND status='RECONCILED'
                    ORDER BY updated_at DESC,id DESC LIMIT 1;
                ALTER TABLE stockrescue.data_import_run DISABLE TRIGGER data_import_run_guard;
                ALTER TABLE stockrescue.data_import_preview_manifest
                    DISABLE TRIGGER data_import_preview_manifest_immutable;
                UPDATE stockrescue.data_import_run r SET created_at=t.aged_at,updated_at=t.aged_at
                    FROM selected_preview_run t WHERE r.org_id=t.org_id AND r.id=t.id;
                UPDATE stockrescue.data_import_preview_manifest m SET created_at=t.aged_at
                    FROM selected_preview_run t WHERE m.org_id=t.org_id AND m.run_id=t.id;
                SET CONSTRAINTS ALL IMMEDIATE;
                ALTER TABLE stockrescue.data_import_run ENABLE TRIGGER data_import_run_guard;
                ALTER TABLE stockrescue.data_import_preview_manifest
                    ENABLE TRIGGER data_import_preview_manifest_immutable;
                COMMIT;
            """,
        ], timeout=30)
        compaction_deadline = time.monotonic() + 30
        compacted = None
        while time.monotonic() < compaction_deadline:
            output = postgres("preview compaction status", [
                "psql", "-v", "ON_ERROR_STOP=1", "-U", "stockrescue_admin", "-d", "stockrescue", "-A", "-t", "-c",
                "WITH target AS (SELECT org_id,id FROM stockrescue.data_import_run "
                "WHERE dataset_type='OPENING_STOCK' AND status='RECONCILED' "
                "ORDER BY updated_at DESC,id DESC LIMIT 1) "
                "SELECT json_build_object('remaining',(SELECT count(*) FROM stockrescue.data_import_preview_row p "
                "JOIN target r ON r.org_id=p.org_id AND r.id=p.run_id WHERE p.resolution IS NOT NULL), "
                "'rows',(SELECT count(*) FROM stockrescue.data_import_preview_row p "
                "JOIN target r ON r.org_id=p.org_id AND r.id=p.run_id), "
                "'previewBytes',(SELECT u.preview_bytes FROM stockrescue.data_import_storage_usage u "
                "JOIN target r ON r.org_id=u.org_id), "
                "'receipts',(SELECT count(*) FROM stockrescue.audit_entry a JOIN target r ON r.org_id=a.org_id "
                "WHERE a.resource_type='data-import-preview-retention' AND a.action='IMPORT_PREVIEW_PAYLOAD_PURGED'))"
            ]).decode("utf-8", errors="strict").strip()
            compacted = json.loads(output)
            if compacted["rows"] > 0 and compacted["remaining"] == 0 and compacted["receipts"] == 1:
                break
            time.sleep(0.5)
        require(compacted is not None and compacted["rows"] > 0 and compacted["remaining"] == 0
                and compacted["receipts"] == 1,
                "Retention scheduler did not compact the aged terminal preview and write its receipt")
        require(compacted["previewBytes"] == payload_before["previewBytes"] - payload_before["payloadBytes"],
                "Preview quota did not decrease by the exact compacted payload bytes")
        run("restart", "backend", timeout=60)
        wait_for("/api/health/integration", 200, seconds=60)
        time.sleep(2)
        repeated = postgres("post-restart preview compaction status", [
            "psql", "-v", "ON_ERROR_STOP=1", "-U", "stockrescue_admin", "-d", "stockrescue", "-A", "-t", "-c",
            "WITH target AS (SELECT org_id,id FROM stockrescue.data_import_run "
            "WHERE dataset_type='OPENING_STOCK' AND status='RECONCILED' "
            "ORDER BY updated_at DESC,id DESC LIMIT 1) "
            "SELECT json_build_object('remaining',(SELECT count(*) FROM stockrescue.data_import_preview_row p "
            "JOIN target r ON r.org_id=p.org_id AND r.id=p.run_id WHERE p.resolution IS NOT NULL), "
            "'previewBytes',(SELECT u.preview_bytes FROM stockrescue.data_import_storage_usage u "
            "JOIN target r ON r.org_id=u.org_id), "
            "'receipts',(SELECT count(*) FROM stockrescue.audit_entry a JOIN target r ON r.org_id=a.org_id "
            "WHERE a.resource_type='data-import-preview-retention' AND a.action='IMPORT_PREVIEW_PAYLOAD_PURGED'))"
        ]).decode("utf-8", errors="strict").strip()
        repeated = json.loads(repeated)
        require(repeated["remaining"] == 0 and repeated["previewBytes"] == compacted["previewBytes"]
                and repeated["receipts"] == compacted["receipts"],
                "A backend restart changed compacted proof, quota accounting or purge receipts")

        started = time.monotonic()
        run("stop", "backend", timeout=60)
        dump = postgres("dump", [
            "pg_dump", "--format=custom", "--no-owner", "--no-acl", "--username=stockrescue_admin", "stockrescue",
        ], timeout=180)
        require(len(dump) > 1024, "PostgreSQL backup output was empty or unexpectedly small")
        source = snapshot("stockrescue")
        require(
            source["opening_runs"] == 1 and source["product_runs"] == 1
            and source["files"] >= 2 and source["files"] == source["retained_files"]
            and source["staging_rows"] > 0 and source["product_source_identities"] > 0
            and source["product_provenance_rows"] > 0 and source["opening_preview_manifests"] > 0
            and source["opening_preview_rows"] > 0 and source["opening_preview_payload_rows_retained"] == 0
            and source["opening_preview_proof_fingerprint"] and source["preview_purge_receipts"] == 1
            and source["preview_usage"] == compacted["previewBytes"] and source["evidence_usage"] > 0
            and source["opening_manifests"] == 1 and source["opening_approvals"] == 1
            and source["activation_outcomes"] == 1 and source["cutover_activations"] == 1
            and source["import_outbox_events"] == 1 and source["import_outbox_deliveries"] == 1
            and source["inventory_commands"] == 1 and source["stock_movements"] == 1
            and source["stock_movement_lines"] > 0 and source["reconciliation_runs"] == 1
            and source["reconciliation_results"] > 0,
            "Complete-store workflow did not leave every required cutover recovery record",
        )
        database_created = False
        try:
            postgres("create restore database", ["createdb", "-U", "stockrescue_admin", "-T", "template0", restore_database])
            database_created = True
            postgres("restore dump", [
                "pg_restore", "--exit-on-error", "--single-transaction", "--no-owner", "--no-acl",
                "-U", "stockrescue_admin", "-d", restore_database,
            ], input_bytes=dump, timeout=180)
            restored_snapshot = snapshot(restore_database)
            require(
                restored_snapshot == source,
                "Restored database did not preserve import, raw/staged data, ledger, outbox and reconciliation fingerprints",
            )
        finally:
            if database_created:
                postgres("drop restore database", ["dropdb", "--if-exists", "-U", "stockrescue_admin", restore_database])
        print(
            "PASS: retention reclaimed preview quota; restart and PostgreSQL custom backup/restore preserved raw bytes, staged rows, "
            f"opening manifest, ledger, outbox and reconciliation; dump={len(dump)} bytes, "
            f"staged_rows={source['staging_rows']}, movement_lines={source['stock_movement_lines']}, "
            f"elapsed={time.monotonic() - started:.2f}s",
            flush=True,
        )

    def collect_failure_diagnostics(error):
        message = str(error)
        if isinstance(error, AssertionError) and message.startswith(
            "Kafka recovery did not drain/apply the committed event;"
        ):
            safe_cause = redact(message[:1200])
        elif isinstance(error, subprocess.CalledProcessError):
            safe_cause = f"child process exited with status {error.returncode}"
        elif isinstance(error, TimeoutError):
            safe_cause = "bounded infrastructure command or readiness wait timed out"
        elif isinstance(error, AssertionError):
            safe_cause = "integration assertion failed"
        else:
            safe_cause = type(error).__name__
        sections = [
            "=== Integration failure ===",
            f"scenario: {project}",
            f"captured_at_utc: {datetime.now(timezone.utc).isoformat()}",
            f"type: {type(error).__name__}",
            f"cause: {safe_cause}",
        ]
        state_query = """
            SELECT concat_ws(',',
                'inventory_outbox_pending=' || (SELECT count(*) FROM stockrescue.inventory_outbox_delivery WHERE published_at IS NULL),
                'inventory_redrive_blocked=' || (SELECT count(*) FROM stockrescue.inventory_outbox_redrive_attempt WHERE blocked_at IS NOT NULL),
                'inventory_consumer_parked=' || (SELECT count(*) FROM stockrescue.inventory_consumer_parked_event),
                'inventory_inbox=' || (SELECT count(*) FROM stockrescue.inventory_inbox),
                'inventory_projection_rows=' || (SELECT count(*) FROM stockrescue.inventory_change_projection),
                'inventory_projection_max_version=' || (SELECT coalesce(max(aggregate_version),0) FROM stockrescue.inventory_change_projection),
                'transfer_outbox_pending=' || (SELECT count(*) FROM stockrescue.transfer_outbox_delivery WHERE published_at IS NULL AND parked_at IS NULL),
                'transfer_outbox_parked=' || (SELECT count(*) FROM stockrescue.transfer_outbox_delivery WHERE parked_at IS NOT NULL),
                'transfer_redrive_blocked=' || (SELECT count(*) FROM stockrescue.transfer_outbox_redrive_attempt WHERE blocked_at IS NOT NULL),
                'transfer_inbox=' || (SELECT count(*) FROM stockrescue.transfer_inbox),
                'transfer_projection_rows=' || (SELECT count(*) FROM stockrescue.transfer_change_projection),
                'transfer_projection_max_version=' || (SELECT coalesce(max(aggregate_version),0) FROM stockrescue.transfer_change_projection)
            )
        """
        projects = [(project, compose)] + [
            (scenario["project"], scenario["compose"]) for scenario in scenario_projects
        ]
        for project_name, project_compose in projects:
            for label, arguments in (
                ("service status", ["ps", "-a"]),
                ("recent service logs", ["logs", "--no-color", "--tail", "80", "backend", "kafka", "postgres", "web", "intelligence"]),
                ("outbox inbox and projection counts", ["exec", "-T", "postgres", "psql", "-U", "stockrescue_admin", "-d", "stockrescue", "-Atc", state_query]),
            ):
                try:
                    result = subprocess.run(
                        project_compose + arguments,
                        check=False,
                        capture_output=True,
                        text=True,
                        encoding="utf-8",
                        errors="replace",
                        timeout=20,
                    )
                    output = result.stdout + result.stderr
                    if len(output) > 30000:
                        output = output[-30000:]
                    sections.extend(
                        [
                            f"=== {project_name}: {label} (exit {result.returncode}) ===",
                            output or "<no output>",
                        ]
                    )
                except Exception as diagnostic_error:
                    sections.extend(
                        [
                            f"=== {project_name}: {label} ===",
                            f"diagnostic command failed: {type(diagnostic_error).__name__}",
                        ]
                    )
        return save_diagnostic("\n".join(sections) + "\n", append=True)

    scenario_projects = []
    pnpm_command = "pnpm.cmd" if os.name == "nt" else "pnpm"
    pnpm_executable = shutil.which(pnpm_command)
    if pnpm_executable is None:
        package_manager = json.loads(
            (root / "frontend/package.json").read_text(encoding="utf-8")
        ).get("packageManager", "")
        pnpm_version = (
            package_manager.removeprefix("pnpm@").split("+", 1)[0]
            if package_manager.startswith("pnpm@")
            else ""
        )
        local_pnpm = root / ".tools" / f"pnpm-{pnpm_version}" / pnpm_command
        pnpm_executable = str(local_pnpm) if pnpm_version and local_pnpm.is_file() else pnpm_command

    def new_scenario(label, server_port=None):
        scenario_project = f"{project}-{label}"
        scenario_environment_file = working / f"{scenario_project}.env"
        environment = (
            f"POSTGRES_ADMIN_PASSWORD={postgres_admin_password}\n"
            f"DATABASE_PASSWORD={database_password}\n"
            f"WEB_PORT={arguments.port}\n"
        )
        if server_port is not None:
            environment += f"SERVER_PORT={server_port}\n"
        write_private_environment_file(scenario_environment_file, environment)
        scenario = {
            "project": scenario_project,
            "environment_file": scenario_environment_file,
            "compose": [
                "docker",
                "compose",
                "--env-file",
                str(scenario_environment_file),
                "-p",
                scenario_project,
            ],
            "base_url": base_url,
        }
        scenario_projects.append(scenario)
        return scenario

    def run_scenario(scenario, *command, **options):
        return execute(scenario["compose"] + list(command), **options)

    def cleanup_scenario(scenario):
        run_scenario(scenario, "down", "--volumes", "--remove-orphans", timeout=60)
        scenario["environment_file"].unlink(missing_ok=True)
        scenario_projects.remove(scenario)

    def kafka_cli(tool, *command, **options):
        return execute(
            [
                "docker",
                "run",
                "--rm",
                "--init",
                "-i",
                "--network",
                configuration["networks"]["internal"]["name"],
                "--memory",
                "256m",
                "--cpus",
                "1",
                "--pids-limit",
                "128",
                "--env",
                "KAFKA_HEAP_OPTS=-Xms16m -Xmx64m",
                "--entrypoint",
                "/usr/bin/timeout",
                configuration["services"]["kafka"]["image"],
                "--kill-after=2s",
                "15s",
                f"/opt/kafka/bin/{tool}.sh",
                *command,
            ],
            timeout=25,
            **options,
        )

    def kafka_container_address():
        identifiers = run("ps", "--quiet", "kafka").stdout.splitlines()
        require(len(identifiers) == 1, "Running Kafka container could not be identified")
        inspection = json.loads(
            execute(["docker", "inspect", identifiers[0]], timeout=10).stdout
        )[0]
        network_name = configuration["networks"]["internal"]["name"]
        network = inspection["NetworkSettings"]["Networks"].get(network_name, {})
        address = network.get("IPAddress")
        require(address, "Kafka container has no address on the integration network")
        return f"{address}:9092"

    def require_broker_stopped():
        identifiers = run("ps", "--all", "--quiet", "kafka").stdout.splitlines()
        require(len(identifiers) == 1, "Stopped Kafka container could not be identified")
        state = execute(
            ["docker", "inspect", "--format", "{{.State.Status}}", identifiers[0]],
            timeout=10,
        ).stdout.strip()
        require(state == "exited", f"Kafka container should be stopped, observed state={state!r}")

    def require_kafka_unavailable_failure(result):
        output = result.stdout + result.stderr
        broker_failure = (
            "org.apache.kafka.common.errors.TimeoutException" in output
            or "Broker may not be available" in output
        )
        network_failure = any(
            marker in output
            for marker in (
                "UnknownHostException",
                "Name or service not known",
                "NoRouteToHostException",
                "Network is unreachable",
            )
        )
        if result.returncode == 1 and broker_failure and not network_failure:
            return
        diagnostic = save_diagnostic(output)
        detail = (
            f"diagnostic log is in {diagnostic}"
            if diagnostic
            else "diagnostic could not be written"
        )
        raise AssertionError(
            f"Kafka CLI did not report broker unavailability with exit code 1; {detail}"
        )

    def backend_process(compose_command=None):
        command = compose if compose_command is None else compose_command
        identifier = execute(command + ["ps", "--quiet", "backend"]).stdout.strip()
        require(identifier, "Backend container is not running")
        processes = subprocess.check_output(
            ["docker", "top", identifier, "-eo", "pid,args"], text=True, timeout=10
        )
        applications = [
            line for line in processes.splitlines() if "/app/stockrescue.jar" in line
        ]
        require(len(applications) == 1, "Expected exactly one backend application JVM")
        return applications[0].split()[0]

    def status(path):
        return status_at(base_url, path)

    def status_at(url, path):
        try:
            with urlopen(url + path, timeout=10) as response:
                return response.status, response.read()
        except HTTPError as error:
            return error.code, error.read()
        except (URLError, TimeoutError):
            return 0, b""

    def request_at(url, path, headers=None):
        request = Request(url + path, headers=headers or {})
        try:
            with urlopen(request, timeout=10) as response:
                return response.status, response.read(), response.headers
        except HTTPError as error:
            return error.code, error.read(), error.headers
        except (URLError, TimeoutError):
            return 0, b"", {}

    def account_request(browser, path, payload=None, service_url=base_url, csrf=None, correlation_id=None):
        nonlocal sensitive_values
        headers = {"Accept": "application/json"}
        if correlation_id is not None:
            headers["X-Correlation-ID"] = correlation_id
        if payload is not None:
            if csrf is None:
                csrf = account_csrf(browser, service_url)
            headers[csrf["headerName"]] = csrf["token"]
            headers["Content-Type"] = "application/json"
        request = Request(
            service_url + path,
            data=json.dumps(payload).encode("utf-8") if payload is not None else None,
            headers=headers,
        )
        try:
            with browser.open(request, timeout=15) as response:
                return response.status, response.read()
        except HTTPError as error:
            return error.code, error.read()
        except (URLError, TimeoutError):
            return 0, b""

    def account_csrf(browser, service_url=base_url):
        nonlocal sensitive_values
        for attempt in range(8):
            status_code, response_body = account_request(
                browser, "/api/v1/auth/csrf", service_url=service_url
            )
            if status_code == 200:
                csrf = json.loads(response_body)
                sensitive_values += (csrf["token"],)
                return csrf
            if status_code != 429 or attempt == 7:
                require(status_code == 200, f"CSRF bootstrap returned HTTP {status_code} through the proxy")
            time.sleep(1)
        raise AssertionError("CSRF bootstrap remained rate limited through the proxy")

    def verify_account_login(service_url=base_url):
        nonlocal sensitive_values
        jar = CookieJar()
        browser = build_opener(HTTPCookieProcessor(jar))
        credentials = {"email": f"operator-{uuid4().hex}@example.test", "password": uuid4().hex}
        sensitive_values += (credentials["email"], credentials["password"])
        code, _ = account_request(browser, "/api/v1/auth/sign-up", credentials, service_url)
        require(code == 202, "Account registration failed through the proxy")
        require(
            account_request(browser, "/api/v1/auth/me", service_url=service_url)[0] == 401,
            "Registration unexpectedly granted an authenticated session",
        )
        code, contents = account_request(browser, "/api/v1/auth/sign-in", credentials, service_url)
        require(code == 200, "Account sign-in failed through the proxy")
        account = json.loads(contents)
        cookies = [cookie for cookie in jar if cookie.name == "SRSESSION"]
        require(len(cookies) == 1, "Proxy did not preserve the server session cookie")
        cookie = cookies[0]
        sensitive_values += (cookie.value,)
        require(
            cookie.has_nonstandard_attr("HttpOnly")
            and cookie.get_nonstandard_attr("SameSite") == "Lax"
            and not cookie.secure,
            "Local HTTP session cookie flags are incorrect",
        )
        require(
            json.loads(account_request(browser, "/api/v1/auth/me", service_url=service_url)[1])["id"] == account["id"],
            "Session introspection returned a different identity",
        )
        print("PASS: real registration, login and session cookie through Nginx", flush=True)
        onboarding = {"requestId": str(uuid4()), "name": "Durable cooperative"}
        code, contents = account_request(browser, "/api/v1/organizations", onboarding, service_url)
        require(code == 201, "Organization onboarding failed through the proxy")
        organization = json.loads(contents)
        require(organization["role"] == "ORG_ADMIN", "Server did not assign the initial owner")
        code, contents = account_request(browser, "/api/v1/organizations", onboarding, service_url)
        require(code == 200 and json.loads(contents)["id"] == organization["id"], "Onboarding retry created a different organization")
        code, _ = account_request(browser, "/api/v1/auth/active-organization", {"organizationId": organization["id"]}, service_url)
        require(code == 200, "Organization selection failed through the proxy")
        code, contents = account_request(browser, "/api/v1/auth/me/effective-permissions", service_url=service_url)
        require(code == 200 and json.loads(contents)["organization"]["id"] == organization["id"], "Current permissions did not match the selection")
        print("PASS: real organization onboarding, idempotent retry and current owner permissions through Nginx", flush=True)
        return browser, account["id"], organization["id"]

    def service_write(browser, service_url, path, payload, expected_status, correlation_id=None):
        for attempt in range(8):
            status_code, response_body = account_request(
                browser, path, payload, service_url, correlation_id=correlation_id
            )
            if status_code == 429 and attempt < 7:
                time.sleep(1)
                continue
            require(
                status_code == expected_status,
                f"Database-backed write to {path} returned HTTP {status_code}, expected {expected_status}",
            )
            return json.loads(response_body) if response_body else None
        raise AssertionError(f"Database-backed write to {path} remained rate limited")

    def cold_inventory_state(scenario, movement_id, position_id):
        movement_id = str(UUID(movement_id))
        position_id = str(UUID(position_id))
        query = f"""
WITH receipt_event AS (
    SELECT id FROM stockrescue.inventory_outbox_event
    WHERE movement_id='{movement_id}' AND position_id='{position_id}'
)
SELECT
    (SELECT count(*) FROM receipt_event),
    (SELECT count(*) FROM receipt_event e JOIN stockrescue.inventory_outbox_delivery d ON d.event_id=e.id
        WHERE d.published_at IS NULL),
    (SELECT count(*) FROM receipt_event e JOIN stockrescue.inventory_inbox i ON i.event_id=e.id
        WHERE i.consumer_name='inventory-change-projection-v1'),
    (SELECT count(*) FROM receipt_event e JOIN stockrescue.inventory_change_feed f ON f.event_id=e.id
        WHERE f.consumer_name='inventory-change-projection-v1'),
    (SELECT coalesce(max(p.aggregate_version),0) FROM stockrescue.inventory_change_projection p
        WHERE p.position_id='{position_id}' AND p.consumer_name='inventory-change-projection-v1'),
    (SELECT on_hand FROM stockrescue.stock_position WHERE id='{position_id}'),
    (SELECT count(*) FROM stockrescue.stock_movement_line WHERE movement_id='{movement_id}' AND position_id='{position_id}')
"""
        output = run_scenario(
            scenario,
            "exec",
            "-T",
            "postgres",
            "psql",
            "-U",
            "stockrescue_admin",
            "-d",
            "stockrescue",
            "-At",
            "-F",
            "|",
            "-c",
            query,
            timeout=20,
        ).stdout.strip()
        require(output, "PostgreSQL returned no inventory outbox evidence")
        return tuple(int(value) for value in output.split("|"))

    def cold_inventory_correlation(scenario, movement_id, position_id):
        movement_id = str(UUID(movement_id))
        position_id = str(UUID(position_id))
        query = f"""
SELECT coalesce(e.correlation_id, '<NULL>'), coalesce(e.payload->>'correlationId', '<NULL>')
FROM stockrescue.inventory_outbox_event e
WHERE e.movement_id='{movement_id}' AND e.position_id='{position_id}'
"""
        output = run_scenario(
            scenario,
            "exec",
            "-T",
            "postgres",
            "psql",
            "-U",
            "stockrescue_admin",
            "-d",
            "stockrescue",
            "-At",
            "-F",
            "|",
            "-c",
            query,
            timeout=20,
        ).stdout.strip()
        require(output, "PostgreSQL returned no correlation evidence for the committed inventory event")
        return tuple(output.split("|"))

    def verify_cold_kafka_inventory(scenario):
        service_url = scenario["base_url"]
        browser, _, organization_id = verify_account_login(service_url)
        organization_path = f"/api/v1/organizations/{organization_id}"
        suffix = uuid4().hex[:8].upper()
        store = service_write(
            browser,
            service_url,
            f"{organization_path}/stores",
            {"requestId": str(uuid4()), "code": f"COLD_{suffix}", "name": "Cold Kafka receiving store", "zoneId": "Europe/Warsaw"},
            201,
        )
        store_path = f"{organization_path}/stores/{store['id']}"
        zone = service_write(
            browser,
            service_url,
            f"{store_path}/storage-zones",
            {"name": "Ambient receiving zone", "temperatureClass": "AMBIENT"},
            201,
        )
        product = service_write(
            browser,
            service_url,
            f"{organization_path}/products",
            {"requestId": str(uuid4()), "sku": f"COLD-{suffix}", "name": f"Cold Kafka product {suffix}", "baseUnit": "EA", "category": "BAKERY", "temperatureClass": "AMBIENT"},
            201,
        )
        service_write(
            browser,
            service_url,
            f"{organization_path}/products/{product['id']}/classification-evidence/operator-confirmations",
            {"requestId": str(uuid4()), "expectedProductVersion": product["version"], "category": "BAKERY", "temperatureClass": "AMBIENT", "productProfile": "PACKAGED_SHELF_STABLE_DRY_BAKERY", "sourceType": "ORIGINAL_PACKAGE", "evidenceReference": "package:cold-start-test", "reason": "Verified ambient storage instructions for the integration test"},
            201,
        )
        received_date = (datetime.now(timezone.utc) + timedelta(days=45)).date().isoformat()
        lot = service_write(
            browser,
            service_url,
            f"{organization_path}/lots",
            {"requestId": str(uuid4()), "productId": product["id"], "storeId": store["id"], "lotCode": f"COLD-LOT-{suffix}", "identityState": "CONFIRMED", "manufacturerVerified": True, "manufacturerIdentityKey": f"maker:{suffix}", "manufacturerProvenance": {"source": "Integration fixture", "reference": f"maker:{suffix}"}, "dateMarking": {"labeledValue": received_date, "type": "USE_BY", "precision": "DAY", "provenance": {"source": "Integration fixture", "reference": f"label:{suffix}"}}},
            201,
        )
        service_write(
            browser,
            service_url,
            f"{organization_path}/lots/{lot['id']}/safety-status-evidence",
            {"requestId": str(uuid4()), "expectedVersion": lot["version"], "recallState": "NOT_REPORTED", "damageState": "NOT_REPORTED", "provenance": {"source": "Integration fixture", "reference": f"safety:{suffix}"}, "reason": "Verified fixture status for the integration test"},
            201,
        )
        location = service_write(
            browser,
            service_url,
            f"{store_path}/storage-locations",
            {"requestId": str(uuid4()), "code": f"A-{suffix}", "name": "Ambient receiving shelf", "zoneId": zone["id"]},
            201,
        )
        second_location = service_write(
            browser,
            service_url,
            f"{store_path}/storage-locations",
            {"requestId": str(uuid4()), "code": f"B-{suffix}", "name": "Secondary receiving shelf", "zoneId": zone["id"]},
            201,
        )
        inventory_path = f"{store_path}/inventory"
        correlation_ids = ["inventory-review-123", str(uuid4())]
        receipts = []
        for index, (receiving_location, correlation_id) in enumerate(zip(
            (location, second_location), correlation_ids, strict=True
        ), start=1):
            receipt = {
                "requestId": str(uuid4()),
                "expectedVersion": 0,
                "locationId": receiving_location["id"],
                "productId": product["id"],
                "lotId": lot["id"],
                "quantity": 7,
                "supplierKey": f"supplier:{suffix}:{index}",
                "documentType": "DELIVERY_NOTE",
                "documentReference": f"DELIVERY-{suffix}-{index}",
                "documentLineReference": "1",
                "physicallyReceivedAt": (datetime.now(timezone.utc) - timedelta(minutes=1)).isoformat(),
                "reason": "Verified physical receipt during Kafka outage",
                "evidenceReference": f"delivery:{suffix}:{index}",
            }
            result = service_write(
                browser, service_url, f"{inventory_path}/receipts", receipt, 200, correlation_id
            )
            replay = service_write(
                browser, service_url, f"{inventory_path}/receipts", receipt, 200, correlation_id
            )
            require(
                replay["movementId"] == result["movementId"] and replay["positionId"] == result["positionId"],
                "Retrying the same receipt created a different inventory result",
            )
            state = cold_inventory_state(scenario, result["movementId"], result["positionId"])
            require(
                state == (1, 1, 0, 0, 0, 7, 1),
                "Cold-Kafka inventory receipt was not committed once with one pending outbox event and no inbox application",
            )
            require(
                cold_inventory_correlation(scenario, result["movementId"], result["positionId"])
                == (correlation_id, correlation_id),
                "Accepted HTTP correlation ID was not preserved identically in the outbox column and payload",
            )
            receipts.append((result["movementId"], result["positionId"], state))
        print("PASS: opaque and UUID correlation IDs survive idempotent inventory POSTs during Kafka outage", flush=True)

        csrf = account_csrf(browser, service_url)
        run_scenario(scenario, "stop", "postgres", timeout=30)
        wait_for_at(service_url, "/api/health/readiness", 503)
        require(status_at(service_url, "/api/health/liveness")[0] == 200, "Backend liveness failed during the PostgreSQL outage")
        failed_receipt = {
            "requestId": str(uuid4()),
            "expectedVersion": 0,
            "locationId": location["id"],
            "productId": product["id"],
            "lotId": lot["id"],
            "quantity": 7,
            "supplierKey": f"supplier:{suffix}:db-down",
            "documentType": "DELIVERY_NOTE",
            "documentReference": f"DB-DOWN-{suffix}",
            "documentLineReference": "1",
            "physicallyReceivedAt": (datetime.now(timezone.utc) - timedelta(minutes=1)).isoformat(),
            "reason": "Verified physical receipt during database outage",
            "evidenceReference": f"delivery:{suffix}:db-down",
        }
        status_code, _ = account_request(
            browser, f"{inventory_path}/receipts", failed_receipt, service_url, csrf
        )
        require(status_code not in (200, 201), "Inventory receipt falsely succeeded without PostgreSQL")
        run_scenario(scenario, "up", "-d", "--wait", "--wait-timeout", "90", "postgres", timeout=120)
        wait_for_at(service_url, "/api/health/readiness", 200)
        require(
            all(cold_inventory_state(scenario, movement_id, position_id) == state
                for movement_id, position_id, state in receipts),
            "A failed PostgreSQL inventory request changed the committed ledger",
        )
        print("PASS: inventory POST fails without PostgreSQL and leaves the committed ledger unchanged", flush=True)
        return receipts

    def verify_cold_kafka_inventory_recovered(scenario, inventory_state):
        for movement_id, position_id, before in inventory_state:
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                current = cold_inventory_state(scenario, movement_id, position_id)
                if current[1:] == (0, 1, 1, 1, 7, 1):
                    require(current[0] == 1, "Kafka recovery created duplicate outbox events")
                    break
                time.sleep(0.5)
            else:
                raise AssertionError(
                    f"Kafka recovery did not drain/apply the committed event; before={before}, after={current}"
                )
        print("PASS: Kafka recovery delivered both correlation variants exactly once without duplicate stock", flush=True)

    def verify_account_restart_and_logout(browser, user_id, organization_id):
        code, contents = account_request(browser, "/api/v1/auth/me")
        require(code == 200 and json.loads(contents)["id"] == user_id, "JDBC session did not survive restart")
        code, contents = account_request(browser, "/api/v1/auth/active-organization")
        require(code == 200 and json.loads(contents)["id"] == organization_id, "Organization selection did not survive restart")
        code, contents = account_request(browser, f"/api/v1/organizations/{organization_id}")
        require(code == 200 and json.loads(contents)["role"] == "ORG_ADMIN", "Durable organization or initial ownership was lost")
        code, contents = account_request(browser, "/api/v1/auth/me/effective-permissions")
        require(code == 200 and "MANAGE_ACCESS" in json.loads(contents)["organizationActions"], "Current owner permission was lost after restart")
        require(account_request(browser, "/api/v1/auth/sign-out", {})[0] == 204, "Sign-out failed")
        require(account_request(browser, "/api/v1/auth/me")[0] == 401, "Signed-out session remained usable")
        print("PASS: JDBC session, organization and selected ownership survive dependency/backend restarts; logout invalidates access", flush=True)

    def wait_for(path, expected, seconds=45):
        return wait_for_at(base_url, path, expected, seconds)

    def wait_for_at(url, path, expected, seconds=45):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            actual, body = status_at(url, path)
            if actual == expected:
                return body
            time.sleep(0.25)
        raise AssertionError(f"{path} did not report HTTP {expected} within {seconds}s")

    def verify_backend_structured_logs(container):
        valid_id = "integration-valid-01"
        valid_status, _, valid_headers = request_at(
            base_url,
            "/api/health/readiness",
            {"X-Correlation-ID": valid_id},
        )
        require(
            valid_status == 200 and valid_headers.get("X-Correlation-ID") == valid_id,
            "Backend did not preserve a valid X-Correlation-ID",
        )

        invalid_id = "invalid correlation test secret"
        invalid_status, _, invalid_headers = request_at(
            base_url,
            "/api/health/readiness",
            {"X-Correlation-ID": invalid_id},
        )
        generated_id = invalid_headers.get("X-Correlation-ID")
        require(
            invalid_status == 400
            and bool(re.fullmatch(r"[a-f0-9-]{36}", generated_id or "")),
            "Backend did not reject an unsafe X-Correlation-ID and return a safe generated ID",
        )

        result = execute(["docker", "logs", container], timeout=15)
        output = result.stdout + result.stderr
        require(
            all(secret not in output for secret in (*sensitive_values, invalid_id)),
            "Backend logs exposed a database or invalid-header test secret",
        )

        records = []
        jvm_diagnostics = []
        jvm_prefixes = ("OpenJDK ", "Java HotSpot(TM) ", "WARNING: ", "Picked up ")
        for line in output.splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                record = json.loads(line)
            except json.JSONDecodeError as error:
                if line.startswith(jvm_prefixes):
                    jvm_diagnostics.append(line)
                    continue
                raise AssertionError(
                    f"Backend emitted a non-JSON application log line: {line[:160]}"
                ) from error
            require(isinstance(record, dict), "Backend log record is not a JSON object")
            require(
                all(
                    record.get(field)
                    for field in ("@timestamp", "level", "logger_name", "message")
                ),
                "Backend JSON log is missing timestamp, severity, logger or message",
            )
            records.append(record)

        require(records, "Backend emitted no parseable Spring/SLF4J console records")
        rejected_events = [
            record
            for record in records
            if record["message"] == "Rejected request with invalid or duplicate X-Correlation-ID"
        ]
        require(
            any(
                record.get("correlationId") == generated_id
                and record.get("logger_name") == "com.stockrescue.platform.http.CorrelationIdFilter"
                and record.get("level") == "WARN"
                for record in rejected_events
            ),
            "Invalid-header application log was not JSON-correlated with its safe response ID",
        )
        sample = next(
            record
            for record in rejected_events
            if record.get("correlationId") == generated_id
        )
        print(
            "SAMPLE_JSON_LOG: " + json.dumps(sample, ensure_ascii=False, separators=(",", ":")),
            flush=True,
        )
        print(
            "PASS: backend Spring/SLF4J logs are JSON with safe MDC correlation; "
            f"non-JSON JVM diagnostics kept separate={len(jvm_diagnostics)}",
            flush=True,
        )

    def probe_container(container, command, seconds=60):
        deadline = time.monotonic() + seconds
        result = None
        while time.monotonic() < deadline:
            arguments = ["docker", "exec", container, *command]
            try:
                result = subprocess.run(
                    arguments,
                    check=False,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=min(30, max(1, deadline - time.monotonic())),
                )
            except subprocess.TimeoutExpired:
                result = subprocess.CompletedProcess(
                    arguments, 124, "", "docker exec probe timed out"
                )
            if result.returncode == 0:
                return result.stdout
            time.sleep(1)
        logs = subprocess.run(
            ["docker", "logs", container],
            check=False,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=10,
        )
        raise AssertionError(
            f"Standalone {container} did not pass its probe: "
            f"{redact(result.stderr.strip())}\n{redact(logs.stdout + logs.stderr)}"
        )

    standalone_containers = []

    def launch_standalone(name, image, environment=()):
        container = f"{project}-{name}"
        command = [
            "docker",
            "run",
            "--detach",
            "--name",
            container,
            "--network",
            configuration["networks"]["internal"]["name"],
            "--memory",
            "512m" if name == "standalone-backend" else "256m",
            "--cpus",
            "1",
            "--pids-limit",
            "128",
            "--stop-timeout",
            "20",
            "--read-only",
        ]
        if name == "standalone-web":
            command.extend(
                [
                    "--tmpfs",
                    "/etc/nginx/conf.d:rw,nosuid,nodev,noexec,size=1m,uid=101,gid=101,mode=0755",
                ]
            )
        command.extend(["--tmpfs", "/tmp:rw,nosuid,nodev,noexec,size=32m"])
        for key, value in environment:
            command.extend(["--env", f"{key}={value}"])
        execute(command + [image], timeout=30)
        standalone_containers.append(container)
        return container

    def stop_standalone(container):
        execute(["docker", "stop", "--time", "20", container], timeout=25)
        execute(["docker", "rm", container], timeout=15)
        standalone_containers.remove(container)

    def browser_cold_start(url, expectation):
        environment = {
            **os.environ,
            "BASE_URL": url,
            "EXPECT_COLD_START": expectation,
        }
        scenario_test = (
            "cold-start with a missing optional integration"
            if expectation == "ready"
            else "cold-start without a backend"
        )
        subprocess.run(
            [
                pnpm_executable,
                "--dir",
                "frontend",
                "exec",
                "playwright",
                "test",
                "--grep",
                scenario_test,
            ],
            check=True,
            env=environment,
            timeout=120,
        )

    def verify_optional_dependency_cold_start(
        label, available_service, server_port=None, browser=False
    ):
        scenario = new_scenario(label, server_port)
        scenario_configuration = json.loads(
            run_scenario(scenario, "config", "--format", "json").stdout
        )
        services = scenario_configuration["services"]
        missing_service = "kafka" if available_service == "intelligence" else "intelligence"
        require(
            not run_scenario(scenario, "ps", "--quiet", "backend").stdout.strip(),
            f"{label} is not a fresh backend project",
        )
        run_scenario(
            scenario,
            "up",
            "--build",
            "-d",
            "--wait",
            "--wait-timeout",
            "180",
            "postgres",
            available_service,
            timeout=240,
        )
        require(
            bool(run_scenario(scenario, "ps", "--quiet", available_service).stdout.strip()),
            f"The supporting {available_service} service did not start",
        )
        require(
            not run_scenario(scenario, "ps", "--quiet", missing_service).stdout.strip(),
            f"The optional {missing_service} service started before the cold-start check",
        )
        require(
            not run_scenario(scenario, "ps", "--quiet", "backend").stdout.strip(),
            f"{label} started the backend before the cold-start check",
        )
        run_scenario(
            scenario,
            "up",
            "--build",
            "-d",
            "--wait",
            "--wait-timeout",
            "180",
            "backend",
            "web",
            timeout=300,
        )

        backend_port = services["backend"]["environment"]["SERVER_PORT"]
        proxy_port = services["web"]["environment"]["BACKEND_PORT"]
        require(
            str(backend_port) == str(proxy_port),
            "Backend SERVER_PORT and web BACKEND_PORT do not share one effective value",
        )
        if server_port is not None:
            require(
                str(backend_port) == str(server_port),
                "Compose did not apply the requested backend port override",
            )

        readiness_status, readiness_body = status_at(scenario["base_url"], "/api/health/readiness")
        liveness_status, _ = status_at(scenario["base_url"], "/api/health/liveness")
        integration_status, integration_body = status_at(
            scenario["base_url"], "/api/health/integration"
        )
        require(
            readiness_status == 200 and json.loads(readiness_body)["status"] == "UP",
            f"{label} did not keep database readiness healthy",
        )
        require(liveness_status == 200, f"{label} did not keep liveness healthy")
        require(
            integration_status == 503 and json.loads(integration_body)["status"] == "DOWN",
            f"{label} did not report the missing optional integration as degraded",
        )
        require(
            status_at(scenario["base_url"], "/")[0] == 200,
            f"{label} web shell did not start",
        )

        backend_pid = backend_process(scenario["compose"])
        if browser:
            browser_cold_start(scenario["base_url"], "ready")
        inventory_state = (
            verify_cold_kafka_inventory(scenario) if label == "cold-kafka" else None
        )

        run_scenario(
            scenario,
            "up",
            "--build",
            "-d",
            "--wait",
            "--wait-timeout",
            "180",
            missing_service,
            timeout=240,
        )
        wait_for_at(scenario["base_url"], "/api/health/integration", 200)
        require(
            backend_process(scenario["compose"]) == backend_pid,
            f"Starting {missing_service} restarted the backend instead of recovering health live",
        )
        if inventory_state is not None:
            verify_cold_kafka_inventory_recovered(scenario, inventory_state)
        if server_port is not None:
            for invalid_port in ("0", "65536", "not-a-port"):
                invalid_healthcheck = execute(
                    [
                        "docker",
                        "run",
                        "--rm",
                        "--env",
                        f"SERVER_PORT={invalid_port}",
                        "--entrypoint",
                        "java",
                        services["backend"]["image"],
                        "-cp",
                        "/app/healthcheck",
                        "Healthcheck",
                    ],
                    failure_expected=True,
                    timeout=30,
                )
                require(
                    "SERVER_PORT must be"
                    in invalid_healthcheck.stdout + invalid_healthcheck.stderr,
                    f"Healthcheck accepted invalid SERVER_PORT={invalid_port}",
                )
        cleanup_scenario(scenario)
        print(
            f"PASS: cold start without {missing_service}; readiness, degraded integration "
            "and live recovery",
            flush=True,
        )

    def verify_web_cold_start_without_backend(browser=False):
        scenario = new_scenario("cold-web-only")
        require(
            not run_scenario(scenario, "ps", "--quiet", "backend").stdout.strip(),
            "Web-only scenario is not a fresh project",
        )
        run_scenario(
            scenario,
            "up",
            "--build",
            "-d",
            "--wait",
            "--wait-timeout",
            "120",
            "web",
            timeout=240,
        )
        require(
            wait_for_at(scenario["base_url"], "/healthz", 204) == b"",
            "Web health endpoint failed without a backend container",
        )
        page_status, page = status_at(scenario["base_url"], "/")
        require(
            page_status == 200 and b"StockRescue" in page,
            "Web shell failed without a backend",
        )
        api_status, _ = status_at(scenario["base_url"], "/api/health/readiness")
        require(
            api_status == 502,
            f"Missing backend returned unexpected readiness status {api_status}",
        )
        require(
            not run_scenario(scenario, "ps", "--quiet", "backend").stdout.strip(),
            "Web-only scenario unexpectedly started a backend",
        )
        if browser:
            browser_cold_start(scenario["base_url"], "unavailable")
        cleanup_scenario(scenario)
        print("PASS: web cold start without backend DNS; UI reports unavailable", flush=True)

    smoke_topic = f"stockrescue.infrastructure.smoke.{uuid4().hex}"
    smoke_offset = 0

    def smoke(failure_expected=False, broker_address="kafka:9092"):
        nonlocal smoke_offset
        backend_pid = backend_process()
        correlation = uuid4().hex
        record = f"correlation-id:{correlation}\t{correlation}\tstockrescue-infrastructure-check"
        produced = kafka_cli(
            "kafka-console-producer",
            "--bootstrap-server",
            broker_address,
            "--topic",
            smoke_topic,
            "--sync",
            "--reader-property",
            "parse.key=true",
            "--reader-property",
            "parse.headers=true",
            "--command-property",
            "max.block.ms=2000",
            "--command-property",
            "request.timeout.ms=2000",
            "--command-property",
            "delivery.timeout.ms=5000",
            "--command-property",
            "linger.ms=0",
            input_text=record + "\n",
            failure_expected=failure_expected,
        )
        if failure_expected:
            return produced
        # Only this checker writes to partition 0 of its fresh, isolated topic.
        consumed = kafka_cli(
            "kafka-console-consumer",
            "--bootstrap-server",
            "kafka:9092",
            "--topic",
            smoke_topic,
            "--partition",
            "0",
            "--offset",
            str(smoke_offset),
            "--max-messages",
            "1",
            "--timeout-ms",
            "8000",
            "--command-property",
            "enable.auto.commit=false",
            "--command-property",
            "allow.auto.create.topics=false",
            "--command-property",
            "default.api.timeout.ms=5000",
            "--command-property",
            "request.timeout.ms=2000",
            "--formatter-property",
            "print.key=true",
            "--formatter-property",
            "print.headers=true",
        )
        require(
            record in consumed.stdout.splitlines(),
            "No matching Kafka key, payload and correlation header received",
        )
        smoke_offset += 1
        print(
            f"PASS: Kafka CLI consumed record; correlationId={correlation}",
            flush=True,
        )
        require(
            backend_process() == backend_pid,
            "Smoke replaced the backend application process",
        )

    configuration = {}
    completed = False
    primary_error = None
    try:
        configuration = json.loads(run("config", "--format", "json").stdout)
        for name, service in configuration["services"].items():
            ports = service.get("ports", [])
            if name == "web":
                require(
                    len(ports) == 1 and ports[0]["host_ip"] == "127.0.0.1",
                    "Proxy is not loopback-only",
                )
            else:
                require(not ports, f"Private service {name} publishes a host port")
        require(
            configuration["networks"]["internal"]["internal"] is True,
            "Private network is not internal",
        )
        require(
            not any(
                "DATABASE" in name or "POSTGRES" in name
                for name in configuration["services"]["intelligence"].get("environment", {})
            ),
            "Python receives operational DB credentials",
        )
        backend_dependencies = configuration["services"]["backend"].get("depends_on", {})
        require(
            set(backend_dependencies) == {"postgres"}
            and backend_dependencies["postgres"]["condition"] == "service_healthy",
            "Backend must wait only for healthy PostgreSQL before startup",
        )
        require(
            not configuration["services"]["web"].get("depends_on"),
            "Web startup must not depend on backend DNS or health",
        )
        require(
            str(configuration["services"]["backend"]["environment"]["SERVER_PORT"])
            == str(configuration["services"]["web"]["environment"]["BACKEND_PORT"]),
            "Default backend and proxy ports do not share one Compose value",
        )
        print(
            "PASS: private ports, loopback proxy and Python credential boundary", flush=True
        )

        if (arguments.inventory_recovery_e2e_only or arguments.operational_configuration_e2e_only
                or arguments.store_configuration_e2e_only or arguments.browser_suite_only
                or arguments.inventory_ledger_e2e_only or arguments.transfer_e2e_only or arguments.staff_access_e2e_only
                or arguments.operator_journey_e2e_only or arguments.catalog_e2e_only
                or arguments.data_import_e2e_only or arguments.data_import_upload_recovery_e2e_only):
            run("up", "--build", "-d", "--wait", "--wait-timeout", "180")
            require(
                json.loads(wait_for("/api/health/readiness", 200))["status"] == "UP",
                "Backend is not ready",
            )
            require(
                json.loads(wait_for("/api/health/integration", 200))["status"] == "UP",
                "Integration is not healthy",
            )
            if arguments.transfer_e2e_only:
                browser_tests = ["e2e/transfers.spec.ts"]
            elif arguments.staff_access_e2e_only:
                browser_tests = ["e2e/staff-access.spec.ts"]
            elif arguments.operator_journey_e2e_only:
                browser_tests = ["e2e/operator-journey.spec.ts"]
            elif arguments.catalog_e2e_only == "recovery":
                browser_tests = ["e2e/catalog.spec.ts", "--grep", "owner preserves original labels and independent sources"]
            elif arguments.catalog_e2e_only:
                browser_tests = ["e2e/catalog.spec.ts"]
            elif arguments.data_import_upload_recovery_e2e_only:
                browser_tests = [
                    "e2e/data-imports.spec.ts",
                    "--grep",
                    "upload intent recovers the same server-accepted file",
                ]
            elif arguments.data_import_e2e_only == "product-recovery":
                browser_tests = ["e2e/data-imports.spec.ts", "--grep", "owner reviews a UTF-8 product import"]
            elif arguments.data_import_e2e_only == "complete-store":
                browser_tests = ["e2e/data-imports.spec.ts", "--grep", "operators import, configure and open a complete store"]
            elif arguments.data_import_e2e_only:
                browser_tests = ["e2e/data-imports.spec.ts"]
            elif arguments.inventory_ledger_e2e_only:
                browser_tests = ["e2e/inventory.spec.ts"]
            elif arguments.store_configuration_e2e_only:
                browser_tests = [
                    "e2e/stores.spec.ts",
                    "e2e/zone-archive.spec.ts",
                    "e2e/operational-configuration.spec.ts",
                ]
            elif arguments.browser_suite_only:
                browser_tests = ["--grep-invert", "cold-start"]
            elif arguments.operational_configuration_e2e_only:
                browser_tests = ["e2e/operational-configuration.spec.ts"]
            else:
                browser_tests = ["e2e/inventory-command-recovery.spec.ts"]
            subprocess.run(
                [pnpm_executable, "--dir", "frontend", "exec", "playwright", "test", *browser_tests],
                check=True,
                env={
                    **os.environ,
                    "BASE_URL": base_url,
                    "STOCKRESCUE_TEST_PROJECT": project,
                    "STOCKRESCUE_TEST_ENV_FILE": str(environment_file),
                },
                timeout=600 if arguments.browser_suite_only or arguments.data_import_e2e_only == "all"
                else 420 if arguments.data_import_e2e_only else 360,
            )
            print(
                "PASS: isolated stock transfer browser journey"
                if arguments.transfer_e2e_only
                else "PASS: isolated staff invitation and access browser journey"
                if arguments.staff_access_e2e_only
                else "PASS: isolated organization operator browser journey"
                if arguments.operator_journey_e2e_only
                else "PASS: isolated catalog browser workflows"
                if arguments.catalog_e2e_only
                else "PASS: isolated data import upload recovery browser test"
                if arguments.data_import_upload_recovery_e2e_only
                else "PASS: isolated data import browser workflows"
                if arguments.data_import_e2e_only
                else "PASS: isolated inventory ledger browser test"
                if arguments.inventory_ledger_e2e_only
                else "PASS: isolated store, zone archive and operational configuration browser tests"
                if arguments.store_configuration_e2e_only
                else "PASS: full isolated browser suite"
                if arguments.browser_suite_only
                else "PASS: isolated scheduled lane configuration browser test"
                if arguments.operational_configuration_e2e_only
                else "PASS: isolated read-only inventory command recovery browser test",
                flush=True,
            )
            if arguments.data_import_backup_restore:
                verify_data_import_backup_restore()
            completed = True
            return

        verify_optional_dependency_cold_start(
            "cold-kafka", "intelligence", server_port=18081, browser=arguments.browser
        )
        verify_optional_dependency_cold_start("cold-python", "kafka")
        verify_web_cold_start_without_backend(browser=arguments.browser)

        run("up", "--build", "-d", "--wait", "--wait-timeout", "180")
        require(
            json.loads(wait_for("/api/health/readiness", 200))["status"] == "UP",
            "Backend is not ready",
        )
        require(
            json.loads(wait_for("/api/health/integration", 200))["status"] == "UP",
            "Integration is not healthy",
        )
        require(b"StockRescue" in wait_for("/", 200), "Frontend was not served")
        verify_backend_structured_logs(run("ps", "--quiet", "backend").stdout.strip())
        account_browser, account_user_id, account_organization_id = verify_account_login()
        intelligence_container = launch_standalone(
            "standalone-intelligence",
            configuration["services"]["intelligence"]["image"],
        )
        require(
            json.loads(
                probe_container(
                    intelligence_container,
                    (
                        "python",
                        "-c",
                        (
                            "import urllib.request; print(urllib.request.urlopen("
                            "'http://127.0.0.1:8000/health/ready', timeout=2).read().decode())"
                        ),
                    ),
                )
            )["status"]
            == "UP",
            "Standalone Python image is not ready",
        )
        standalone_runtime = json.loads(
            subprocess.check_output(
                ["docker", "inspect", intelligence_container], text=True, timeout=10
            )
        )[0]
        require(
            not any(
                item.startswith(("DATABASE_", "POSTGRES_"))
                for item in standalone_runtime["Config"].get("Env", [])
            ),
            "Standalone Python image received DB credentials",
        )
        python_client = execute(
            [
                "docker",
                "run",
                "--rm",
                "--network",
                configuration["networks"]["internal"]["name"],
                "--entrypoint",
                "python",
                configuration["services"]["intelligence"]["image"],
                "-c",
                (
                    "import urllib.request; print(urllib.request.urlopen("
                    f"'http://{intelligence_container}:8000/health/ready', timeout=2)"
                    ".read().decode())"
                ),
            ],
            timeout=30,
        )
        require(
            json.loads(python_client.stdout)["status"] == "UP",
            "Standalone Python image is not reachable from another container",
        )

        missing_config = execute(
            [
                "docker",
                "run",
                "--rm",
                "--network",
                configuration["networks"]["internal"]["name"],
                "--memory",
                "512m",
                "--env",
                "SERVER_ADDRESS=0.0.0.0",
                configuration["services"]["backend"]["image"],
            ],
            failure_expected=True,
            timeout=30,
        )
        missing_message = missing_config.stdout + missing_config.stderr
        require(
            "Required service setting" in missing_message
            and any(
                name in missing_message
                for name in (
                    "DATABASE_URL",
                    "DATABASE_USERNAME",
                    "DATABASE_PASSWORD",
                    "KAFKA_BOOTSTRAP_SERVERS",
                    "INTELLIGENCE_BASE_URL",
                )
            ),
            "Backend did not clearly reject missing required service configuration",
        )

        backend_container = launch_standalone(
            "standalone-backend",
            configuration["services"]["backend"]["image"],
            (
                ("SERVER_ADDRESS", "0.0.0.0"),
                ("DATABASE_URL", "jdbc:postgresql://postgres:5432/stockrescue"),
                ("DATABASE_USERNAME", "stockrescue_app"),
                ("DATABASE_PASSWORD", database_password),
                ("KAFKA_BOOTSTRAP_SERVERS", "kafka:9092"),
                ("INTELLIGENCE_BASE_URL", "http://intelligence:8000"),
            ),
        )
        require(
            probe_container(
                backend_container,
                (
                    "java",
                    "-Xms8m",
                    "-Xmx16m",
                    "-cp",
                    "/app/healthcheck",
                    "Healthcheck",
                ),
                seconds=90,
            )
            == "",
            "Standalone backend image is not ready",
        )
        web_container = launch_standalone(
            "standalone-web",
            configuration["services"]["web"]["image"],
            (("BACKEND_HOST", backend_container), ("BACKEND_PORT", "8080")),
        )
        require(
            probe_container(
                web_container,
                ("wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/healthz"),
            )
            == "",
            "Standalone web health failed",
        )
        require(
            json.loads(
                probe_container(
                    web_container,
                    (
                        "wget",
                        "-q",
                        "-O",
                        "-",
                        "http://127.0.0.1:8080/api/health/readiness",
                    ),
                )
            )["status"]
            == "UP",
            "Standalone proxy could not reach its configured backend hostname",
        )
        page = probe_container(
            web_container, ("wget", "-q", "-O", "-", "http://127.0.0.1:8080/")
        ).encode()
        require(b"StockRescue" in page, "Standalone web did not serve its page")
        scripts = re.findall(rb'<script[^>]+src="([^"]+\.js)"', page)
        require(scripts, "Standalone web page did not reference its JavaScript bundle")
        bundles = b"".join(
            probe_container(
                web_container,
                (
                    "wget",
                    "-q",
                    "-O",
                    "-",
                    f"http://127.0.0.1:8080{script.decode('ascii')}",
                ),
            ).encode()
            for script in scripts
        )
        require(
            b"local-admin-change-me" not in bundles
            and b"local-app-change-me" not in bundles,
            "Development credentials were embedded in the static frontend",
        )
        for service in ("web", "backend", "intelligence"):
            image = configuration["services"][service]["image"]
            image_runtime = json.loads(
                subprocess.check_output(
                    ["docker", "image", "inspect", image], text=True, timeout=10
                )
            )[0]
            require(
                not any(
                    item.startswith(("DATABASE_PASSWORD=", "POSTGRES_ADMIN_PASSWORD="))
                    for item in image_runtime["Config"].get("Env", [])
                ),
                f"{service} image contains a development credential",
            )
        for container in (web_container, backend_container, intelligence_container):
            stop_standalone(container)
        print(
            "PASS: app images run outside Compose with explicit service addresses, "
            "read-only roots, "
            "health checks and clear missing-config failure",
            flush=True,
        )
        for service in ("web", "backend", "intelligence"):
            identifier = run("ps", "--quiet", service).stdout.strip()
            runtime = json.loads(
                subprocess.check_output(
                    ["docker", "inspect", identifier], text=True, timeout=10
                )
            )[0]
            require(
                runtime["Config"]["User"].split(":")[0] not in ("", "0", "root"),
                f"{service} runs as root",
            )
            if service == "intelligence":
                require(
                    not any(
                        item.startswith(("DATABASE_", "POSTGRES_"))
                        for item in runtime["Config"].get("Env", [])
                    ),
                    "Python image contains DB credentials",
                )
        topics = kafka_cli(
            "kafka-topics", "--bootstrap-server", "kafka:9092", "--list"
        ).stdout.splitlines()
        require(
            not any(
                topic.startswith("stockrescue.infrastructure.smoke.")
                for topic in topics
            ),
            "Default runtime created a smoke topic",
        )
        kafka_cli(
            "kafka-topics",
            "--bootstrap-server",
            "kafka:9092",
            "--create",
            "--topic",
            smoke_topic,
            "--partitions",
            "1",
            "--replication-factor",
            "1",
            "--config",
            "retention.ms=60000",
        )
        smoke()
        smoke()
        print(
            "PASS: proxy, Flyway/PG readiness, real Java-to-Python request "
            "and repeated isolated Kafka receipt",
            flush=True,
        )

        for service in ("intelligence", "kafka", "postgres"):
            outage_error = None
            try:
                broker_address = kafka_container_address() if service == "kafka" else "kafka:9092"
                run("stop", service)
                path = (
                    "/api/health/readiness"
                    if service == "postgres"
                    else "/api/health/integration"
                )
                wait_for(path, 503)
                require(
                    status("/api/health/liveness")[0] == 200,
                    "Dependency outage breaks process liveness",
                )
                if service != "postgres":
                    require(
                        status("/api/health/readiness")[0] == 200,
                        "Optional dependency blocks DB readiness",
                    )
                if service == "kafka":
                    require_broker_stopped()
                    require_kafka_unavailable_failure(
                        smoke(failure_expected=True, broker_address=broker_address)
                    )
                if service == "postgres":
                    session_status, _ = account_request(account_browser, "/api/v1/auth/me")
                    require(
                        session_status == 503,
                        f"Session storage outage returned HTTP {session_status}, expected 503",
                    )
            except Exception as error:
                outage_error = error
            try:
                run("start", service)
                wait_for("/api/health/readiness", 200)
                wait_for("/api/health/integration", 200)
            except Exception:
                if outage_error is None:
                    raise
                outage_error.add_note(
                    f"Recovery also failed for {service}; see the isolated failure diagnostics."
                )
            if outage_error is not None:
                raise outage_error
            if service == "kafka":
                smoke()
            print(
                f"PASS: {service} outage is visible; liveness and recovery verified",
                flush=True,
            )

        run("up", "-d", "--force-recreate", "--wait", "--wait-timeout", "180", "backend")
        wait_for("/api/health/readiness", 200)
        wait_for("/api/health/integration", 200)
        verify_account_restart_and_logout(account_browser, account_user_id, account_organization_id)
        version = run(
            "exec",
            "-T",
            "postgres",
            "psql",
            "-U",
            "stockrescue_admin",
            "-d",
            "stockrescue",
            "-Atc",
            "SELECT count(*) FROM public.flyway_schema_history WHERE success AND type = 'SQL'",
        ).stdout.strip()
        migrations = root / "backend/src/main/resources/db/migration"
        require(
            version == str(len(list(migrations.glob("V*__*.sql")))),
            "Migration history changed across non-destructive restart",
        )
        privileges = run(
            "exec",
            "-T",
            "postgres",
            "psql",
            "-U",
            "stockrescue_admin",
            "-d",
            "stockrescue",
            "-Atc",
            "SELECT rolsuper OR rolcreatedb OR rolcreaterole FROM pg_roles "
            "WHERE rolname='stockrescue_app'",
        ).stdout.strip()
        require(privileges == "f", "Application role has administrative privileges")
        smoke()
        kafka_cli(
            "kafka-topics",
            "--bootstrap-server",
            "kafka:9092",
            "--delete",
            "--topic",
            smoke_topic,
        )
        deletion_deadline = time.monotonic() + 10
        while True:
            topics = kafka_cli(
                "kafka-topics", "--bootstrap-server", "kafka:9092", "--list"
            ).stdout.splitlines()
            if smoke_topic not in topics:
                break
            require(
                time.monotonic() < deletion_deadline,
                "Isolated smoke topic was not removed",
            )
            time.sleep(0.25)
        wait_for("/api/health/integration", 200)
        print(
            "PASS: single backend application JVM; diagnostics healthy without a smoke topic",
            flush=True,
        )
        if arguments.browser:
            subprocess.run(
                [
                    pnpm_executable,
                    "--dir",
                    "frontend",
                    "exec",
                    "playwright",
                    "test",
                    "--grep-invert",
                    "cold-start",
                ],
                check=True,
                env={
                    **os.environ,
                    "BASE_URL": base_url,
                    "STOCKRESCUE_TEST_PROJECT": project,
                    "STOCKRESCUE_TEST_ENV_FILE": str(environment_file),
                },
                timeout=600,
            )
        print("PASS: integrated foundation checks", flush=True)
        completed = True
    except BaseException as error:
        primary_error = error
        diagnostic = collect_failure_diagnostics(error)
        if diagnostic:
            print(f"DEBUG: sanitized Compose diagnostics saved to {diagnostic}", flush=True)
        else:
            print("WARNING: sanitized Compose diagnostics could not be written", file=sys.stderr, flush=True)
        raise
    finally:
        cleanup_errors = []
        preserve_resources = not completed and arguments.keep_on_failure
        if not preserve_resources:
            for container in standalone_containers:
                try:
                    result = subprocess.run(
                        ["docker", "rm", "--force", container],
                        check=False,
                        capture_output=True,
                        text=True,
                        encoding="utf-8",
                        errors="replace",
                        timeout=15,
                    )
                    if result.returncode:
                        cleanup_errors.append(redact(result.stderr or result.stdout))
                except Exception as error:
                    cleanup_errors.append(redact(str(error)))
            for scenario in reversed(scenario_projects):
                try:
                    result = subprocess.run(
                        scenario["compose"] + ["down", "--volumes", "--remove-orphans"],
                        check=False,
                        capture_output=True,
                        text=True,
                        encoding="utf-8",
                        errors="replace",
                        timeout=60,
                    )
                    if result.returncode:
                        cleanup_errors.append(redact(result.stderr or result.stdout))
                    else:
                        scenario["environment_file"].unlink(missing_ok=True)
                except Exception as error:
                    cleanup_errors.append(redact(str(error)))
            try:
                run("down", "--volumes", "--remove-orphans", timeout=60)
            except Exception as error:
                cleanup_errors.append(redact(str(error)))

        keep_environment = preserve_resources or bool(cleanup_errors)
        if not keep_environment:
            try:
                environment_file.unlink(missing_ok=True)
            except OSError as error:
                cleanup_errors.append(redact(str(error)))

        if preserve_resources:
            print(
                f"DEBUG: retained isolated project {project} and env file {environment_file}",
                flush=True,
            )
            for scenario in scenario_projects:
                print(
                    "DEBUG: retained isolated project "
                    f"{scenario['project']} and env file {scenario['environment_file']}",
                    flush=True,
                )
        elif completed and not cleanup_errors:
            print(
                f"PASS: isolated Compose project {project} and its ephemeral volume removed",
                flush=True,
            )

        if cleanup_errors:
            diagnostic = diagnostic_directory / f"{project}-cleanup.log"
            diagnostic_written = True
            try:
                write_private_environment_file(
                    diagnostic,
                    f"scenario: {project}\n"
                    f"captured_at_utc: {datetime.now(timezone.utc).isoformat()}\n"
                    + "\n".join(cleanup_errors),
                )
            except Exception as error:
                diagnostic_written = False
                if primary_error is None:
                    raise RuntimeError(
                        "Isolated project cleanup failed and its diagnostics could not be written"
                    ) from error
            if primary_error is not None:
                detail = (
                    f"safe diagnostics are in {diagnostic}"
                    if diagnostic_written
                    else "safe cleanup diagnostics could not be written"
                )
                print(
                    f"WARNING: cleanup also failed; {detail}",
                    file=sys.stderr,
                    flush=True,
                )
            else:
                raise RuntimeError(
                    f"Isolated project cleanup failed; safe diagnostics are in {diagnostic}"
                )


if __name__ == "__main__":
    main()

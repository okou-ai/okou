"""Export a bounded, read-only original-offer snapshot using Python 3 and psql."""

import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

SERVICE = "app"
COLLECTIONS = ("offers", "payments", "grants", "orgGrants")
OUTPUT = Path("original-offer-audit-report.cms")


def main():
    # This file is owned by this operator. A failed rerun must not publish stale evidence.
    OUTPUT.unlink(missing_ok=True)
    try:
        certificate = os.environ["AUDIT_RECIPIENT_CERT"]
        if not certificate.startswith("-----BEGIN CERTIFICATE-----"):
            raise ValueError("Expected recipient certificate")
        valid_certificate = subprocess.run(
            ["openssl", "x509", "-noout", "-checkend", "0"],
            input=certificate,
            text=True,
            capture_output=True,
            timeout=5,
        )
        if valid_certificate.returncode:
            raise ValueError("Invalid or expired recipient certificate")
        invoice_hashes = json.loads(os.environ.get("AUDIT_INVOICE_HASHES", "[]"))
        if not isinstance(invoice_hashes, list) or len(invoice_hashes) > 900:
            raise ValueError("Invalid invoice scope")
        if any(
            not isinstance(i, str) or not re.fullmatch(r"[0-9a-f]{64}", i)
            for i in invoice_hashes
        ):
            raise ValueError("Invalid invoice identity")
        if len(set(invoice_hashes)) != len(invoice_hashes):
            raise ValueError("Duplicate invoice identity")
        url = urlsplit(os.environ["DATABASE_URL"])
        if (
            url.scheme not in ("postgres", "postgresql")
            or not url.hostname
            or not url.username
            or not url.password
        ):
            raise ValueError("Invalid database connection")
        # libpq environment fields keep credentials out of process arguments and diagnostics.
        env = {
            k: v
            for k, v in os.environ.items()
            if not k.startswith("PG") and k != "DATABASE_URL"
        }
        env.update(
            PGHOST=url.hostname,
            PGPORT=str(url.port or 5432),
            PGUSER=unquote(url.username),
            PGPASSWORD=unquote(url.password),
            PGDATABASE=unquote(url.path.lstrip("/")),
            PGSSLMODE=parse_qs(url.query).get("sslmode", ["require"])[0],
            PGCONNECT_TIMEOUT="8",
            PGAPPNAME="original-offer-audit",
            PGCLIENTENCODING="UTF8",
        )
        if env["PGSSLMODE"] == "verify-full":
            env["PGSSLROOTCERT"] = "system"
        command = [
            "psql",
            "--no-psqlrc",
            "--quiet",
            "--tuples-only",
            "--no-align",
            "--set",
            "ON_ERROR_STOP=1",
            "--set",
            "invoice_hashes=" + json.dumps(invoice_hashes),
            "--file",
            str(Path(__file__).with_name("snapshot.sql")),
        ]
        result = subprocess.run(
            command, env=env, capture_output=True, text=True, timeout=60
        )
        if result.returncode or len(result.stdout.encode()) > 32 * 1024 * 1024:
            raise ValueError("Database audit failed")
        report = json.loads(result.stdout)
        if (
            report.get("service") != SERVICE
            or report.get("environment") != "production"
        ):
            raise ValueError("Unexpected snapshot identity")
        if report.get("complete") is not True or report.get("readOnly") is not True:
            raise ValueError("Incomplete or writable snapshot")
        if any(
            not isinstance(report.get(k), list) or len(report[k]) > 10000
            for k in COLLECTIONS
        ):
            raise ValueError("Invalid snapshot collection")
        report["commit"] = os.environ.get("GITHUB_SHA")
        report["runId"] = os.environ.get("GITHUB_RUN_ID")
        report["runAttempt"] = os.environ.get("GITHUB_RUN_ATTEMPT")
        report["counts"] = {k: len(report[k]) for k in COLLECTIONS}
        # Stage privately and publish last; never emit financial rows on the job console.
        with tempfile.TemporaryDirectory(
            prefix=".offer-audit-", dir=OUTPUT.parent
        ) as stage:
            staged = Path(stage) / "report.json"
            staged.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
            staged.chmod(0o600)
            recipient = Path(stage) / "recipient.pem"
            recipient.write_text(certificate)
            encrypted = Path(stage) / "report.cms"
            sealed = subprocess.run(
                [
                    "openssl",
                    "cms",
                    "-encrypt",
                    "-aes-256-gcm",
                    "-binary",
                    "-in",
                    str(staged),
                    "-outform",
                    "DER",
                    "-out",
                    str(encrypted),
                    "-recip",
                    str(recipient),
                    "-keyopt",
                    "rsa_padding_mode:oaep",
                    "-keyopt",
                    "rsa_oaep_md:sha256",
                ],
                capture_output=True,
                timeout=15,
            )
            if sealed.returncode:
                raise ValueError("Report encryption failed")
            encrypted.chmod(0o600)
            os.replace(encrypted, OUTPUT)
        print(json.dumps({"service": SERVICE, "complete": True, "encrypted": True}))
        return 0
    except (Exception, KeyboardInterrupt):
        print("Original-offer audit failed; no report published.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

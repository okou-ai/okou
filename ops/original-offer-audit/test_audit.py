"""PostgreSQL CLI contract tests; fixtures are synthetic and loopback-only."""

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from urllib.parse import unquote, urlsplit

HERE = Path(__file__).parent
SERVICE = "app"
FIRST = "00000000-0000-4000-8000-000000000001"


class AuditTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.keys = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.keys.cleanup)
        cls.key = Path(cls.keys.name) / "recipient.key"
        cls.cert = Path(cls.keys.name) / "recipient.pem"
        generated = subprocess.run(
            [
                "openssl",
                "req",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-nodes",
                "-subj",
                "/CN=local-offer-audit-test",
                "-days",
                "1",
                "-keyout",
                str(cls.key),
                "-out",
                str(cls.cert),
            ],
            capture_output=True,
            timeout=15,
        )
        if generated.returncode:
            raise RuntimeError("Could not prepare an isolated test recipient")
        url = urlsplit(os.environ["TEST_DATABASE_URL"])
        if url.hostname not in (
            "127.0.0.1",
            "localhost",
            "::1",
        ) or not url.path.startswith("/offer_audit_test_"):
            raise RuntimeError("Use an isolated loopback offer_audit_test_ database")
        cls.db_env = {
            **os.environ,
            "PGHOST": url.hostname,
            "PGPORT": str(url.port or 5432),
            "PGUSER": unquote(url.username or "postgres"),
            "PGPASSWORD": unquote(url.password or ""),
            "PGDATABASE": url.path.lstrip("/"),
            "PGSSLMODE": "disable",
        }

    def db(self, sql):
        result = subprocess.run(
            ["psql", "-XqAt", "-v", "ON_ERROR_STOP=1"],
            input=sql,
            env=self.db_env,
            text=True,
            capture_output=True,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.output = Path(self.temp.name) / "original-offer-audit-report.cms"
        self.db((HERE / "fixtures.sql").read_text())

    def invoke(self, **extra):
        env = {
            **os.environ,
            "DATABASE_URL": os.environ["TEST_DATABASE_URL"],
            "AUDIT_RECIPIENT_CERT": self.cert.read_text(),
            **extra,
        }
        return subprocess.run(
            [sys.executable, str(HERE / "run.py")],
            cwd=self.temp.name,
            env=env,
            text=True,
            capture_output=True,
            timeout=70,
        )

    def snapshot(self, **extra):
        result = self.invoke(**extra)
        self.assertEqual(result.returncode, 0, result.stderr)
        opened = subprocess.run(
            [
                "openssl",
                "cms",
                "-decrypt",
                "-inform",
                "DER",
                "-in",
                str(self.output),
                "-recip",
                str(self.cert),
                "-inkey",
                str(self.key),
            ],
            capture_output=True,
            timeout=15,
        )
        self.assertEqual(opened.returncode, 0)
        self.assertNotIn("private-canary", opened.stdout.decode())
        self.assertNotIn("in_paid", result.stdout)
        self.assertFalse(
            (Path(self.temp.name) / "original-offer-audit-report.json").exists()
        )
        report = json.loads(opened.stdout)
        self.assertTrue(report["readOnly"])
        self.assertTrue(report["complete"])
        self.assertEqual(self.output.stat().st_mode & 0o777, 0o600)
        return report

    def test_report_retains_the_original_operations(self):
        report = self.snapshot()
        self.assertEqual(len(report["offers"]), 3)
        deleted = next(x for x in report["offers"] if x["invoice_id"] == "in_deleted")
        self.assertTrue(deleted["withdrawn"])
        self.assertEqual([x["invoice_id"] for x in report["payments"]], ["in_paid"])
        self.assertEqual(report["grants"][0]["idempotency_key"], "invoice:in_paid")
        self.assertEqual(report["orgGrants"], [])

    def test_missing_table_cannot_publish_stale_or_empty_evidence(self):
        self.snapshot()
        self.db("DROP TABLE billing_task_invoice_offers CASCADE")
        result = self.invoke()
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.output.exists())
        self.assertNotIn("billing_task_invoice_offers", result.stderr)

    def test_record_cap_cannot_publish_a_partial_report(self):
        self.snapshot()
        self.db(
            "INSERT INTO billing_task_invoice_offers(invoice_id) SELECT 'in_overflow_' || n FROM generate_series(1,10001) n"
        )
        result = self.invoke()
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.output.exists())

    def test_invalid_recipient_cannot_publish_unencrypted_evidence(self):
        self.snapshot()
        result = self.invoke(
            AUDIT_RECIPIENT_CERT="-----BEGIN CERTIFICATE-----\ninvalid\n-----END CERTIFICATE-----"
        )
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.output.exists())
        self.assertFalse(
            (Path(self.temp.name) / "original-offer-audit-report.json").exists()
        )

    def test_connection_errors_do_not_expose_credentials(self):
        self.output.write_text("stale")
        result = self.invoke(
            DATABASE_URL="postgresql://bad:credential-canary@127.0.0.1:1/offer_audit_test_bad?sslmode=disable"
        )
        self.assertEqual(result.returncode, 1)
        self.assertFalse(self.output.exists())
        self.assertNotIn("credential-canary", result.stdout + result.stderr)
        self.assertNotIn("postgresql://", result.stdout + result.stderr)

    def test_external_invoice_scope_finds_payments_without_projections(self):
        digest = hashlib.sha256(b"in_unprojected").hexdigest()
        report = self.snapshot(AUDIT_INVOICE_HASHES=json.dumps([digest]))
        self.assertEqual(report["suppliedInvoiceHashes"], [digest])
        self.assertEqual(
            {x["invoice_id"] for x in report["payments"]}, {"in_paid", "in_unprojected"}
        )
        self.assertEqual(report["orgGrants"][0]["invoice_id"], "in_unprojected")
        self.assertNotIn("in_other", json.dumps(report))

    def test_invalid_external_scope_cannot_publish_evidence(self):
        for value in [
            json.dumps(["a" * 64, "a" * 64]),
            '["bad\'; DROP TABLE x; --"]',
            "{}",
            "[null]",
        ]:
            with self.subTest(value=value):
                result = self.invoke(AUDIT_INVOICE_HASHES=value)
                self.assertEqual(result.returncode, 1)
                self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()

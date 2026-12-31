#!/usr/bin/env python3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

CHECK = Path(__file__).resolve().parents[1] / "checks" / "check-product-names.py"
MIGRATIONS = "turbo/packages/db/src/migrations/"


class ProductNamesTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.git("init", "-q")
        self.commit()

    def git(self, *args):
        return subprocess.check_output(
            [
                "git",
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.test",
                *args,
            ],
            cwd=self.root,
        )

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "--allow-empty", "-qm", "fixture")

    def write(self, path, data):
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(data)

    def check(self, expected):
        self.commit()
        result = subprocess.run(
            [sys.executable, str(CHECK), "HEAD^", "HEAD"],
            cwd=self.root,
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertEqual(result.returncode, int(bool(expected)), result.stderr)
        lines = result.stderr.splitlines()[1:]
        self.assertCountEqual(lines, expected)

    def test_new_references_in_each_surface(self):
        self.write(
            "api/contracts.ts",
            'const applyAtomGrant = "/api/internal/atom/subscriptions";',
        )
        self.write(".env.local.tpl", "OKOU_MARKETING_ORIGIN=x\nMARKETING_VERSION=y")
        self.write(".github/workflows/deploy.yml", "env: {MARKETING_SOURCE: x}")
        self.write(
            MIGRATIONS + "002_new.sql", 'CREATE TABLE "marketing_rewards"(id int);'
        )
        self.write("src/atom-grants.ts", "export {};")
        self.check(
            [
                "api/contracts.ts: +1 applyAtomGrant",
                "api/contracts.ts: +1 api/internal/atom/subscriptions",
                ".env.local.tpl: +1 OKOU_MARKETING_ORIGIN",
                ".env.local.tpl: +1 MARKETING_VERSION",
                ".github/workflows/deploy.yml: +1 MARKETING_SOURCE",
                MIGRATIONS + "002_new.sql: +1 marketing_rewards",
                "src/atom-grants.ts: +1 src/atom-grants.ts",
            ]
        )

    def test_allowances_only_shrink_and_are_specific_to_name_and_path(self):
        self.write("api.ts", "atomGrant(); atomGrant(); marketingReward();")
        self.commit()
        self.write("api.ts", "  atomGrant();\n")
        self.check([])
        self.write("api.ts", "atomGrant(); atomGrant();")
        self.write("other.ts", "marketingReward();")
        self.check(["api.ts: +1 atomGrant", "other.ts: +1 marketingReward"])
        self.write("api.ts", "atomGrant(); atomToken();")
        self.check(["api.ts: +1 atomToken"])

    def test_info_plist_only_exempts_xcode_version_substitution(self):
        self.write(
            "ios/Share/Info.plist",
            "<string>$(MARKETING_VERSION)</string><key>MARKETING_ORIGIN</key>",
        )
        self.write("ios/Other.plist", "$(MARKETING_VERSION)")
        self.check([
            "ios/Share/Info.plist: +1 MARKETING_ORIGIN",
            "ios/Other.plist: +1 MARKETING_VERSION",
        ])

    def test_neutral_names_documentation_and_standard_spellings(self):
        self.write(
            "util.ts",
            'Atomics.load(); atomicWrite(); atomicity(); "application/atom+xml"',
        )
        self.write("ios/project.pbxproj", "MARKETING_VERSION = 1;")
        self.write("docs/architecture.md", "Marketing migration")
        self.write(
            MIGRATIONS + "meta/002_snapshot.json", '{"table":"marketing_rewards"}'
        )
        self.check([])

    def test_retirement_sql_still_checks_rename_destinations_and_other_statements(self):
        self.write(
            MIGRATIONS + "001_drop_marketing_grants.sql",
            """
DROP TABLE IF EXISTS "public"."marketing_grants";
ALTER TABLE settings DROP COLUMN IF EXISTS "atom_id";
ALTER TABLE "atom_grants" RENAME TO grants;
ALTER TABLE accounts RENAME COLUMN "atom_id" TO external_id;
""",
        )
        self.check([])
        self.write(
            MIGRATIONS + "002.sql",
            """
ALTER TABLE grants RENAME TO atom_grants;
ALTER TABLE accounts RENAME COLUMN external_id TO marketing_id;
DROP TABLE atom_grants; CREATE TABLE marketing_codes (id int);
""",
        )
        self.check(
            [
                MIGRATIONS + "002.sql: +1 " + name
                for name in ("atom_grants", "marketing_id", "marketing_codes")
            ]
        )


if __name__ == "__main__":
    unittest.main()

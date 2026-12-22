"""Run under pg_virtualenv. Every fixture is connection-local."""

import unittest
from unittest.mock import patch

import bindings
import psycopg2


class Publication(unittest.TestCase):
    def setUp(self):
        connection = psycopg2.connect("")
        self.addCleanup(connection.close)
        connection.autocommit = True
        self.cur = connection.cursor()
        self.cur.execute("""
            CREATE TEMP TABLE org_metadata (
                org_id text PRIMARY KEY, stripe_customer_id text UNIQUE,
                tier text DEFAULT 'limited-free-1', stripe_subscription_id text,
                created_at timestamp DEFAULT '2026-04-01', updated_at timestamp
            );
            CREATE TEMP TABLE org_plan_entitlements (
                org_id text PRIMARY KEY, plan_key text DEFAULT 'limited-free-1',
                status text DEFAULT 'active'
            );
            INSERT INTO org_metadata (org_id)
            SELECT 'org_' || n FROM generate_series(1, 300) AS n;
            INSERT INTO org_plan_entitlements (org_id) SELECT org_id FROM org_metadata;
        """)
        self.pairs = {f"org_{n}": f"cus_{n}" for n in range(1, 301)}
        self.customers = {org: {cid} for org, cid in self.pairs.items()}
        self.active = set(self.pairs)
        cohort = patch.object(bindings, "COHORT", bindings.digest(self.pairs))
        cohort.start()
        self.addCleanup(cohort.stop)

    def plan(self):
        return bindings.plan(self.cur, self.pairs, self.customers, self.active)

    def changed(self):
        self.cur.execute(
            "SELECT org_id,stripe_customer_id FROM org_metadata WHERE updated_at IS NOT NULL"
        )
        return dict(self.cur.fetchall())

    def test_only_missing_live_free_bindings_are_published(self):
        self.cur.execute("""
            UPDATE org_metadata SET stripe_customer_id='cus_1' WHERE org_id='org_1';
            UPDATE org_metadata SET tier='pro' WHERE org_id='org_2';
            UPDATE org_plan_entitlements SET status='suspended' WHERE org_id='org_3';
            UPDATE org_metadata SET stripe_subscription_id='sub_4' WHERE org_id='org_4';
        """)
        self.active.remove("org_5")
        pending = self.plan()
        self.assertEqual(pending, {f"org_{n}": f"cus_{n}" for n in range(6, 301)})
        self.assertEqual(self.changed(), {})
        with self.assertRaises(bindings.Stopped):
            bindings.publish(self.cur, pending, bindings.digest(self.pairs))
        self.assertEqual(self.changed(), {})
        bindings.publish(self.cur, pending, bindings.digest(pending))
        self.assertEqual(self.changed(), pending)
        self.assertEqual(self.plan(), {})

    def test_duplicate_remote_and_foreign_owner_block_the_plan(self):
        self.customers["org_1"].add("cus_other")
        with self.assertRaises(bindings.Stopped):
            self.plan()
        self.customers["org_1"].remove("cus_other")
        self.cur.execute(
            "INSERT INTO org_metadata(org_id, stripe_customer_id) VALUES ('other','cus_1')"
        )
        with self.assertRaises(bindings.Stopped):
            self.plan()

    def test_conflict_during_canary_does_not_reach_later_batches(self):
        pending = self.plan()
        self.cur.execute(
            "UPDATE org_metadata SET stripe_customer_id='cus_else' WHERE org_id='org_1'"
        )
        with self.assertRaises(bindings.Stopped):
            bindings.publish(self.cur, pending, bindings.digest(pending))
        self.cur.execute(
            "SELECT stripe_customer_id FROM org_metadata WHERE org_id='org_1'"
        )
        self.assertEqual(self.cur.fetchone(), ("cus_else",))
        self.assertEqual(set(self.changed()), set(sorted(pending)[1:10]))
        with self.assertRaises(bindings.Stopped):
            self.plan()

    def test_changed_receipt_cannot_extend_scope(self):
        self.pairs["org_1"] = "cus_other"
        self.customers["org_1"] = {"cus_other"}
        with self.assertRaises(bindings.Stopped):
            self.plan()


if __name__ == "__main__":
    unittest.main()

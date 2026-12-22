"""One-time publication of existing live Stripe IDs. See README.md for recovery."""

import hashlib
import http.client
import json
import os
import sys
import time
from collections import defaultdict
from contextlib import closing
from urllib.parse import urlencode, urlsplit

import psycopg2

# The creation interval is only a locator. The verified org/customer pairs,
# including already published pairs, must match the independent receipt exactly.
FIRST = 1797920658
LAST = 1797922475
COHORT = "e7d8fb4ce2fb25462d8d15e21f31c016fcdda062d69ef2146322b6a30d396d27"


class Stopped(Exception):
    """Only fixed, non-sensitive reasons may appear in workflow output."""


def require(condition, reason):
    if not condition:
        raise Stopped(reason)


def digest(pairs):
    body = "".join(f"{org}={pairs[org]}\n" for org in sorted(pairs))
    return hashlib.sha256(body.encode()).hexdigest()


def page(host, path, key, params):
    for attempt in range(4):
        with closing(http.client.HTTPSConnection(host, timeout=20)) as conn:
            conn.request(
                "GET",
                path + "?" + urlencode(params),
                headers={
                    "Authorization": "Bearer " + key,
                    "User-Agent": "Okou billing reconciliation",
                },
            )
            response = conn.getresponse()
            if response.status == 200:
                return json.load(response)
            if response.status != 429 and response.status < 500:
                raise Stopped(f"{host} read failed (HTTP {response.status})")
        time.sleep(2**attempt)
    raise Stopped(f"{host} reads exhausted")


def stripe_candidates(key):
    # Include customers outside the issuance interval when detecting collisions.
    params = {"limit": 100}
    candidates = {}
    customers = defaultdict(set)
    seen = set()
    while True:
        result = page("api.stripe.com", "/v1/customers", key, params)
        for item in result["data"]:
            cid = item["id"]
            require(item["livemode"] is True and cid not in seen, "Invalid Stripe page")
            seen.add(cid)
            metadata = item["metadata"]
            org = metadata.get("orgId")
            if not org or metadata.get("vm0_environment") == "preview":
                continue
            customers[org].add(cid)
            if FIRST <= item["created"] <= LAST:
                candidates[org] = cid
        if not result["has_more"]:
            return candidates, customers
        params["starting_after"] = result["data"][-1]["id"]


def current_memberships(key):
    orgs = {}
    while True:
        result = page(
            "api.clerk.com",
            "/v1/organizations",
            key,
            {
                "limit": 500,
                "offset": len(orgs),
                "order_by": "created_at",
                "include_members_count": "true",
            },
        )
        for row in result["data"]:
            require(row["id"] not in orgs, "Clerk pagination changed")
            orgs[row["id"]] = row["members_count"]
        if len(orgs) == result["total_count"]:
            return {org for org, count in orgs.items() if count > 0}
        require(
            result["data"] and len(orgs) < result["total_count"],
            "Incomplete Clerk page",
        )


def workspace_state(cur, ids):
    cur.execute(
        """
        SELECT m.org_id, m.stripe_customer_id,
               m.tier = 'limited-free-1' AND m.stripe_subscription_id IS NULL
               AND p.plan_key = 'limited-free-1' AND p.status = 'active'
        FROM org_metadata m
        LEFT JOIN org_plan_entitlements p ON p.org_id = m.org_id
        WHERE m.org_id = ANY(%s::text[])
          AND m.created_at < timestamp '2026-11-30 16:00:00'
        """,
        (list(ids),),
    )
    return {org: (cid, free) for org, cid, free in cur}


def plan(cur, candidates, customers, active):
    state = workspace_state(cur, candidates)
    cohort = {org: candidates[org] for org in state}
    require(digest(cohort) == COHORT, "Historical identity set changed")
    pending = {}
    for org, expected in cohort.items():
        require(customers[org] == {expected}, "Ambiguous Stripe identity")
        current, free = state[org]
        require(current in (None, expected), "Conflicting App binding")
        if free and current is None and org in active:
            pending[org] = expected
    cur.execute(
        """SELECT org_id, stripe_customer_id FROM org_metadata
           WHERE stripe_customer_id = ANY(%s::text[])""",
        (list(cohort.values()),),
    )
    for org, cid in cur:
        require(cohort.get(org) == cid, "Customer bound to another workspace")
    return pending


def verify(cur, pairs):
    state = workspace_state(cur, pairs)
    require(
        {org: cid for org, (cid, _) in state.items()} == pairs,
        "App read-back mismatch. Inspect current state before a fresh plan.",
    )


def publish(cur, pending, reviewed):
    require(digest(pending) == reviewed, "Missing or stale plan digest")
    ordered = sorted(pending)
    offset = 0
    while offset < len(ordered):
        keys = ordered[offset : offset + (10 if offset == 0 else 250)]
        batch = {org: pending[org] for org in keys}
        # Autocommit one bounded statement. A concurrent matching publication
        # is accepted by read-back only. Never replay a failed write.
        cur.execute(
            """
            UPDATE org_metadata m
            SET stripe_customer_id = i.value, updated_at = now()
            FROM jsonb_each_text(%s::jsonb) i, org_plan_entitlements p
            WHERE m.org_id = i.key AND p.org_id = m.org_id
              AND m.created_at < timestamp '2026-11-30 16:00:00'
              AND m.stripe_customer_id IS NULL AND m.stripe_subscription_id IS NULL
              AND m.tier = 'limited-free-1'
              AND p.plan_key = 'limited-free-1' AND p.status = 'active'
            """,
            (json.dumps(batch),),
        )
        verify(cur, batch)
        if offset == 0:
            print("First batch verified", flush=True)
        offset += len(batch)
    verify(cur, pending)


def run():
    mode = os.environ["MODE"]
    require(mode in ("plan", "apply"), "Invalid mode")
    require(
        os.environ["GITHUB_WORKFLOW_REF"]
        == "okou-ai/okou/.github/workflows/bind-historical-stripe-customers.yml@refs/heads/main"
        and os.environ["GITHUB_EVENT_NAME"] == "workflow_dispatch"
        and os.environ["GITHUB_RUN_ATTEMPT"] == "1",
        "Require a fresh production dispatch from main",
    )
    url = os.environ["DATABASE_URL"]
    endpoint = urlsplit(url)
    require(
        endpoint.hostname.endswith(".neon.tech")
        and "-pooler." in endpoint.hostname
        and endpoint.path == "/neondb"
        and endpoint.username == "neondb_owner",
        "Unexpected production writer",
    )
    clerk_key = os.environ["CLERK_SECRET_KEY"]
    require(clerk_key.startswith("sk_live_"), "Require production Clerk")
    candidates, customers = stripe_candidates(os.environ["STRIPE_SECRET_KEY"])
    active = current_memberships(clerk_key)
    with closing(
        psycopg2.connect(
            url,
            connect_timeout=10,
            sslmode="verify-full",
            sslrootcert="/etc/ssl/certs/ca-certificates.crt",
        )
    ) as conn:
        conn.autocommit = True
        with conn.cursor() as cur:
            pending = plan(cur, candidates, customers, active)
            if mode == "apply":
                publish(cur, pending, os.environ["REVIEWED_PLAN_SHA256"])
                require(
                    not plan(cur, candidates, customers, active),
                    "Pending bindings remain",
                )
                print("Publication verified")
            else:
                print(f"Pending bindings: {bool(pending)}")
                print(f"Plan SHA-256: {digest(pending)}")


if __name__ == "__main__":
    try:
        run()
    except Stopped as error:
        sys.exit(str(error))
    except (
        psycopg2.Error,
        http.client.HTTPException,
        OSError,
        ValueError,
        LookupError,
        TypeError,
    ) as error:
        # Provider bodies, connection strings and failed SQL contain private data.
        sys.exit(f"Stopped ({type(error).__name__}). Reconcile before a fresh plan.")

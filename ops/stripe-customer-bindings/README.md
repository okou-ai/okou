# Historical Stripe customer bindings

Run **Bind historical Stripe customers** manually from `main` in the protected
`production` environment. The operator only reads Stripe and Clerk. It uses
the release workflow's production Neon writer to publish existing customer IDs
to historical Free workspaces with current members. It never inserts an App row.

1. Dispatch `plan` (the default) with no digest. Check the successful run's
   plan digest against the independently verified missing pairs. A plan with
   no pending bindings needs no apply.
2. Dispatch `apply` with that exact digest in `reviewed_plan_sha256`. It
   reconstructs the full receipt, checks eligibility again and verifies the
   first ten writes before continuing in batches of up to 250.
3. Verify the App bindings independently. An interrupted run can have committed
   batches. Inspect current bindings and run a fresh plan before another apply.
   Never retry a write based on a missing response. Resolve identity conflicts
   separately. Retire the operator and its workflow after acceptance.

The fixed receipt covers the December 22 provisioning run. Both digests use
SHA-256 over UTF-8 lines of `orgId=customerId` in ascending org ID order, each
with a trailing newline. The plan only includes eligible missing pairs.
Neither credentials nor the identity list belong in logs or repository files.

The job supplies `STRIPE_SECRET_KEY`, `CLERK_SECRET_KEY`, `DATABASE_URL`,
`MODE` and `REVIEWED_PLAN_SHA256`. Verification failures exit nonzero.
Run the local regression suite with Python 3, Requests, psycopg2 and PostgreSQL from
the repository root using
`pg_virtualenv -t python3 ops/stripe-customer-bindings/test_bindings.py`.

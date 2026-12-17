#!/usr/bin/env bash
# Run from the repository root in the dev container with full Git history:
# bash scripts/verify-promotional-upgrade.sh
# Tests committed HEAD. Each revision runs its own locked dependencies and
# native API harness against one disposable PostgreSQL cluster with pgvector.
# Set TMPDIR to a local volume with room for two pnpm installs. The historical
# helper signs Checkout and verifies it through Stripe's SDK. Only the old
# revision imports it. The upgraded application only receives billing reads.
set -euo pipefail

producer=6ac35d01730cef302800f3bf4958a4b5bf050817 # parent of #55037
reader=$(git rev-parse HEAD)
git cat-file -e "$producer^{commit}"
pg_bin=$(pg_config --bindir)
export PATH="$pg_bin:$PATH"
tmp=$(mktemp -d "${TMPDIR:-$HOME}/promo.XXXXXXXX")
cleanup() {
  if [[ -f "$tmp/db/postmaster.pid" ]]; then
    pg_ctl -D "$tmp/db" -m fast stop || return 1
  fi
  rm -rf -- "$tmp"
}
trap cleanup EXIT

# Never accept a caller-supplied database. Startup must succeed before either
# migration runner can connect, even if another process owns the chosen port.
port=$((20000 + RANDOM))
password=$(openssl rand -hex 24)
initdb -D "$tmp/db" -U postgres --auth-host=scram-sha-256 --auth-local=trust \
  --pwfile=<(printf '%s\n' "$password") --encoding=UTF8 --locale=C
pg_ctl -D "$tmp/db" -o "-h 127.0.0.1 -p $port -k '$tmp' -c timezone=UTC" -l "$tmp/postgres.log" start
export DATABASE_URL="postgresql://postgres:$password@127.0.0.1:$port/vm0_test"
createdb -h "$tmp" -p "$port" -U postgres vm0_test

# Only caller identities cross the revision boundary outside the database.
identity=$(node -p "crypto.randomUUID()")
suite=src/signals/routes/__tests__/promotional-upgrade.test.ts
for phase in producer reader; do
  revision=$producer
  if [[ "$phase" == reader ]]; then revision=$reader; fi
  echo "Checking $phase $revision"
  mkdir "$tmp/$phase"
  git archive "$revision" turbo | tar -x -C "$tmp/$phase"
  (
    cd "$tmp/$phase/turbo"
    pnpm install --frozen-lockfile --reporter=append-only
    pnpm -F @okouai/db db:migrate
    cd apps/api
    cat > "$suite" <<'TS'
import { billingStatusContract } from "@okouai/api-contracts/contracts/billing";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
import { billingStatusRoutes } from "../billing-status";
import { createRouteMocks } from "./helpers/route-test";
TS
    if [[ "$phase" == producer ]]; then
      echo 'import { postOneTimePurchaseCompleted } from "./helpers/stripe-billing-webhook";' >> "$suite"
    fi
    cat >> "$suite" <<TS
const orgId = "org_$identity";
const userId = "user_$identity";
TS
    cat >> "$suite" <<'TS'
const context = testContext();
const client = setupApp({ context, routes: billingStatusRoutes })(billingStatusContract);
const paidAt = Date.parse("2026-12-01T00:00:00Z");
const expiresAt = paidAt + 30 * 86_400_000;

async function status(at: number) {
  mockNow(at);
  createRouteMocks(context).clerk.session(userId, orgId, "org:admin");
  const response = await accept(client.get({
    headers: { authorization: "Bearer clerk-session" },
  }), [200]);
  return response.body;
}

test("preserves the signed Checkout grant through its last valid millisecond", async () => {
  mockOptionalEnv("STRIPE_SECRET_KEY", undefined);
TS
    if [[ "$phase" == producer ]]; then
      cat >> "$suite" <<'TS'
  mockNow(paidAt);
  if (!(await postOneTimePurchaseCompleted(context.signal, {
    orgId, credits: 100_000,
  }))) {
    throw new Error("The historical Checkout producer did not accept the campaign amount");
  }
TS
    fi
    cat >> "$suite" <<'TS'
  const active = await status(expiresAt - 1);
  expect(active.orgId).toBe(orgId);
  expect(active.credits).toBe(100_000);
  expect(active.creditBreakdown).toStrictEqual([
    { category: "promotional", label: "Promotional", credits: 100_000 },
  ]);
  expect(active.creditGrants).toStrictEqual([
    expect.objectContaining({
      source: "one_time_purchase", label: "Promotional", amount: 100_000,
      remaining: 100_000, expiresAt: new Date(expiresAt).toISOString(),
    }),
  ]);
  expect(active.creditExpiry).toStrictEqual({
    expiringNextCycle: 100_000, nextExpiryDate: new Date(expiresAt).toISOString(),
  });
TS
    if [[ "$phase" == reader ]]; then
      cat >> "$suite" <<'TS'
  for (const at of [expiresAt, expiresAt + 1]) {
    const expired = await status(at);
    expect(expired.credits).toBe(0);
    expect(expired.creditBreakdown).toStrictEqual([]);
    expect(expired.creditGrants).toStrictEqual([]);
    expect(expired.creditExpiry).toStrictEqual({
      expiringNextCycle: 0, nextExpiryDate: null,
    });
  }
TS
    fi
    echo '});' >> "$suite"
    pnpm exec prettier --write "$suite"
    pnpm exec oxlint --deny-warnings "$suite"
    pnpm exec eslint --max-warnings 0 "$suite"
    if [[ "$phase" == reader ]]; then
      pnpm exec vitest run "$suite" src/signals/routes/__tests__/billing-status.test.ts
    else
      pnpm exec vitest run "$suite"
    fi
  )
done

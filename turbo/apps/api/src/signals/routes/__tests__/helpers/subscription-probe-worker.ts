import { hkdfSync } from "node:crypto";
import { cronProcessSubscriptionUsageQueriesContract } from "@okouai/api-contracts/contracts/cron";
import { http, HttpResponse } from "msw";

import { accept } from "../../../../__tests__/test-context";
import type { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockOptionalEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";

export const TEST_PROBE_WORKER_URL = "https://subscription-probe.test.local";

export function deriveExpectedProbeSecret(): string {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", "okou-subscription-probe-v1", 32),
  ).toString("hex");
}

export interface MockProbeWorkerHandlers {
  readonly onUsage?: (
    body: Record<string, unknown>,
    request: Request,
  ) => Response | Promise<Response>;
  readonly onCodexResetConsume?: (
    body: Record<string, unknown>,
    request: Request,
  ) => Response | Promise<Response>;
}

export function mockSubscriptionProbeWorker(handlers: MockProbeWorkerHandlers) {
  mockOptionalEnv("SUBSCRIPTION_PROBE_WORKER_URL", TEST_PROBE_WORKER_URL);
  const expectedAuth = `Bearer ${deriveExpectedProbeSecret()}`;
  const usageCalls: Record<string, unknown>[] = [];
  const consumeCalls: Record<string, unknown>[] = [];

  server.use(
    http.post(
      `${TEST_PROBE_WORKER_URL}/v1/probe/usage`,
      async ({ request }) => {
        if (request.headers.get("authorization") !== expectedAuth) {
          return HttpResponse.json({ error: "Unauthorized" }, { status: 401 });
        }
        const body = (await request.json()) as Record<string, unknown>;
        usageCalls.push(body);
        if (handlers.onUsage) {
          return await handlers.onUsage(body, request);
        }
        return HttpResponse.json({
          status: "ok",
          snapshot: { subscriptionUsage: null },
        });
      },
    ),
    http.post(
      `${TEST_PROBE_WORKER_URL}/v1/probe/codex-reset-credit/consume`,
      async ({ request }) => {
        if (request.headers.get("authorization") !== expectedAuth) {
          return HttpResponse.json({ error: "Unauthorized" }, { status: 401 });
        }
        const body = (await request.json()) as Record<string, unknown>;
        consumeCalls.push(body);
        if (handlers.onCodexResetConsume) {
          return await handlers.onCodexResetConsume(body, request);
        }
        return HttpResponse.json({
          status: "ok",
          outcome: "reset",
          snapshot: null,
        });
      },
    ),
  );

  return { usageCalls, consumeCalls };
}

export async function runSubscriptionUsageProbeCron(
  app: Awaited<ReturnType<typeof setupApp>>,
) {
  const cronSecret = env("CRON_SECRET");
  const res = await accept(
    app(cronProcessSubscriptionUsageQueriesContract).process({
      headers: { authorization: `Bearer ${cronSecret}` },
    }),
    [200],
  );
  return res.body;
}

import { accept } from "@okouai/connectors/accept";
import { dataRouterRequests } from "@okouai/db/schema/data-router-request";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { array, literal, number, object, uuid } from "zod";
import { env } from "../../lib/env";
import { writeDb$ } from "../external/db";
import { settleIncludingAbort } from "../utils";
import { fetchDataRouter } from "./data-router-request";
import { recordDataRouterUsage$ } from "./data-router-usage.service";
import { managedAttributionQuery } from "./managed-usage-attribution";

const billingResponse = object({
  result: object({
    isError: literal(false).optional(),
    structuredContent: object({
      records: array(
        object({
          requestId: uuid(),
          credits: number().int().min(0).max(Number.MAX_SAFE_INTEGER),
        }),
      ),
    }),
  }),
});

async function fetchDataRouterCredits(
  url: string,
  token: string,
  requestIds: ReadonlySet<string>,
  signal: AbortSignal,
): Promise<number> {
  const lookup = await settleIncludingAbort(
    (async () => {
      const response = await accept(
        fetchDataRouter(
          url,
          token,
          {
            method: "tools/call",
            params: {
              name: "billing_get",
              arguments: { requestIds: [...requestIds] },
            },
          },
          signal,
        ),
        [200],
      );
      return billingResponse.parse(await response.json());
    })(),
  );
  signal.throwIfAborted();
  if (!lookup.ok) {
    throw new Error("Data Router billing lookup failed", {
      cause: lookup.error,
    });
  }
  const result = lookup.value;
  let credits = 0;
  const observed = new Set<string>();
  for (const receipt of result.result.structuredContent.records) {
    if (!requestIds.has(receipt.requestId) || observed.has(receipt.requestId)) {
      throw new Error(
        "Data Router returned an unexpected or duplicate request",
      );
    }
    observed.add(receipt.requestId);
    credits += receipt.credits;
    if (!Number.isSafeInteger(credits)) {
      throw new Error("Data Router credits exceed the supported range");
    }
  }
  return credits;
}

/** Read current billed Data Router credits for one Run without settling. */
export const readDataRouterRunCredits$ = command(
  async ({ set }, runId: string, signal: AbortSignal): Promise<number> => {
    const url = env("OKOU_DATA_ROUTER_URL");
    const token = env("OKOU_DATA_TOKEN");
    if (!url || !token) {
      return 0;
    }
    const db = set(writeDb$);
    const requests = await db
      .select({ requestId: dataRouterRequests.requestId })
      .from(dataRouterRequests)
      .where(eq(dataRouterRequests.runId, runId));
    signal.throwIfAborted();
    if (requests.length === 0) {
      return 0;
    }
    const requestIds = new Set(
      requests.map((request) => {
        return request.requestId;
      }),
    );
    return await fetchDataRouterCredits(url, token, requestIds, signal);
  },
);

/** One best-effort lookup on the first terminal transition. No reconciliation job. */
export const settleDataRouterRun$ = command(
  async ({ set }, runId: string, signal: AbortSignal) => {
    const url = env("OKOU_DATA_ROUTER_URL");
    const token = env("OKOU_DATA_TOKEN");
    if (!url || !token) {
      return;
    }
    const db = set(writeDb$);
    const requests = await db
      .select({ requestId: dataRouterRequests.requestId })
      .from(dataRouterRequests)
      .where(eq(dataRouterRequests.runId, runId));
    signal.throwIfAborted();
    if (requests.length === 0) {
      return;
    }
    const [attribution] = await db
      .select()
      .from(managedAttributionQuery(runId));
    signal.throwIfAborted();
    if (!attribution) {
      throw new Error("Missing Data Router Run attribution");
    }
    const requestIds = new Set(
      requests.map((request) => {
        return request.requestId;
      }),
    );
    const credits = await fetchDataRouterCredits(
      url,
      token,
      requestIds,
      signal,
    );
    if (credits === 0) {
      return;
    }
    await set(recordDataRouterUsage$, attribution, credits, signal);
    signal.throwIfAborted();
  },
);

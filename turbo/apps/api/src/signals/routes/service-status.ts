import { createHmac } from "node:crypto";
import { cronServiceStatusContract } from "@okouai/api-contracts/contracts/cron";
import { webhookInstatusContract } from "@okouai/api-contracts/contracts/webhooks";
import { command } from "ccstate";
import { env } from "../../lib/env";
import { timingSafeTextEqual } from "../../lib/signed-token";
import { request$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { syncServiceStatus$ } from "../services/service-status.service";
import { safeJsonParse } from "../utils";
import { cronRoute } from "./cron-auth";

const refresh$ = command(({ set }, signal: AbortSignal) => {
  return set(
    syncServiceStatus$,
    AbortSignal.any([signal, AbortSignal.timeout(12_000)]),
  );
});

const receiveInstatus$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const secret = env("INSTATUS_WEBHOOK_SECRET");
    if (env("ENV") !== "production" || !secret) {
      return Response.json(
        { error: "Instatus is not configured" },
        { status: 503 },
      );
    }
    const request = get(request$);
    const signature = request.raw.headers.get("x-instatus-webhook-signature");
    if (!signature) {
      return Response.json({ error: "Missing signature" }, { status: 401 });
    }
    const payload = safeJsonParse(await request.text());
    signal.throwIfAborted();
    if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
      return Response.json({ error: "Invalid notification" }, { status: 400 });
    }
    // Instatus signs JSON.stringify(payload), including the original key order.
    const expected = createHmac("sha256", secret)
      .update(JSON.stringify(payload))
      .digest("hex");
    if (!timingSafeTextEqual(expected, signature)) {
      return Response.json({ error: "Invalid signature" }, { status: 401 });
    }
    await set(refresh$, signal);
    signal.throwIfAborted();
    return Response.json({ success: true });
  },
);

export const serviceStatusRoutes: readonly RouteEntry[] = [
  { route: webhookInstatusContract.post, handler: receiveInstatus$ },
  {
    route: cronServiceStatusContract.sync,
    handler: cronRoute(refresh$),
  },
];

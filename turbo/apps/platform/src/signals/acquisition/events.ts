import { command, state } from "ccstate";
import { acquisitionEventsContract } from "@okouai/api-contracts/client/acquisition-events";
import type { AcquisitionEventRequest } from "@okouai/api-contracts/contracts/acquisition-events";
import {
  initClient,
  trpcRestFetchApi,
} from "@okouai/api-contracts/client/transport";
import {
  recordClientTelemetry,
  startClientTelemetryMeasurement,
} from "../../lib/client-telemetry.ts";
import { resolveApiBaseForTarget } from "../api-base.ts";
import { clerk$ } from "../auth.ts";
import { readClerkToken } from "../clerk-token.ts";
import { detach, Reason } from "../utils.ts";

const postEvent$ = command(
  async ({ get }, tag: AcquisitionEventRequest["tag"], signal: AbortSignal) => {
    const baseUrl = resolveApiBaseForTarget("www");
    const eventId = crypto.randomUUID();
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const userId = clerk.user?.id;
    const orgId = clerk.organization?.id;
    const sessionId = clerk.session?.id;
    if (!userId || !orgId) {
      throw new Error("Authenticated user and organization are required");
    }
    const token = await readClerkToken(clerk, signal);
    signal.throwIfAborted();
    if (
      clerk.user?.id !== userId ||
      clerk.organization?.id !== orgId ||
      clerk.session?.id !== sessionId
    ) {
      throw new DOMException(
        "Acquisition event identity changed",
        "AbortError",
      );
    }
    const client = initClient(acquisitionEventsContract, {
      baseUrl,
      api: (args) => {
        return trpcRestFetchApi(args, { parseResponseBody: false });
      },
    });

    recordClientTelemetry(
      startClientTelemetryMeasurement(),
      {
        event_name: "acquisition.event.send",
        tag,
        user_id: userId,
        org_id: orgId,
      },
      "started",
    );
    // Once sent, the keepalive request must outlive the root signal: Safari
    // aborts the root on unload, which follows a checkout redirect.
    await client.record({
      headers: token ? { authorization: `Bearer ${token}` } : {},
      body: { tag, eventId },
      fetchOptions: { credentials: "include", keepalive: true },
    });
  },
);

// Checkout can replace the page before authentication finishes. Bind the
// token read to this application while leaving the sent request independent.
function createAcquisitionReporter(signal: AbortSignal) {
  return command(({ set }, tag: AcquisitionEventRequest["tag"]) => {
    return set(postEvent$, tag, signal);
  });
}

const reporter$ = state<ReturnType<typeof createAcquisitionReporter> | null>(
  null,
);

export const setupAcquisitionEvents$ = command(
  ({ set }, signal: AbortSignal) => {
    set(reporter$, createAcquisitionReporter(signal));
  },
);

/** Root-owned fire-and-forget events never delay navigation or retry. */
export const sendAcquisitionEvent$ = command(
  ({ get, set }, tag: AcquisitionEventRequest["tag"]): void => {
    const report$ = get(reporter$);
    if (!report$) {
      throw new Error("Acquisition events require application bootstrap");
    }
    detach(set(report$, tag), Reason.Daemon, "acquisition event");
  },
);

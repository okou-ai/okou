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

type AcquisitionTag = AcquisitionEventRequest["tag"];

async function postEvent(
  clerkPromise: ReturnType<typeof clerk$.read>,
  tag: AcquisitionTag,
  signal: AbortSignal,
) {
  const baseUrl = resolveApiBaseForTarget("www");
  const eventId = crypto.randomUUID();
  const clerk = await clerkPromise;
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
    throw new DOMException("Acquisition event identity changed", "AbortError");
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
}

// Checkout can close its panel immediately. Bootstrap owns authentication for
// both kinds of event, independently of the page or panel that triggered it.
interface AcquisitionReporter {
  send(
    clerk: ReturnType<typeof clerk$.read>,
    tag: AcquisitionTag,
  ): Promise<void>;
}
const reporter$ = state<AcquisitionReporter | null>(null);

export const setupAcquisitionEvents$ = command(
  ({ set }, signal: AbortSignal) => {
    set(reporter$, {
      send(clerk, tag) {
        return postEvent(clerk, tag, signal);
      },
    });
  },
);

/** Root-owned fire-and-forget events never delay navigation or retry. */
export const sendAcquisitionEvent$ = command(
  ({ get }, tag: AcquisitionTag): void => {
    const reporter = get(reporter$);
    if (!reporter) {
      throw new Error("Acquisition events require application bootstrap");
    }
    detach(reporter.send(get(clerk$), tag), Reason.Daemon, "acquisition event");
  },
);

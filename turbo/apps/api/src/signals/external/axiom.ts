import { accept, HttpStatusError } from "@okouai/connectors/accept";
import { Axiom } from "@axiomhq/js";
import { serializeError } from "@okouai/core/log-utils";

import {
  AXIOM_EDGE_DOMAIN,
  AXIOM_EDGE_ORIGIN,
  createAxiomFetch,
} from "../../lib/axiom-fetch";
import { env, optionalEnv } from "../../lib/env";
import { logger, writeNativeTelemetry } from "../../lib/log";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { singleton } from "../../lib/singleton";
import { requestIO } from "../context/request-io";
import {
  awaitWithSignal,
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

const L = logger("api:axiom");

function logClientError(error: Error, dataset?: string): void {
  L.error("Axiom client operation failed", {
    client: "telemetry",
    ...(dataset === undefined ? {} : { dataset }),
    failureKind: error.name === "TimeoutError" ? "timeout" : "transport_error",
    api_commit_sha: env("GIT_COMMIT_SHA"),
    error: serializeError(error),
  });
}

const axiomIngestClients = singleton(() => {
  return new Map<string, Axiom>();
});

export function getDatasetName(base: string): string {
  return `vm0-${base}-${env("AXIOM_DATASET_SUFFIX")}`;
}

function axiomIngestClientForDataset(dataset: string): Axiom | null {
  const token = optionalEnv("AXIOM_TOKEN_TELEMETRY");
  if (!token) {
    return null;
  }

  const clients = axiomIngestClients();
  const existing = clients.get(dataset);
  if (existing) {
    return existing;
  }

  const client = new Axiom({
    token,
    edge: AXIOM_EDGE_DOMAIN,
    fetch: createAxiomFetch(),
    onError: (error) => {
      logClientError(error, dataset);
    },
  });
  clients.set(dataset, client);
  return client;
}

export function ingestToAxiom(
  dataset: string,
  events: readonly Record<string, unknown>[],
): boolean {
  const runtime = currentRequestRuntime();
  if (runtime) {
    if (dataset === getDatasetName("run-context")) {
      // Snapshots contain prompts and belong only in their private store.
      // A Worker cannot share an SDK batch or an in-flight flush across requests.
      requestIO().telemetry(
        writePrivateSnapshots(
          dataset,
          events,
          AbortSignal.any([runtime.signal, AbortSignal.timeout(2000)]),
        ),
      );
      return true;
    }
    if (dataset !== getDatasetName("web-logs")) {
      throw new Error("Worker telemetry requires an explicit destination");
    }
    for (const event of events) {
      writeNativeTelemetry(dataset, event);
    }
    return true;
  }
  const client = axiomIngestClientForDataset(dataset);
  if (!client) {
    return false;
  }
  client.ingest(dataset, [...events]);
  return true;
}

function isNonNegativeInteger(value: unknown): value is number {
  return Number.isInteger(value) && typeof value === "number" && value >= 0;
}

/** Return false when unconfigured. Only a complete receipt confirms delivery. */
export async function ingestAxiomDirect(
  dataset: string,
  events: readonly Record<string, unknown>[],
  signal: AbortSignal,
): Promise<boolean> {
  signal.throwIfAborted();
  const token = optionalEnv("AXIOM_TOKEN_TELEMETRY");
  if (!token) {
    return false;
  }
  const url = new URL(
    `/v1/ingest/${encodeURIComponent(dataset)}`,
    AXIOM_EDGE_ORIGIN,
  );
  const eventCount = events.length;
  const fetchResult = await settleIncludingAbort(
    awaitWithSignal(
      accept(
        fetch(url, {
          method: "POST",
          headers: {
            accept: "application/json",
            authorization: `Bearer ${token}`,
            "content-type": "application/json",
          },
          body: JSON.stringify(events),
          signal,
        }),
        [200],
      ),
      signal,
    ),
  );
  if (!fetchResult.ok) {
    if (fetchResult.error instanceof HttpStatusError) {
      const response = fetchResult.error.response;
      // Error bodies may echo private snapshots. No caller needs their contents.
      if (response.body) {
        startUntrackedBestEffortCleanup(response.body.cancel());
      }
      signal.throwIfAborted();
      throw new Error(`Axiom ingest failed with status ${response.status}`);
    }
    throw fetchResult.error;
  }
  const response = fetchResult.value;
  const readResult = await settleIncludingAbort(
    awaitWithSignal(response.json(), signal),
  );
  if (!readResult.ok) {
    if (response.body) {
      startUntrackedBestEffortCleanup(response.body.cancel());
    }
    signal.throwIfAborted();
    throw new Error("Unable to read Axiom ingest receipt");
  }
  signal.throwIfAborted();
  const receipt: unknown = readResult.value;
  if (
    !isRecord(receipt) ||
    receipt.ingested !== eventCount ||
    receipt.failed !== 0 ||
    !isNonNegativeInteger(receipt.processedBytes) ||
    (receipt.blocksCreated !== undefined &&
      !isNonNegativeInteger(receipt.blocksCreated)) ||
    (receipt.walLength !== undefined &&
      !isNonNegativeInteger(receipt.walLength)) ||
    (receipt.failures !== undefined &&
      (!Array.isArray(receipt.failures) || receipt.failures.length !== 0))
  ) {
    throw new Error("Axiom did not confirm the complete batch");
  }
  return true;
}

async function writePrivateSnapshots(
  dataset: string,
  events: readonly Record<string, unknown>[],
  signal: AbortSignal,
): Promise<void> {
  const result = await settleIncludingAbort(
    ingestAxiomDirect(dataset, events, signal),
  );
  if (!result.ok || !result.value) {
    // Never copy a private ingest response into a shared log.
    L.error("Run context delivery failed", {
      dataset,
      eventCount: events.length,
    });
  }
}

export async function flushAxiom(): Promise<void> {
  if (currentRequestRuntime() || !optionalEnv("AXIOM_TOKEN_TELEMETRY")) {
    return;
  }
  const flushes = Array.from(axiomIngestClients(), ([dataset, client]) => {
    return { dataset, promise: client.flush() };
  });
  const results = await Promise.allSettled(
    flushes.map(({ promise }) => {
      return promise;
    }),
  );
  for (const [index, result] of results.entries()) {
    if (result.status === "rejected") {
      L.error("Axiom client flush failed", {
        client: "telemetry",
        dataset: flushes[index]!.dataset,
        api_commit_sha: env("GIT_COMMIT_SHA"),
        error: serializeError(result.reason),
      });
    }
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

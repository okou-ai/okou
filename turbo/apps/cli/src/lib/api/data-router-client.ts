import { setTimeout as delay } from "node:timers/promises";
import {
  Client,
  StreamableHTTPClientTransport,
} from "@modelcontextprotocol/client";
import { json, number, object, record, string, unknown as zUnknown } from "zod";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { dataRouterHistoryContract } from "@okouai/api-contracts/contracts/data-router";
import {
  DATA_ROUTER_PROTOCOL_VERSION,
  dataRouterToolsPageSchema,
  type DataRouterFamily,
  type DataRouterTool,
} from "@okouai/api-contracts/contracts/data-router-tools";
import {
  ApiRequestError,
  getClientConfig,
  handleError,
} from "./core/client-factory";

const envelopeSchema = object({
  requestId: string().optional(),
  data: object({ status: number().int(), body: zUnknown() }),
});
const argumentsSchema = record(string(), json());

const DATA_ROUTER_TIMEOUT_MS = 300_000;
const MAX_TRANSIENT_RETRIES = 2;
const TRANSIENT_RETRY_DELAYS_MS = [250, 750] as const;
const TRANSIENT_HTTP_STATUSES = new Set([502, 503, 504]);
const TRANSIENT_ERROR_CODES = new Set([
  "ECONNRESET",
  "ECONNREFUSED",
  "ETIMEDOUT",
  "EPIPE",
  "EAI_AGAIN",
  "ENOTFOUND",
  "UND_ERR_CONNECT_TIMEOUT",
  "UND_ERR_HEADERS_TIMEOUT",
  "UND_ERR_BODY_TIMEOUT",
  "UND_ERR_SOCKET",
]);

function httpStatusFromError(error: unknown): number | undefined {
  if (typeof error !== "object" || error === null) return undefined;
  const candidate = error as {
    status?: unknown;
    code?: unknown;
    data?: unknown;
  };
  if (typeof candidate.status === "number") return candidate.status;
  if (
    typeof candidate.code === "number" &&
    candidate.code >= 100 &&
    candidate.code <= 599
  ) {
    return candidate.code;
  }
  if (typeof candidate.data === "object" && candidate.data !== null) {
    const dataStatus = (candidate.data as { status?: unknown }).status;
    if (typeof dataStatus === "number") return dataStatus;
  }
  return undefined;
}

function isTransientDataRouterError(error: unknown): boolean {
  let current: unknown = error;
  for (let depth = 0; depth < 4 && current !== undefined; depth++) {
    const status = httpStatusFromError(current);
    if (status !== undefined) {
      return TRANSIENT_HTTP_STATUSES.has(status);
    }
    if (typeof current === "object" && current !== null) {
      const code = (current as { code?: unknown }).code;
      if (typeof code === "string" && TRANSIENT_ERROR_CODES.has(code)) {
        return true;
      }
    }
    if (current instanceof TypeError) return true;
    if (
      current instanceof Error &&
      /\bfetch failed\b|socket hang up|network error|ECONNRESET|ETIMEDOUT/i.test(
        current.message,
      )
    ) {
      return true;
    }
    current =
      typeof current === "object" && current !== null && "cause" in current
        ? (current as { cause?: unknown }).cause
        : undefined;
  }
  return false;
}

async function waitForTransientRetry(
  attempt: number,
  deadline: number,
): Promise<boolean> {
  const backoff = TRANSIENT_RETRY_DELAYS_MS[attempt];
  if (backoff === undefined) return false;
  const remaining = Math.ceil(deadline - performance.now());
  if (remaining <= backoff) return false;
  await delay(backoff);
  return true;
}

// The SDK owns each wire timer. Charge discovery and history reads to the same
// budget and never dispatch a paid call after that budget has been spent.
function requestOptions(deadline: number) {
  const remaining = Math.ceil(deadline - performance.now());
  if (remaining <= 0) throw new Error("Data Router operation timed out");
  return { timeout: remaining, maxTotalTimeout: remaining };
}

async function ownedRequestIds(): Promise<string[]> {
  const client = initClient(dataRouterHistoryContract, await getClientConfig());
  const result = await client.list({ headers: {} });
  if (result.status !== 200)
    handleError(result, "Failed to read Data request history");
  return result.body.requestIds;
}

export function getDataRouterUrl(): URL {
  return new URL(
    process.env.OKOU_DATA_ROUTER_URL ?? "https://data.okou.ai/mcp",
  );
}

function createClient(): {
  client: Client;
  transport: StreamableHTTPClientTransport;
} {
  const transport = new StreamableHTTPClientTransport(getDataRouterUrl(), {
    reconnectionOptions: {
      initialReconnectionDelay: 1_000,
      maxReconnectionDelay: 1_000,
      reconnectionDelayGrowFactor: 1,
      maxRetries: 0,
    },
    onInsufficientScope: "throw",
    maxStepUpRetries: 0,
  });
  const client = new Client(
    { name: "okou-data-cli", version: "1.0.0" },
    {
      // Pinned: no fallback to the 2025 initialize handshake.
      versionNegotiation: {
        mode: { pin: DATA_ROUTER_PROTOCOL_VERSION },
        probe: { maxRetries: 0 },
      },
      inputRequired: { autoFulfill: false },
    },
  );
  return { client, transport };
}

async function closeClient(client: Client): Promise<void> {
  const [closed] = await Promise.allSettled([client.close()]);
  if (closed.status === "rejected")
    process.stderr.write("Warning: Data Router connection cleanup failed.\n");
}

async function connectWithRetry(deadline: number): Promise<Client> {
  for (let attempt = 0; ; attempt++) {
    const { client, transport } = createClient();
    try {
      await client.connect(transport, requestOptions(deadline));
      return client;
    } catch (error) {
      await closeClient(client);
      if (
        attempt < MAX_TRANSIENT_RETRIES &&
        isTransientDataRouterError(error) &&
        (await waitForTransientRetry(attempt, deadline))
      ) {
        continue;
      }
      throw error;
    }
  }
}

interface DataRouterCatalog {
  readonly tools: DataRouterTool[];
  readonly families: DataRouterFamily[];
}

async function discoverCatalogOnce(
  client: Client,
  deadline: number,
): Promise<DataRouterCatalog> {
  const tools: DataRouterTool[] = [];
  const families = new Map<string, DataRouterFamily>();
  let cursor: string | undefined;
  const cursors = new Set<string>();
  do {
    const page = dataRouterToolsPageSchema.parse(
      await client.request(
        { method: "tools/list", params: cursor ? { cursor } : {} },
        requestOptions(deadline),
      ),
    );
    tools.push(...page.tools);
    for (const family of page._meta["ai.okou/data"].families) {
      if (!families.has(family.id)) families.set(family.id, family);
    }
    cursor = page.nextCursor;
    if (cursor && cursors.has(cursor))
      throw new Error("Data Router returned a repeated discovery cursor");
    if (cursor) cursors.add(cursor);
  } while (cursor);
  return { tools, families: [...families.values()] };
}

async function connectAndDiscover(
  deadline: number,
): Promise<{ client: Client; catalog: DataRouterCatalog }> {
  for (let attempt = 0; ; attempt++) {
    const client = await connectWithRetry(deadline);
    try {
      const catalog = await discoverCatalogOnce(client, deadline);
      return { client, catalog };
    } catch (error) {
      await closeClient(client);
      if (
        attempt < MAX_TRANSIENT_RETRIES &&
        isTransientDataRouterError(error) &&
        (await waitForTransientRetry(attempt, deadline))
      ) {
        continue;
      }
      throw error;
    }
  }
}

/** Router owns family IDs and their text; the CLI never enumerates them. */
export async function listDataRouterCatalog(): Promise<DataRouterCatalog> {
  await getClientConfig();
  const deadline = performance.now() + DATA_ROUTER_TIMEOUT_MS;
  const { client, catalog } = await connectAndDiscover(deadline);
  try {
    return catalog;
  } finally {
    await closeClient(client);
  }
}

interface DataRouterCallResult {
  readonly status: number;
  readonly body: unknown;
  /** Router's billing and log identity for this call, when it reports one. */
  readonly requestId?: string;
  /** Whether caller-owned request history was added to the arguments. */
  readonly requestHistory: boolean;
}

async function executeToolOnce(
  client: Client,
  name: string,
  parsedArgs: Record<string, unknown>,
  requestHistory: boolean,
  readOnly: boolean,
  deadline: number,
): Promise<DataRouterCallResult> {
  const result = await client
    .request(
      {
        method: "tools/call",
        params: { name, arguments: parsedArgs },
      },
      requestOptions(deadline),
    )
    .catch((cause: unknown) => {
      if (readOnly) throw cause;
      throw new Error(
        "Data Router did not return a complete response; the request may have executed and incurred a charge. Do not repeat it automatically.",
        { cause },
      );
    });
  const parsed = envelopeSchema.safeParse(result.structuredContent);
  if (!parsed.success && result.isError)
    return { status: 400, body: result, requestHistory };
  if (!parsed.success)
    throw new ApiRequestError(
      readOnly
        ? "Data Router returned an invalid tool response."
        : "Data Router returned an invalid tool response; the request may have executed and incurred a charge. Do not repeat it automatically.",
      "INVALID_DATA_RESPONSE",
      502,
    );
  const { requestId, data } = parsed.data;
  return { ...data, ...(requestId ? { requestId } : {}), requestHistory };
}

/** MITM injects authentication and records the billing identity returned by Router. */
export async function callDataRouterTool(
  name: string,
  input: Record<string, unknown>,
): Promise<DataRouterCallResult> {
  await getClientConfig();
  const deadline = performance.now() + DATA_ROUTER_TIMEOUT_MS;
  const initial = await connectAndDiscover(deadline);
  let client = initial.client;
  const { catalog } = initial;
  try {
    const tool = catalog.tools.find((entry) => {
      return entry.name === name;
    });
    const requestHistory =
      tool?._meta?.["ai.okou/data"]?.requestHistory === true;
    const readOnly = tool?.annotations?.readOnlyHint === true;
    const args = requestHistory
      ? { ...input, requestIds: await ownedRequestIds() }
      : input;
    const parsedArgs = argumentsSchema.parse(args);
    if (!readOnly) {
      return await executeToolOnce(
        client,
        name,
        parsedArgs,
        requestHistory,
        false,
        deadline,
      );
    }
    for (let attempt = 0; ; attempt++) {
      try {
        const result = await executeToolOnce(
          client,
          name,
          parsedArgs,
          requestHistory,
          true,
          deadline,
        );
        if (
          TRANSIENT_HTTP_STATUSES.has(result.status) &&
          attempt < MAX_TRANSIENT_RETRIES &&
          (await waitForTransientRetry(attempt, deadline))
        ) {
          continue;
        }
        return result;
      } catch (error) {
        if (
          attempt < MAX_TRANSIENT_RETRIES &&
          isTransientDataRouterError(error) &&
          (await waitForTransientRetry(attempt, deadline))
        ) {
          await closeClient(client);
          client = await connectWithRetry(deadline);
          continue;
        }
        throw new Error(
          "Data Router did not return a complete response for a read-only request.",
          { cause: error },
        );
      }
    }
  } finally {
    await closeClient(client);
  }
}

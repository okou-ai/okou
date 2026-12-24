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

async function withDataRouter<T>(
  operation: (client: Client, deadline: number) => Promise<T>,
): Promise<T> {
  await getClientConfig();
  const deadline = performance.now() + DATA_ROUTER_TIMEOUT_MS;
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
  try {
    await client.connect(transport, requestOptions(deadline));
    return await operation(client, deadline);
  } finally {
    const [closed] = await Promise.allSettled([client.close()]);
    if (closed.status === "rejected")
      process.stderr.write("Warning: Data Router connection cleanup failed.\n");
  }
}

interface DataRouterCatalog {
  readonly tools: DataRouterTool[];
  readonly families: DataRouterFamily[];
}

async function discoverCatalog(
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

/** Router owns family IDs and their text; the CLI never enumerates them. */
export async function listDataRouterCatalog(): Promise<DataRouterCatalog> {
  return withDataRouter(discoverCatalog);
}

interface DataRouterCallResult {
  readonly status: number;
  readonly body: unknown;
  /** Router's billing and log identity for this call, when it reports one. */
  readonly requestId?: string;
  /** Whether caller-owned request history was added to the arguments. */
  readonly requestHistory: boolean;
}

/** MITM injects authentication and records the billing identity returned by Router. */
export async function callDataRouterTool(
  name: string,
  input: Record<string, unknown>,
): Promise<DataRouterCallResult> {
  return withDataRouter(async (client, deadline) => {
    const { tools } = await discoverCatalog(client, deadline);
    const tool = tools.find((entry) => {
      return entry.name === name;
    });
    const requestHistory =
      tool?._meta?.["ai.okou/data"]?.requestHistory === true;
    const args = requestHistory
      ? { ...input, requestIds: await ownedRequestIds() }
      : input;
    const result = await client
      .request(
        {
          method: "tools/call",
          params: { name, arguments: argumentsSchema.parse(args) },
        },
        requestOptions(deadline),
      )
      .catch((cause: unknown) => {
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
        "Data Router returned an invalid tool response; the request may have executed and incurred a charge. Do not repeat it automatically.",
        "INVALID_DATA_RESPONSE",
        502,
      );
    const { requestId, data } = parsed.data;
    return { ...data, ...(requestId ? { requestId } : {}), requestHistory };
  });
}

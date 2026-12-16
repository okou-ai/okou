import {
  Client,
  StreamableHTTPClientTransport,
  isInputRequiredResult,
  type Tool,
  type FetchLike,
  type JSONObject,
} from "@modelcontextprotocol/client";
import { json } from "zod";
import { toolNameSchema } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  mcpElicitationPayloadSchema,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  elicitationRequestKeySchema,
  elicitationRequestStateSchema,
} from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import type { PendingToolCall } from "./connector-tool-form.service";
import type { ToolView } from "./connector-tool-route";

type ToolServer = ToolView["policy"]["servers"][string];

function authenticatedFetch(
  { endpoint, auth }: ToolServer,
  token: string,
  signal: AbortSignal,
): FetchLike {
  let remaining = 16 * 1024 * 1024;
  return async (url: string | URL, init?: RequestInit) => {
    if (String(url) !== endpoint) {
      throw new Error("Unexpected MCP destination");
    }
    const request = new Request(url, init);
    const headers = new Headers(request.headers);
    headers.set("Authorization", auth.scheme + " " + token);
    const response = await globalThis.fetch(request, {
      headers,
      redirect: "error",
      signal: AbortSignal.any([signal, request.signal]),
    });
    if (!response.body) {
      return response;
    }
    const body = response.body.pipeThrough(
      new TransformStream<Uint8Array, Uint8Array>({
        transform(chunk, controller) {
          remaining -= chunk.byteLength;
          if (remaining < 0) {
            throw new Error("MCP response exceeds limit");
          }
          controller.enqueue(chunk);
        },
      }),
    );
    return new Response(body, {
      headers: response.headers,
      status: response.status,
    });
  };
}

export interface DiscoveredTool {
  readonly tool: Tool;
  readonly server: string;
  readonly client: Client;
}

// Only connect to the catalog endpoint. authenticatedFetch also rejects redirects.
async function connectToolServer(
  target: ToolServer,
  token: string,
  clients: Client[],
  signal: AbortSignal,
) {
  const client = new Client(
    { name: "okou", version: "1.0.0" },
    {
      capabilities: { elicitation: { form: {} } },
      inputRequired: { autoFulfill: false },
      versionNegotiation: { mode: "auto", probe: { maxRetries: 0 } },
    },
  );
  clients.push(client);
  const transport = new StreamableHTTPClientTransport(
    new URL(target.endpoint),
    {
      fetch: authenticatedFetch(target, token, signal),
      requestInit: { redirect: "error" },
      onInsufficientScope: "throw",
      maxStepUpRetries: 0,
      reconnectionOptions: {
        maxRetries: 0,
        initialReconnectionDelay: 1000,
        maxReconnectionDelay: 1000,
        reconnectionDelayGrowFactor: 1,
      },
    },
  );
  await client.connect(transport, { signal });
  return client;
}

export async function discoverConnectorTools(
  view: ToolView,
  token: string,
  clients: Client[],
  signal: AbortSignal,
) {
  const discovered: DiscoveredTool[] = [];
  for (const [server, target] of Object.entries(view.policy.servers)) {
    const names = new Set<string>();
    const client = await connectToolServer(target, token, clients, signal);
    const cursors = new Set<string>();
    let cursor: string | undefined;
    do {
      const page = await client.request(
        {
          method: "tools/list",
          params: cursor === undefined ? {} : { cursor },
        },
        { signal },
      );
      for (const tool of page.tools) {
        const name = toolNameSchema.parse(tool.name);
        if (names.has(name) || discovered.length >= 2000) {
          throw new Error("Ambiguous MCP tool inventory");
        }
        names.add(name);
        discovered.push({
          tool,
          server,
          client,
        });
      }
      cursor = page.nextCursor;
      if (cursor !== undefined) {
        if (cursors.has(cursor) || cursors.size >= 99) {
          throw new Error("Invalid MCP pagination");
        }
        cursors.add(cursor);
      }
    } while (cursor !== undefined);
  }
  return discovered;
}

export async function selectConnectorTool(
  view: ToolView,
  { server, toolName }: { server?: string; toolName: string },
  token: string,
  clients: Client[],
  signal: AbortSignal,
) {
  if (server === undefined) {
    // Verify a new personal tool or disambiguate a name across servers.
    const tools = await discoverConnectorTools(view, token, clients, signal);
    const matches = tools.filter(({ tool }) => {
      return tool.name === toolName;
    });
    return matches.length > 1 ? "ambiguous" : matches[0];
  }
  const target = view.policy.servers[server];
  if (!target) {
    return undefined;
  }
  const client = await connectToolServer(target, token, clients, signal);
  return { server, client };
}

// Filters, vacation responders and draft wrappers can cause delivery without
// a send tool. Restrict action fields, including nested rules and batches.
export function permitsToolArguments(slug: string, input: JSONObject): boolean {
  if (slug !== "gmail") {
    return true;
  }
  const todo: unknown[] = [input];
  while (todo.length) {
    const value = todo.pop();
    if (!value || typeof value !== "object") {
      continue;
    }
    for (const [key, child] of Object.entries(value)) {
      if (
        /^(?:send(?:_|now|mail|message|draft|as|$)|forward|auto_?reply|vacation|redirect|deliver)/iu.test(
          key,
        ) &&
        child
      ) {
        return false;
      }
      todo.push(child);
    }
  }
  return true;
}

interface Replay {
  key: string;
  state?: string;
  answer: McpElicitationResult;
}
export async function invokeConnectorTool(
  client: Client,
  {
    slug,
    toolName,
    arguments: input,
  }: Pick<PendingToolCall, "slug" | "toolName" | "arguments">,
  signal: AbortSignal,
  replay?: Replay,
) {
  signal.throwIfAborted();
  const params = {
    name: toolName,
    arguments: input,
    ...(replay
      ? {
          inputResponses: { [replay.key]: replay.answer },
          requestState: replay.state,
        }
      : {}),
  };
  // The SDK can negotiate required parameter headers on an explicit header
  // mismatch. An uncertain transport failure must never trigger our own replay.
  const result: unknown = await client.callTool(params, {
    signal,
    allowInputRequired: true,
  });
  if (!isInputRequiredResult(result)) {
    return { kind: "completed" as const, result: json().parse(result) };
  }
  const requests = Object.entries(result.inputRequests ?? {});
  const first = requests[0];
  if (requests.length !== 1 || !first) {
    throw new Error("Expected one MCP confirmation");
  }
  const [key, entry] = first;
  if (
    entry.method !== "elicitation/create" ||
    !("requestedSchema" in entry.params)
  ) {
    throw new Error("Unsupported MCP confirmation");
  }
  const payload = mcpElicitationPayloadSchema.parse({
    v: 1,
    source: slug,
    message: entry.params.message,
    requestedSchema: entry.params.requestedSchema,
  });
  return {
    kind: "provider" as const,
    payload,
    key: elicitationRequestKeySchema.parse(key),
    state: elicitationRequestStateSchema.optional().parse(result.requestState),
  };
}

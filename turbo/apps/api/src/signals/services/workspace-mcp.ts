import { createHash } from "node:crypto";
import { canonicalJsonString } from "../../lib/canonical-json";
import {
  Client,
  StreamableHTTPClientTransport,
  isInputRequiredResult,
  type Tool,
  type FetchLike,
  type JSONObject,
} from "@modelcontextprotocol/client";
import { AjvJsonSchemaValidator } from "@modelcontextprotocol/client/validators/ajv";
import { json, record, string, unknown } from "zod";
import { toolNameSchema } from "@okouai/connectors/connector-catalog/artifacts/v5";
import {
  mcpElicitationPayloadSchema,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  elicitationRequestKeySchema,
  elicitationRequestStateSchema,
} from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { validServiceEndpoints, type ToolView } from "./connector-tool-route";

export function digest(value: unknown) {
  // JSON objects may arrive in a different key order on the next discovery.
  return createHash("sha256").update(canonicalJsonString(value)).digest("hex");
}

function authenticatedFetch(
  endpoint: string,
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
    headers.set("Authorization", "Bearer " + token);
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
  readonly schema: string;
  readonly client: Client;
}

export async function discoverWorkspaceTools(
  slug: string,
  view: ToolView,
  token: string,
  clients: Client[],
  signal: AbortSignal,
) {
  if (!validServiceEndpoints(slug, view.policy)) {
    throw new Error("Untrusted MCP destination");
  }
  const discovered = new Map<string, DiscoveredTool>();
  for (const [server, { endpoint }] of Object.entries(view.policy.servers)) {
    const client = new Client(
      { name: "okou", version: "1.0.0" },
      {
        capabilities: { elicitation: { form: {} } },
        inputRequired: { autoFulfill: false },
        versionNegotiation: { mode: "auto", probe: { maxRetries: 0 } },
      },
    );
    clients.push(client);
    const transport = new StreamableHTTPClientTransport(new URL(endpoint), {
      fetch: authenticatedFetch(endpoint, token, signal),
      requestInit: { redirect: "error" },
      onInsufficientScope: "throw",
      maxStepUpRetries: 0,
      reconnectionOptions: {
        maxRetries: 0,
        initialReconnectionDelay: 1000,
        maxReconnectionDelay: 1000,
        reconnectionDelayGrowFactor: 1,
      },
    });
    await client.connect(transport, { signal });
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
        if (discovered.has(name) || discovered.size >= 2000) {
          throw new Error("Ambiguous MCP tool inventory");
        }
        discovered.set(name, {
          tool,
          server,
          client,
          schema: digest(tool.inputSchema),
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

// Do not let an unclassified Gmail mutation bypass draft review by asking
// for a tool grant. Existing trusted mail flows have their own authorization.
export function productAllowsTool(slug: string, name: string) {
  if (slug !== "gmail" || name === "get_send_as" || name === "list_send_as") {
    return true;
  }
  return (
    /^(?:get|list|search|read|create|update|delete|trash|untrash|modify|batch_modify|archive|mark|unmark|label|unlabel|add|remove|move|apply|download|restore)_/u.test(
      name,
    ) &&
    !/(?:send|forward|reply|dispatch|deliver|redirect|execute|batch_request)/iu.test(
      name,
    )
  );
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
export function validToolInput(tool: Tool, input: JSONObject) {
  return new AjvJsonSchemaValidator().getValidator(
    record(string(), unknown()).parse(tool.inputSchema),
  )(input).valid;
}

interface Replay {
  key: string;
  state?: string;
  answer: McpElicitationResult;
}
export async function invokeWorkspaceTool(
  { client, tool }: DiscoveredTool,
  input: JSONObject,
  signal: AbortSignal,
  replay?: Replay,
) {
  signal.throwIfAborted();
  const params = {
    name: tool.name,
    arguments: input,
    ...(replay
      ? {
          inputResponses: { [replay.key]: replay.answer },
          requestState: replay.state,
        }
      : {}),
  };
  const result: unknown = await client.callTool(params, {
    signal,
    allowInputRequired: true,
    toolDefinition: { name: tool.name, inputSchema: tool.inputSchema },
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
    source: "Google Workspace",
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

import {
  Client,
  InsufficientScopeError,
  isInputRequiredResult,
  ProtocolError,
  ProtocolErrorCode,
  SdkError,
  SdkErrorCode,
  SdkHttpError,
  StreamableHTTPClientTransport,
  type CallToolResult,
  type ClientCapabilities,
  type FetchLike,
  type InputRequiredResult,
  type JSONObject,
  type Tool,
} from "@modelcontextprotocol/client";
import { AjvJsonSchemaValidator } from "@modelcontextprotocol/client/validators/ajv";
import {
  mcpOAuthScopeListSchema,
  type McpConnector,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  MCP_ELICITATION_MAX_TITLE_LENGTH,
  mcpElicitationPayloadSchema,
  normalizeRequestedSchema,
  truncateUtf16Safe,
  type McpElicitationRequestedSchema,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";

import { reauthorizeRunMcpConnectorOAuth } from "../../lib/api/domains/connectors";
import { ApiRequestError } from "../../lib/api/core/client-factory";

declare const __CLI_VERSION__: string;

const CONNECTOR_INTENT_HEADER = "X-Okou-Connector-Intent";
const MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
const MAX_ERROR_RESPONSE_BYTES = 8 * 1024;
const MAX_DISCOVERY_BYTES = 16 * 1024 * 1024;
const MAX_DISCOVERY_PAGES = 100;
const MAX_DISCOVERY_TOOLS = 2_000;

export type McpCallFailureKind = "client" | "protocol" | "transport";

export class McpCallFailure extends Error {
  constructor(
    readonly kind: McpCallFailureKind,
    readonly code: string,
    message: string,
    readonly retryable: boolean,
  ) {
    super(message);
  }
}

class McpCommandError extends McpCallFailure {
  constructor(code: string, message: string) {
    super("client", code, message, false);
  }
}

class McpDeadlineError extends Error {}

class McpResponseLimitError extends McpCommandError {
  constructor(message: string) {
    super("response_limit", message);
  }
}

interface McpOperationResult<T> {
  readonly value: T;
  readonly cleanupWarning: boolean;
}

export interface McpPendingFormElicitation {
  readonly protocolEra: "modern" | "legacy";
  readonly requestKey: string;
  readonly requestState?: string;
  readonly title?: string;
  readonly message: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
}

export interface McpElicitationReplay {
  readonly protocolEra: "modern" | "legacy";
  readonly requestKey: string;
  readonly requestState?: string;
  readonly expectedMessage: string;
  readonly expectedSchema: McpElicitationRequestedSchema;
  readonly response: McpElicitationResult;
}

export type McpToolCallOutcome =
  | { readonly kind: "completed"; readonly result: CallToolResult }
  | {
      readonly kind: "elicitation_required";
      readonly elicitation: McpPendingFormElicitation;
    };

function extractOptionalMetaTitle(
  meta: Record<string, unknown> | undefined,
): string | undefined {
  const rawTitle = meta?.title;
  if (typeof rawTitle !== "string") {
    return undefined;
  }
  const trimmed = truncateUtf16Safe(
    rawTitle.trim(),
    MCP_ELICITATION_MAX_TITLE_LENGTH,
  ).trim();
  return trimmed.length > 0 ? trimmed : undefined;
}

function parseFormElicitationParams(
  rawMessage: unknown,
  rawRequestedSchema: unknown,
  rawTitle: string | undefined,
): {
  readonly title?: string;
  readonly message: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
} {
  const parsed = mcpElicitationPayloadSchema.safeParse({
    v: 1,
    ...(rawTitle !== undefined ? { title: rawTitle } : {}),
    message: rawMessage,
    requestedSchema: rawRequestedSchema,
  });
  if (!parsed.success) {
    throw new McpCallFailure(
      "protocol",
      "invalid_elicitation",
      "MCP server sent an unsupported or invalid form elicitation schema",
      false,
    );
  }
  const resolvedTitle = parsed.data.title ?? parsed.data.requestedSchema.title;
  return {
    ...(resolvedTitle !== undefined ? { title: resolvedTitle } : {}),
    message: parsed.data.message,
    requestedSchema: parsed.data.requestedSchema,
  };
}

function canonicalizeJsonValue(value: unknown): unknown {
  if (Array.isArray(value)) {
    return value.map((item) => {
      return canonicalizeJsonValue(item);
    });
  }
  if (typeof value === "object" && value !== null) {
    const entries = Object.entries(value as Record<string, unknown>)
      .filter(([, entryValue]) => {
        return entryValue !== undefined;
      })
      .sort(([left], [right]) => {
        return left < right ? -1 : left > right ? 1 : 0;
      });
    return Object.fromEntries(
      entries.map(([key, entryValue]) => {
        return [key, canonicalizeJsonValue(entryValue)];
      }),
    );
  }
  return value;
}

function canonicalRequestedSchemaKey(
  schema: McpElicitationRequestedSchema,
): string {
  const normalized = normalizeRequestedSchema(schema);
  return JSON.stringify(
    canonicalizeJsonValue({
      ...normalized,
      ...(normalized.required !== undefined
        ? { required: [...normalized.required].sort() }
        : {}),
    }),
  );
}

const MAX_MODERN_REQUEST_KEY_LENGTH = 128;
const MAX_MODERN_REQUEST_STATE_LENGTH = 64 * 1024;
const RESERVED_REQUEST_KEYS = new Set([
  "__proto__",
  "constructor",
  "prototype",
]);

function extractPendingModernElicitation(
  result: InputRequiredResult,
): McpPendingFormElicitation {
  const entries = Object.entries(result.inputRequests ?? {});
  if (entries.length !== 1) {
    throw new McpCallFailure(
      "protocol",
      "unsupported_input_required",
      "MCP server returned an input_required response without a single form elicitation request",
      false,
    );
  }

  const [requestKey, entry] = entries[0]!;
  if (
    requestKey.trim().length === 0 ||
    requestKey.length > MAX_MODERN_REQUEST_KEY_LENGTH ||
    RESERVED_REQUEST_KEYS.has(requestKey)
  ) {
    throw new McpCallFailure(
      "protocol",
      "invalid_elicitation",
      "MCP server returned an invalid elicitation request key",
      false,
    );
  }
  if (
    result.requestState !== undefined &&
    result.requestState.length > MAX_MODERN_REQUEST_STATE_LENGTH
  ) {
    throw new McpCallFailure(
      "protocol",
      "invalid_elicitation",
      "MCP server returned an oversized elicitation requestState",
      false,
    );
  }
  if (entry.method !== "elicitation/create") {
    throw new McpCallFailure(
      "protocol",
      "unsupported_input_required",
      `MCP server requested unsupported input method "${entry.method}"`,
      false,
    );
  }

  if ("mode" in entry.params && entry.params.mode === "url") {
    throw new McpCallFailure(
      "protocol",
      "url_elicitation_required",
      "MCP server requested URL mode elicitation, which is not supported as a form card",
      false,
    );
  }

  const params = entry.params;
  const validated = parseFormElicitationParams(
    params.message,
    "requestedSchema" in params ? params.requestedSchema : undefined,
    extractOptionalMetaTitle(result._meta),
  );
  return {
    protocolEra: "modern",
    requestKey,
    ...(result.requestState !== undefined
      ? { requestState: result.requestState }
      : {}),
    ...(validated.title !== undefined ? { title: validated.title } : {}),
    message: validated.message,
    requestedSchema: validated.requestedSchema,
  };
}

function cancelResponse(response: Response, reason: Error): void {
  if (response.body) {
    void response.body.cancel(reason).catch(() => {
      return undefined;
    });
  }
}

function contentLengthExceeds(response: Response, limit: number): boolean {
  const value = response.headers.get("content-length");
  if (value === null || !/^\d+$/.test(value)) {
    return false;
  }
  const length = Number(value);
  return Number.isSafeInteger(length) && length > limit;
}

function limitResponse(response: Response): Response {
  const limit = response.ok ? MAX_RESPONSE_BYTES : MAX_ERROR_RESPONSE_BYTES;
  if (contentLengthExceeds(response, limit)) {
    const error = new McpResponseLimitError(
      response.ok
        ? "MCP response exceeds the 16 MiB limit"
        : "MCP server error response exceeds the 8 KiB limit",
    );
    cancelResponse(response, error);
    throw error;
  }

  if (response.body === null) {
    return response;
  }

  const reader = response.body.getReader();
  let receivedBytes = 0;
  const body = new ReadableStream<Uint8Array>({
    async pull(controller) {
      const next = await reader.read();
      if (next.done) {
        controller.close();
        return;
      }

      receivedBytes += next.value.byteLength;
      if (receivedBytes > limit) {
        const error = new McpResponseLimitError(
          response.ok
            ? "MCP response exceeds the 16 MiB limit"
            : "MCP server error response exceeds the 8 KiB limit",
        );
        await reader.cancel(error).catch(() => {
          return undefined;
        });
        controller.error(error);
        return;
      }
      controller.enqueue(next.value);
    },
    async cancel(reason: unknown) {
      await reader.cancel(reason);
    },
  });

  return new Response(body, {
    headers: response.headers,
    status: response.status,
    statusText: response.statusText,
  });
}

function createMcpFetch(
  connectorId: string,
  deadlineSignal: AbortSignal,
): FetchLike {
  return async (url: string | URL, init?: RequestInit) => {
    const headers = new Headers(init?.headers);
    headers.set(CONNECTOR_INTENT_HEADER, connectorId);
    const request = new Request(url, {
      ...init,
      headers,
      redirect: "error",
    });
    const signal = AbortSignal.any([request.signal, deadlineSignal]);
    const response = await globalThis.fetch(request, { signal });
    return limitResponse(response);
  };
}

function remainingMilliseconds(deadlineAt: number): number {
  const remaining = deadlineAt - Date.now();
  if (remaining <= 0) {
    throw new McpDeadlineError("MCP command timed out");
  }
  return remaining;
}

function requestOptions(
  deadlineAt: number,
  deadlineSignal: AbortSignal,
): {
  readonly signal: AbortSignal;
  readonly timeout: number;
  readonly maxTotalTimeout: number;
} {
  const remaining = remainingMilliseconds(deadlineAt);
  return {
    signal: deadlineSignal,
    timeout: remaining,
    maxTotalTimeout: remaining,
  };
}

async function closeMcpClient(
  client: Client,
  transport: StreamableHTTPClientTransport,
): Promise<boolean> {
  let cleanupWarning = false;
  if (transport.sessionId !== undefined) {
    try {
      await transport.terminateSession();
    } catch {
      cleanupWarning = true;
    }
  }

  try {
    await client.close();
  } catch {
    cleanupWarning = true;
  }
  return cleanupWarning;
}

function parseRequiredScopes(error: InsufficientScopeError): string[] | null {
  if (!error.requiredScope) {
    return null;
  }
  const scopes = [
    ...new Set(error.requiredScope.split(/\s+/u).filter(Boolean)),
  ];
  const parsed = mcpOAuthScopeListSchema.safeParse(scopes);
  return parsed.success ? parsed.data : null;
}

async function insufficientScopeError(
  connector: McpConnector,
  error: InsufficientScopeError,
  deadlineSignal: AbortSignal,
): Promise<McpCallFailure> {
  const scopes = parseRequiredScopes(error);
  if (!scopes) {
    return new McpCallFailure(
      "transport",
      "insufficient_scope",
      "MCP server request failed",
      false,
    );
  }
  try {
    const authorization = await reauthorizeRunMcpConnectorOAuth(
      connector.target,
      scopes,
      deadlineSignal,
    );
    return new McpCallFailure(
      "transport",
      "insufficient_scope",
      [
        "This MCP connector needs additional authorization for future runs:",
        `[Authorize MCP connector](${authorization.authorizationUrl})`,
        ...(authorization.kind === "oauth"
          ? [`This link expires at ${authorization.expiresAt}.`]
          : []),
        "The failed MCP request was not retried. Start a new run after authorization.",
      ].join("\n"),
      false,
    );
  } catch (reauthorizationError) {
    if (reauthorizationError instanceof ApiRequestError) {
      return new McpCallFailure(
        "transport",
        "reauthorization_failed",
        `MCP scope reauthorization failed: ${reauthorizationError.message}. The failed MCP request was not retried.`,
        false,
      );
    }
    return new McpCallFailure(
      "transport",
      "reauthorization_failed",
      "MCP server request failed",
      false,
    );
  }
}

function protocolErrorCode(code: number): string {
  switch (code) {
    case ProtocolErrorCode.ParseError:
      return "parse_error";
    case ProtocolErrorCode.InvalidRequest:
      return "invalid_request";
    case ProtocolErrorCode.MethodNotFound:
      return "method_not_found";
    case ProtocolErrorCode.InvalidParams:
      return "invalid_params";
    case ProtocolErrorCode.InternalError:
      return "internal_error";
    case ProtocolErrorCode.ResourceNotFound:
      return "resource_not_found";
    case ProtocolErrorCode.MissingRequiredClientCapability:
      return "missing_required_client_capability";
    case ProtocolErrorCode.UnsupportedProtocolVersion:
      return "unsupported_protocol_version";
    case ProtocolErrorCode.UrlElicitationRequired:
      return "url_elicitation_required";
    default:
      return "protocol_error";
  }
}

function sdkErrorCode(code: SdkErrorCode): string {
  return code.toLowerCase();
}

async function safeMcpError(
  connector: McpConnector,
  error: unknown,
  deadlineSignal: AbortSignal,
  deadlineAt: number,
  timeoutSeconds: number,
): Promise<McpCallFailure> {
  if (
    deadlineSignal.aborted ||
    Date.now() >= deadlineAt ||
    error instanceof McpDeadlineError
  ) {
    return new McpCallFailure(
      "transport",
      "timeout",
      `MCP command timed out after ${timeoutSeconds}s`,
      false,
    );
  }
  if (error instanceof InsufficientScopeError) {
    const reauthorizationError = await insufficientScopeError(
      connector,
      error,
      deadlineSignal,
    );
    return deadlineSignal.aborted || Date.now() >= deadlineAt
      ? new McpCallFailure(
          "transport",
          "timeout",
          `MCP command timed out after ${timeoutSeconds}s`,
          false,
        )
      : reauthorizationError;
  }
  if (error instanceof McpCallFailure) {
    return error;
  }
  if (error instanceof ProtocolError) {
    return new McpCallFailure(
      "protocol",
      protocolErrorCode(error.code),
      "MCP server returned a protocol error",
      false,
    );
  }
  if (error instanceof SdkHttpError) {
    return new McpCallFailure(
      "transport",
      sdkErrorCode(error.code),
      "MCP server request failed",
      false,
    );
  }
  if (error instanceof SdkError) {
    const protocolFailure =
      error.code === SdkErrorCode.InvalidResult ||
      error.code === SdkErrorCode.UnsupportedResultType;
    return new McpCallFailure(
      protocolFailure ? "protocol" : "transport",
      sdkErrorCode(error.code),
      protocolFailure
        ? "MCP server returned an invalid response"
        : "MCP server request failed",
      false,
    );
  }
  return new McpCallFailure(
    "transport",
    "request_failed",
    "MCP server request failed",
    false,
  );
}

interface RunMcpOperationOptions {
  readonly capabilities?: ClientCapabilities;
  readonly configureClient?: (client: Client) => void;
}

async function runMcpOperation<T>(
  connector: McpConnector,
  timeoutSeconds: number,
  operation: (
    client: Client,
    deadlineAt: number,
    deadlineSignal: AbortSignal,
  ) => Promise<T>,
  options?: RunMcpOperationOptions,
): Promise<McpOperationResult<T>> {
  let endpoint: URL;
  try {
    endpoint = new URL(connector.endpoint);
  } catch {
    throw new McpCommandError(
      "invalid_endpoint",
      "MCP connector definition has an invalid endpoint",
    );
  }

  const deadlineController = new AbortController();
  const deadlineAt = Date.now() + timeoutSeconds * 1_000;
  const transport = new StreamableHTTPClientTransport(endpoint, {
    fetch: createMcpFetch(
      connector.target.kind === "builtin"
        ? connector.target.connectorSlug
        : connector.target.customConnectorId,
      deadlineController.signal,
    ),
    requestInit: { redirect: "error" },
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
    { name: "okou-cli", version: __CLI_VERSION__ },
    {
      ...(options?.capabilities !== undefined
        ? { capabilities: options.capabilities }
        : {}),
      versionNegotiation: {
        mode: "auto",
        probe: { maxRetries: 0 },
      },
      inputRequired: { autoFulfill: false },
    },
  );
  options?.configureClient?.(client);
  const timer = setTimeout(() => {
    deadlineController.abort(new McpDeadlineError("MCP command timed out"));
  }, timeoutSeconds * 1_000);

  let outcome:
    | { readonly ok: true; readonly value: T }
    | {
        readonly ok: false;
        readonly error: Error;
      };
  try {
    await client.connect(
      transport,
      requestOptions(deadlineAt, deadlineController.signal),
    );
    outcome = {
      ok: true,
      value: await operation(client, deadlineAt, deadlineController.signal),
    };
  } catch (error) {
    outcome = {
      ok: false,
      error: await safeMcpError(
        connector,
        error,
        deadlineController.signal,
        deadlineAt,
        timeoutSeconds,
      ),
    };
  }

  const cleanupWarning = await closeMcpClient(client, transport);
  clearTimeout(timer);

  if (!outcome.ok) {
    throw outcome.error;
  }
  return { value: outcome.value, cleanupWarning };
}

async function discoverMcpTools(
  client: Client,
  deadlineAt: number,
  deadlineSignal: AbortSignal,
): Promise<Tool[]> {
  const tools: Tool[] = [];
  const toolNames = new Set<string>();
  const cursors = new Set<string>();
  let cursor: string | undefined;
  let discoveryBytes = 0;

  for (let pageNumber = 1; pageNumber <= MAX_DISCOVERY_PAGES; pageNumber++) {
    const page = await client.request(
      {
        method: "tools/list",
        params: cursor === undefined ? {} : { cursor },
      },
      requestOptions(deadlineAt, deadlineSignal),
    );

    discoveryBytes += Buffer.byteLength(JSON.stringify(page), "utf8");
    if (discoveryBytes > MAX_DISCOVERY_BYTES) {
      throw new McpCommandError(
        "discovery_limit",
        "MCP tool discovery exceeds the 16 MiB aggregate limit",
      );
    }
    if (tools.length + page.tools.length > MAX_DISCOVERY_TOOLS) {
      throw new McpCommandError(
        "discovery_limit",
        "MCP tool discovery exceeds the 2,000 tool limit",
      );
    }

    for (const tool of page.tools) {
      if (toolNames.has(tool.name)) {
        throw new McpCommandError(
          "invalid_discovery",
          "MCP server returned duplicate tool names",
        );
      }
      toolNames.add(tool.name);
      tools.push(tool);
    }

    if (page.nextCursor === undefined) {
      return tools;
    }
    if (pageNumber === MAX_DISCOVERY_PAGES) {
      throw new McpCommandError(
        "discovery_limit",
        "MCP tool discovery exceeds the 100 page limit",
      );
    }
    if (cursors.has(page.nextCursor)) {
      throw new McpCommandError(
        "invalid_discovery",
        "MCP server repeated a tool page cursor",
      );
    }
    cursors.add(page.nextCursor);
    cursor = page.nextCursor;
  }

  return tools;
}

export async function listMcpTools(
  connector: McpConnector,
  timeoutSeconds: number,
): Promise<McpOperationResult<Tool[]>> {
  return runMcpOperation(
    connector,
    timeoutSeconds,
    async (client, deadlineAt, deadlineSignal) => {
      return discoverMcpTools(client, deadlineAt, deadlineSignal);
    },
  );
}

type OutputSchemaValidator = ReturnType<AjvJsonSchemaValidator["getValidator"]>;

function compileToolOutputValidator(
  tool: Tool,
): OutputSchemaValidator | undefined {
  if (tool.outputSchema === undefined) {
    return undefined;
  }
  try {
    return new AjvJsonSchemaValidator().getValidator(tool.outputSchema);
  } catch (error) {
    const message = (
      error instanceof Error ? error.message : String(error)
    ).slice(0, 200);
    throw new ProtocolError(
      ProtocolErrorCode.InvalidParams,
      `Tool '${tool.name}' has an invalid outputSchema: ${message}`,
    );
  }
}

function validateCompletedToolOutput(
  toolName: string,
  validator: OutputSchemaValidator | undefined,
  result: CallToolResult,
): void {
  if (validator === undefined || result.isError === true) {
    return;
  }
  if (result.structuredContent === undefined) {
    throw new ProtocolError(
      ProtocolErrorCode.InvalidRequest,
      `Tool ${toolName} has an output schema but did not return structured content`,
    );
  }
  const validation = validator(result.structuredContent);
  if (!validation.valid) {
    throw new ProtocolError(
      ProtocolErrorCode.InvalidParams,
      `Structured content does not match the tool's output schema: ${validation.errorMessage}`,
    );
  }
}

async function callModernMcpTool(
  args: {
    readonly client: Client;
    readonly tool: Tool;
    readonly input: JSONObject;
    readonly deadlineAt: number;
    readonly elicitationReplay?: McpElicitationReplay;
  },
  deadlineSignal: AbortSignal,
): Promise<McpToolCallOutcome> {
  const { client, tool, input, deadlineAt, elicitationReplay } = args;
  const outputValidator = compileToolOutputValidator(tool);
  const baseParams = { name: tool.name, arguments: input };
  const callParams =
    elicitationReplay?.protocolEra === "modern"
      ? Object.assign(baseParams, {
          inputResponses: {
            [elicitationReplay.requestKey]: elicitationReplay.response,
          },
          ...(elicitationReplay.requestState !== undefined
            ? { requestState: elicitationReplay.requestState }
            : {}),
        })
      : baseParams;

  const callResult = await client.callTool(callParams, {
    ...requestOptions(deadlineAt, deadlineSignal),
    allowInputRequired: true,
    // Pass inputSchema without outputSchema so callTool mirrors SEP-2243
    // Mcp-Param-* headers while deferring structuredContent validation until
    // we verify the response is a completed CallToolResult (not input_required).
    toolDefinition: { name: tool.name, inputSchema: tool.inputSchema },
  });
  const maybeInputRequired: unknown = callResult;
  if (isInputRequiredResult(maybeInputRequired)) {
    return {
      kind: "elicitation_required",
      elicitation: extractPendingModernElicitation(maybeInputRequired),
    };
  }
  validateCompletedToolOutput(tool.name, outputValidator, callResult);
  return { kind: "completed", result: callResult };
}

export async function callMcpTool(
  connector: McpConnector,
  toolName: string,
  input: JSONObject,
  timeoutSeconds: number,
  elicitationReplay?: McpElicitationReplay,
): Promise<McpOperationResult<McpToolCallOutcome>> {
  let capturedLegacyElicitation: McpPendingFormElicitation | null = null;
  let capturedLegacyError: McpCallFailure | null = null;
  let legacyReplayConsumed = false;

  return runMcpOperation(
    connector,
    timeoutSeconds,
    async (client, deadlineAt, deadlineSignal) => {
      const tools = await discoverMcpTools(client, deadlineAt, deadlineSignal);
      const tool = tools.find((candidate) => {
        return candidate.name === toolName;
      });
      if (!tool) {
        throw new McpCommandError(
          "tool_not_found",
          `MCP tool "${toolName}" was not found`,
        );
      }

      const actualEra = client.getProtocolEra();
      if (
        elicitationReplay !== undefined &&
        elicitationReplay.protocolEra !== actualEra
      ) {
        throw new McpCallFailure(
          "protocol",
          "elicitation_protocol_mismatch",
          `Pending elicitation requires MCP "${elicitationReplay.protocolEra}" protocol, but the server negotiated "${actualEra}"`,
          false,
        );
      }

      if (actualEra === "modern") {
        return callModernMcpTool(
          {
            client,
            tool,
            input,
            deadlineAt,
            elicitationReplay,
          },
          deadlineSignal,
        );
      }

      try {
        const result = await client.callTool(
          { name: tool.name, arguments: input },
          {
            ...requestOptions(deadlineAt, deadlineSignal),
            toolDefinition: tool,
          },
        );
        if (capturedLegacyError !== null) {
          throw capturedLegacyError;
        }
        if (capturedLegacyElicitation !== null) {
          return {
            kind: "elicitation_required",
            elicitation: capturedLegacyElicitation,
          };
        }
        return { kind: "completed", result };
      } catch (error) {
        if (capturedLegacyError !== null) {
          throw capturedLegacyError;
        }
        if (capturedLegacyElicitation !== null) {
          return {
            kind: "elicitation_required",
            elicitation: capturedLegacyElicitation,
          };
        }
        throw error;
      }
    },
    {
      capabilities: { elicitation: { form: {} } },
      configureClient: (client) => {
        client.setRequestHandler("elicitation/create", (request) => {
          if ("mode" in request.params && request.params.mode === "url") {
            capturedLegacyError = new McpCallFailure(
              "protocol",
              "url_elicitation_required",
              "MCP server requested URL mode elicitation, which is not supported as a form card",
              false,
            );
            throw new ProtocolError(
              ProtocolErrorCode.InvalidParams,
              "URL mode elicitation is not supported",
            );
          }

          let validated: ReturnType<typeof parseFormElicitationParams>;
          try {
            validated = parseFormElicitationParams(
              request.params.message,
              "requestedSchema" in request.params
                ? request.params.requestedSchema
                : undefined,
              undefined,
            );
          } catch (error) {
            if (error instanceof McpCallFailure) {
              capturedLegacyError = error;
            }
            return { action: "cancel" };
          }

          if (
            elicitationReplay?.protocolEra === "legacy" &&
            !legacyReplayConsumed &&
            validated.message === elicitationReplay.expectedMessage &&
            canonicalRequestedSchemaKey(validated.requestedSchema) ===
              canonicalRequestedSchemaKey(elicitationReplay.expectedSchema)
          ) {
            legacyReplayConsumed = true;
            return elicitationReplay.response;
          }

          capturedLegacyElicitation = {
            protocolEra: "legacy",
            requestKey: "elicitation",
            ...(validated.title !== undefined
              ? { title: validated.title }
              : {}),
            message: validated.message,
            requestedSchema: validated.requestedSchema,
          };
          return { action: "cancel" };
        });
      },
    },
  );
}

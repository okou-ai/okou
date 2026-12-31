import { trustedActionUrl } from "../../lib/api/domains/chat-actions";
import { isDeepStrictEqual } from "node:util";
import { streamUpload, type McpUpload } from "./file-transfer";
import { formatLinkInstruction } from "../shared/action-link-instruction";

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
import {
  elicitationRequestKeySchema,
  elicitationRequestStateSchema,
} from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";

import { reauthorizeRunMcpConnectorOAuth } from "../../lib/api/domains/connectors";
import { ApiRequestError } from "../../lib/api/core/client-factory";
import {
  recordMcpPost,
  mcpHttpMessage,
  type McpHttpContext,
} from "./http-diagnostics";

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
    readonly httpStatus?: number,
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

// Start once, before selecting the account. Time spent on permissions and
// discovery reduces the time available to dispatch the actual operation.
export function createMcpDeadline(
  timeoutSeconds: number,
  startTimer: typeof AbortSignal.timeout = AbortSignal.timeout,
) {
  const milliseconds = timeoutSeconds * 1000;
  return {
    signal: startTimer(milliseconds),
    deadline: {
      at: Date.now() + milliseconds,
      failure() {
        return new McpCallFailure(
          "transport",
          "timeout",
          `MCP command timed out after ${timeoutSeconds}s`,
          false,
        );
      },
    },
  };
}
export type McpDeadline = ReturnType<typeof createMcpDeadline>["deadline"];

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

interface McpElicitationReplay {
  readonly protocolEra: "modern" | "legacy";
  readonly requestKey: string;
  readonly requestState?: string;
  readonly expectedMessage: string;
  readonly expectedTitle: string | undefined;
  readonly expectedSchema: McpElicitationRequestedSchema;
  readonly response: McpElicitationResult;
}

export type McpToolCallOutcome =
  | { readonly kind: "completed"; readonly result: CallToolResult }
  | {
      readonly kind: "elicitation_required";
      readonly elicitation: McpPendingFormElicitation;
      readonly input: JSONObject;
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

function comparableRequestedSchema(
  schema: McpElicitationRequestedSchema,
): McpElicitationRequestedSchema {
  const normalized = normalizeRequestedSchema(schema);
  return normalized.required
    ? { ...normalized, required: [...normalized.required].sort() }
    : normalized;
}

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
  if (!elicitationRequestKeySchema.safeParse(requestKey).success) {
    throw new McpCallFailure(
      "protocol",
      "invalid_elicitation",
      "MCP server returned an invalid elicitation request key",
      false,
    );
  }
  if (
    result.requestState !== undefined &&
    !elicitationRequestStateSchema.safeParse(result.requestState).success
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

function isReplayableRequestBody(
  body: RequestInit["body"] | undefined,
): boolean {
  return (
    body === undefined ||
    body === null ||
    typeof body === "string" ||
    body instanceof ArrayBuffer ||
    ArrayBuffer.isView(body) ||
    body instanceof URLSearchParams ||
    body instanceof Blob ||
    body instanceof FormData
  );
}

function createMcpFetch(
  connectorId: string,
  deadlineSignal: AbortSignal,
  http: McpHttpContext,
  confirmationId?: string,
  file?: RunMcpOperationOptions["file"],
): FetchLike {
  return async (url: string | URL, init?: RequestInit) => {
    const headers = new Headers(init?.headers);
    headers.set(CONNECTOR_INTENT_HEADER, connectorId);
    const hasFile = file && headers.get("Mcp-Method") === "tools/call";
    if (hasFile) headers.set("X-Okou-Mcp-File", file.tool);
    const hasOneTimeConfirmation = Boolean(
      confirmationId && headers.get("Mcp-Method") === "tools/call",
    );
    if (hasOneTimeConfirmation && confirmationId) {
      headers.set("X-Okou-Mcp-Confirmation", confirmationId);
    }
    const buildRequest = () => {
      return new Request(url, {
        ...init,
        ...(hasFile
          ? streamUpload(init?.body, file.upload, headers, deadlineSignal)
          : {}),
        headers: new Headers(headers),
      });
    };
    const firstRequest = buildRequest();
    const signal = AbortSignal.any([firstRequest.signal, deadlineSignal]);
    const response = await globalThis.fetch(firstRequest, { signal });
    if (
      response.status === 401 &&
      !signal.aborted &&
      !hasOneTimeConfirmation &&
      !hasFile &&
      isReplayableRequestBody(init?.body)
    ) {
      cancelResponse(response, new Error("Retrying MCP request after 401"));
      const retryRequest = buildRequest();
      const retrySignal = AbortSignal.any([
        retryRequest.signal,
        deadlineSignal,
      ]);
      const retryResponse = await globalThis.fetch(retryRequest, {
        signal: retrySignal,
      });
      recordMcpPost(http, retryRequest, retryResponse);
      return limitResponse(retryResponse);
    }
    recordMcpPost(http, firstRequest, response);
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
        `[Authorize MCP connector](${await trustedActionUrl(authorization.authorizationUrl)})`,
        ...(authorization.kind === "oauth"
          ? [`This link expires at ${authorization.expiresAt}.`]
          : []),
        formatLinkInstruction({
          endTurn: true,
          note: "The failed MCP request was not retried. Start a new run after authorization.",
        }),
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
  http: McpHttpContext,
  deadline: McpDeadline,
  signal: AbortSignal,
): Promise<McpCallFailure> {
  if (
    signal.aborted ||
    Date.now() >= deadline.at ||
    error instanceof McpDeadlineError ||
    (error instanceof SdkError && error.code === SdkErrorCode.RequestTimeout)
  ) {
    return deadline.failure();
  }
  if (error instanceof InsufficientScopeError) {
    const reauthorizationError = await insufficientScopeError(
      connector,
      error,
      signal,
    );
    return signal.aborted || Date.now() >= deadline.at
      ? deadline.failure()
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
    // The SDK uses ClientHttpNotImplemented for any unhandled non-2xx POST.
    const code =
      error.code === SdkErrorCode.ClientHttpNotImplemented
        ? "http_" + error.status
        : sdkErrorCode(error.code);
    return new McpCallFailure(
      "transport",
      error.status === 401 ? "unauthorized" : code,
      mcpHttpMessage(error, http),
      false,
      error.status,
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
  readonly file?: { readonly tool: string; readonly upload: McpUpload };
  readonly confirmationId?: string;
  readonly capabilities?: ClientCapabilities;
}

async function runMcpOperation<T>(
  connector: McpConnector,
  deadline: McpDeadline,
  operation: (
    client: Client,
    deadlineAt: number,
    deadlineSignal: AbortSignal,
  ) => Promise<T>,
  options: RunMcpOperationOptions,
  signal: AbortSignal,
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

  const http: McpHttpContext = {};
  const transport = new StreamableHTTPClientTransport(endpoint, {
    fetch: createMcpFetch(
      connector.target.kind === "builtin"
        ? connector.target.connectorSlug
        : connector.target.customConnectorId,
      signal,
      http,
      options.confirmationId,
      options.file,
    ),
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
      ...(options.capabilities !== undefined
        ? { capabilities: options.capabilities }
        : {}),
      versionNegotiation: {
        mode: "auto",
        probe: { maxRetries: 0 },
      },
      inputRequired: { autoFulfill: false },
    },
  );

  let outcome:
    | { readonly ok: true; readonly value: T }
    | {
        readonly ok: false;
        readonly error: Error;
      };
  try {
    await client.connect(transport, requestOptions(deadline.at, signal));
    outcome = {
      ok: true,
      value: await operation(client, deadline.at, signal),
    };
  } catch (error) {
    outcome = {
      ok: false,
      error: await safeMcpError(connector, error, http, deadline, signal),
    };
  }

  const cleanupWarning = await closeMcpClient(client, transport);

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
  deadline: McpDeadline,
  signal: AbortSignal,
): Promise<McpOperationResult<Tool[]>> {
  return runMcpOperation(connector, deadline, discoverMcpTools, {}, signal);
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

interface McpToolCallArgs {
  readonly client: Client;
  readonly tool: Tool;
  readonly input: JSONObject;
  readonly deadlineAt: number;
  readonly elicitationReplay?: McpElicitationReplay;
}

async function callModernMcpTool(
  args: McpToolCallArgs,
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
      input,
    };
  }
  validateCompletedToolOutput(tool.name, outputValidator, callResult);
  return { kind: "completed", result: callResult };
}

async function callLegacyMcpTool(
  { client, tool, input, deadlineAt, elicitationReplay }: McpToolCallArgs,
  deadlineSignal: AbortSignal,
): Promise<McpToolCallOutcome> {
  let pending: McpPendingFormElicitation | undefined;
  let formError: McpCallFailure | undefined;
  let receivedPrompt = false;

  client.setRequestHandler("elicitation/create", ({ params }) => {
    if (receivedPrompt) {
      // A legacy continuation starts the original tool again. Replaying a
      // second prompt would require using an earlier one-time answer again.
      formError = new McpCallFailure(
        "protocol",
        "unsupported_input_required",
        "Cannot resume multiple form requests from the same legacy MCP tool call",
        false,
      );
      return { action: "cancel" };
    }
    receivedPrompt = true;
    if (params.mode === "url") {
      formError = new McpCallFailure(
        "protocol",
        "url_elicitation_required",
        "MCP URL mode elicitation is not supported as a form card",
        false,
      );
      return { action: "cancel" };
    }

    let prompt: ReturnType<typeof parseFormElicitationParams>;
    try {
      prompt = parseFormElicitationParams(
        params.message,
        params.requestedSchema,
        undefined,
      );
    } catch (error) {
      if (!(error instanceof McpCallFailure)) {
        throw error;
      }
      formError = error;
      return { action: "cancel" };
    }
    if (
      elicitationReplay &&
      prompt.message === elicitationReplay.expectedMessage &&
      prompt.title === elicitationReplay.expectedTitle &&
      isDeepStrictEqual(
        comparableRequestedSchema(prompt.requestedSchema),
        comparableRequestedSchema(elicitationReplay.expectedSchema),
      )
    ) {
      return elicitationReplay.response;
    }
    pending = { ...prompt, protocolEra: "legacy", requestKey: "elicitation" };
    return { action: "cancel" };
  });

  const result = await client.callTool(
    { name: tool.name, arguments: input },
    { ...requestOptions(deadlineAt, deadlineSignal), toolDefinition: tool },
  );
  // Cancelling a form does not cancel its parent tool. Respect a successful
  // completion, and propagate transport failures with an unknown outcome.
  if (result.isError) {
    if (formError) {
      throw formError;
    }
    if (pending) {
      return { kind: "elicitation_required", elicitation: pending, input };
    }
  }
  return { kind: "completed", result };
}

export type McpToolInput =
  | JSONObject
  | ((
      protocolEra: McpPendingFormElicitation["protocolEra"],
      signal: AbortSignal,
    ) => Promise<{
      readonly input: JSONObject;
      readonly replay: McpElicitationReplay;
    }>);

export async function callMcpTool(
  connector: McpConnector,
  toolName: string,
  toolInput: McpToolInput,
  deadline: McpDeadline,
  confirmationId: string | undefined,
  signal: AbortSignal,
  upload?: McpUpload,
): Promise<McpOperationResult<McpToolCallOutcome>> {
  return runMcpOperation(
    connector,
    deadline,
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
      if (!actualEra) {
        throw new McpCallFailure(
          "protocol",
          "invalid_protocol",
          "MCP protocol was not negotiated",
          false,
        );
      }
      if (upload && actualEra !== "modern") {
        throw new Error("MCP file upload requires a modern Drive endpoint");
      }
      const resolved =
        typeof toolInput === "function"
          ? await toolInput(actualEra, deadlineSignal)
          : { input: toolInput, replay: undefined };
      deadlineSignal.throwIfAborted();
      const args = {
        client,
        tool,
        input: resolved.input,
        deadlineAt,
        elicitationReplay: resolved.replay,
      };
      return actualEra === "modern"
        ? callModernMcpTool(args, deadlineSignal)
        : callLegacyMcpTool(args, deadlineSignal);
    },
    {
      capabilities: { elicitation: { form: {} } },
      confirmationId,
      file: upload ? { tool: toolName, upload } : undefined,
    },
    signal,
  );
}

import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import {
  approvalFields,
  requestChatAction,
  trustedActionUrl,
} from "../../lib/api/domains/chat-actions";
import { requestActionCommand } from "./request-action";
import { approvalOption } from "../../lib/approval";
import { driveUploadCommand } from "./drive-upload";
import { randomUUID } from "node:crypto";

import chalk from "chalk";
import {
  isGmailConnector,
  productAllowsTool,
} from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  type CallToolResult,
  type JSONObject,
} from "@modelcontextprotocol/client";
import {
  mcpConnectorsContract,
  type McpConnector,
  type ToolRequest,
  type ToolResult,
  toolRequestSchema,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { mcpElicitationConsumeSchema } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  mcpToolErrorContentSchema,
  type McpToolErrorIssue,
} from "@okouai/api-contracts/contracts/mcp-tool-errors";
import {
  MCP_ELICITATION_MAX_SOURCE_LENGTH,
  mcpElicitationActionSchema,
  normalizeRequestedSchema,
  truncateUtf16Safe,
  type McpElicitationRequestedSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  attachUpload,
  checkFileRoute,
  markUpload,
  readUpload,
  saveDownload,
  uploadSizeLimit,
  type McpUpload,
} from "./file-transfer";
import { Command, Option } from "commander";
import { apiErrorSchema } from "@okouai/api-contracts/contracts/errors";
import { uuid } from "zod";

import { createFormCommand } from "../shared/chat-form";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import { listRunMcpConnectors } from "../../lib/api/domains/connectors";
import { getOkouChatThreadId } from "../../lib/okou-env";
import {
  formatLinkInstruction,
  printLinkInstruction,
} from "../shared/action-link-instruction";
import {
  callMcpTool,
  createMcpDeadline,
  listMcpTools,
  McpCallFailure,
  type McpDeadline,
  type McpPendingFormElicitation,
  type McpToolInput,
} from "./client";
import {
  DEFAULT_TIMEOUT_SECONDS,
  parseMcpTimeoutSeconds,
  resolveMcpToolInput,
  parseJsonObjectArg,
} from "./input";
import { listConnectorTools, printCleanupWarning } from "./list-tools";
import { resolveRunMcpConnectors } from "./run-connectors";

const CHAT_THREAD_ID_SCHEMA = uuid();

interface JsonOptions {
  readonly json?: boolean;
}

interface ServerOptions extends JsonOptions {
  readonly server?: string;
}

interface CallOptions extends ServerOptions {
  approval?: ApprovalPresentation;
  readonly input?: string;
  readonly inputFile?: string;
  readonly uploadFile?: string;
  readonly outputFile?: string;
  readonly elicitationId?: string;
  readonly elicitationAction?: string;
  readonly elicitationContent?: string;
  readonly timeout: number;
}

interface McpJsonElicitationRequired {
  readonly status: "elicitation_required";
  readonly elicitationId: string;
  readonly actionUrl: string;
  readonly source: string;
  readonly title?: string;
  readonly message: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
  readonly resumeCommand: string;
  readonly nextStep: string;
}

interface McpJsonFailure {
  readonly status: "error";
  readonly error: {
    readonly kind: "client" | "tool" | "protocol" | "transport";
    readonly code: string;
    readonly message: string;
    readonly retryable: boolean;
    readonly httpStatus?: number;
    readonly issues?: readonly McpToolErrorIssue[];
  };
  readonly result?: CallToolResult;
}

function safeErrorMessage(error: unknown): string {
  return error instanceof Error ? error.message : "MCP command failed";
}

function toolFailure(result: CallToolResult): McpJsonFailure {
  const structured = mcpToolErrorContentSchema.safeParse(
    result.structuredContent,
  );
  const web = apiErrorSchema.safeParse(result.structuredContent);
  const error = structured.success
    ? structured.data.error
    : web.success
      ? { ...web.data.error, retryable: false }
      : {
          code: "tool_error",
          message: "MCP tool returned an error",
          retryable: false,
        };
  return {
    status: "error",
    error: { kind: "tool", ...error },
    result,
  };
}

function commandFailure(error: McpCallFailure): McpJsonFailure {
  return {
    status: "error",
    error: {
      kind: error.kind,
      code: error.code,
      message: error.message,
      retryable: error.retryable,
      httpStatus: error.httpStatus,
    },
  };
}

function resolveCurrentChatThreadId(): string {
  const parsed = CHAT_THREAD_ID_SCHEMA.safeParse(getOkouChatThreadId()?.trim());
  if (!parsed.success) {
    throw new McpCallFailure(
      "client",
      "chat_thread_required",
      "MCP form elicitation requires an active Okou chat thread (OKOU_CHAT_THREAD_ID).",
      false,
    );
  }
  return parsed.data.toLowerCase();
}

async function resolveCallReplayOrInput(
  connector: McpConnector,
  toolName: string,
  options: CallOptions,
  signal: AbortSignal,
): Promise<McpToolInput> {
  const hasAnyElicitationOption =
    options.elicitationId !== undefined ||
    options.elicitationAction !== undefined ||
    options.elicitationContent !== undefined;
  if (!hasAnyElicitationOption) {
    return resolveMcpToolInput(options, signal);
  }

  if (options.elicitationId === undefined) {
    throw new Error(
      "--elicitation-action and --elicitation-content require --elicitation-id",
    );
  }
  if (options.elicitationAction === undefined) {
    throw new Error("--elicitation-id requires --elicitation-action");
  }

  const parsedAction = mcpElicitationActionSchema.safeParse(
    options.elicitationAction.trim(),
  );
  if (!parsedAction.success) {
    throw new Error(
      "--elicitation-action must be one of: accept, decline, cancel",
    );
  }
  if (
    parsedAction.data !== "accept" &&
    options.elicitationContent !== undefined
  ) {
    throw new Error(
      "--elicitation-content is only allowed when --elicitation-action is accept",
    );
  }

  resolveCurrentChatThreadId();
  const requestId = CHAT_THREAD_ID_SCHEMA.parse(options.elicitationId.trim());
  const action = parsedAction.data;
  const answer = mcpElicitationConsumeSchema.shape.answer.parse(
    action === "accept"
      ? {
          action,
          content:
            options.elicitationContent !== undefined
              ? parseJsonObjectArg(
                  options.elicitationContent,
                  "--elicitation-content",
                )
              : {},
        }
      : { action },
  );
  const api = initClient(mcpConnectorsContract, await getClientConfig());
  return async (protocolEra, replaySignal) => {
    const result = await api.consumeElicitation({
      body: {
        requestId,
        binding: {
          connectionId: connector.connectionId,
          connectorTarget: connector.target,
          endpoint: connector.endpoint,
          toolName,
          protocolEra,
        },
        answer,
      },
      fetchOptions: { signal: replaySignal },
    });
    if (result.status !== 200) {
      const error = apiErrorSchema.safeParse(result.body);
      throw new McpCallFailure(
        "client",
        result.status === 404
          ? "elicitation_unavailable"
          : "elicitation_consume_failed",
        error.success
          ? error.data.error.message
          : "Unable to consume the pending MCP form",
        false,
      );
    }
    const { invocation, answer: response } = result.body;
    return {
      input: invocation.arguments,
      replay: {
        protocolEra: invocation.protocolEra,
        requestKey: invocation.requestKey,
        ...(invocation.requestState !== undefined
          ? { requestState: invocation.requestState }
          : {}),
        expectedMessage: invocation.message,
        expectedTitle: invocation.title,
        expectedSchema: invocation.requestedSchema,
        response,
      },
    };
  };
}

function shellQuoteArg(value: string): string {
  if (/^[A-Za-z0-9_.:/@-]+$/u.test(value)) {
    return value;
  }
  return `'${value.replace(/'/gu, "'\\''")}'`;
}

async function emitPendingElicitation(
  args: {
    readonly connector: McpConnector;
    readonly toolName: string;
    readonly input: JSONObject;
    readonly approval?: ApprovalPresentation;
    readonly elicitation: McpPendingFormElicitation;
    readonly jsonOutput: boolean;
  },
  signal: AbortSignal,
): Promise<void> {
  resolveCurrentChatThreadId();
  const requestId = randomUUID();
  const rawSource = args.connector.displayName.trim() || args.connector.slug;
  const source = truncateUtf16Safe(
    rawSource,
    MCP_ELICITATION_MAX_SOURCE_LENGTH,
  ).trim();
  const normalizedSchema = normalizeRequestedSchema(
    args.elicitation.requestedSchema,
  );
  const api = initClient(mcpConnectorsContract, await getClientConfig());
  const saved = await api.createElicitation({
    fetchOptions: { signal },
    body: {
      requestId,
      invocation: {
        ...args.elicitation,
        requestedSchema: normalizedSchema,
        connectionId: args.connector.connectionId,
        endpoint: args.connector.endpoint,
        connectorTarget: args.connector.target,
        toolName: args.toolName,
        arguments: args.input,
      },
    },
  });
  if (saved.status !== 201) {
    handleError(saved, "Unable to save the pending MCP form");
  }

  const actionUrl = await requestChatAction(
    {
      actionType: "mcp.elicitation",
      arguments: {
        elicitationId: requestId,
        payload: {
          v: 1,
          source,
          ...(args.elicitation.title !== undefined
            ? { title: args.elicitation.title }
            : {}),
          message: args.elicitation.message,
          requestedSchema: normalizedSchema,
        },
      },
    },
    undefined,
    args.approval,
  );

  const selector = args.connector.server
    ? " --server " + shellQuoteArg(args.connector.server)
    : "";
  const target = `${shellQuoteArg(args.connector.slug)} ${shellQuoteArg(args.toolName)}`;
  const options = `${selector} --elicitation-id ${requestId} --elicitation-action <accept|decline|cancel> [--elicitation-content '<json>']`;
  // Shell quoting alone cannot stop the CLI from interpreting a name as an option.
  const resumeCommand = args.toolName.startsWith("-")
    ? `okou mcp call${options} -- ${target}`
    : `okou mcp call ${target}${options}`;
  const nextStep = formatLinkInstruction({
    target: "actionUrl",
    endTurn: true,
    note: "When the user responds, run resumeCommand with their chosen action and content.",
  });

  if (args.jsonOutput) {
    const payload: McpJsonElicitationRequired = {
      status: "elicitation_required",
      elicitationId: requestId,
      actionUrl,
      source,
      ...(args.elicitation.title !== undefined
        ? { title: args.elicitation.title }
        : {}),
      message: args.elicitation.message,
      requestedSchema: normalizedSchema,
      resumeCommand,
      nextStep,
    };
    console.log(JSON.stringify(payload));
    return;
  }

  console.log(
    "The MCP server requested user input before completing this tool call:",
  );
  console.log("");
  console.log(actionUrl);
  printLinkInstruction({
    endTurn: true,
    note: `When the user responds, resume with: ${resumeCommand}`,
  });
}

function printToolResult(result: CallToolResult, jsonOutput: boolean) {
  if (result.isError) process.exitCode = 1;
  console.log(
    JSON.stringify(
      result.isError && jsonOutput ? toolFailure(result) : result,
      null,
      jsonOutput ? undefined : 2,
    ),
  );
}

async function runAccountTool(request: ToolRequest, signal: AbortSignal) {
  const client = initClient(mcpConnectorsContract, {
    ...(await getClientConfig()),
    validateResponse: true,
    throwOnUnknownStatus: true,
  });
  function failure() {
    if (request.toolName === "forward" && isGmailConnector(request.slug)) {
      return new McpCallFailure(
        "transport",
        "forward_unknown",
        "Forwarding outcome unknown. Check Gmail and do not retry.",
        false,
      );
    }
    if (request.action === "confirm") {
      return new McpCallFailure(
        "transport",
        "confirmation_failed",
        "Could not save the provider confirmation. Check the account before retrying.",
        false,
      );
    }
    return new McpCallFailure(
      "transport",
      "permission_check_failed",
      "Could not check MCP permissions. No tool was called.",
      false,
    );
  }
  let response;
  try {
    response = await client.tools({
      headers: {},
      body: request,
      fetchOptions: { signal },
    });
  } catch {
    throw failure();
  }
  if (response.status >= 500) throw failure();
  if (response.status !== 200) {
    const { code, message } = response.body.error;
    throw new McpCallFailure("client", code, message, false);
  }
  if (response.body.kind === "approval")
    await trustedActionUrl(response.body.actionUrl);
  return response.body;
}

function showApproval(result: ToolResult, options: CallOptions) {
  if (result.kind === "refused") {
    throw new McpCallFailure(
      "client",
      "declined",
      "The operation was declined. Do not retry.",
      false,
    );
  }
  if (result.kind !== "approval")
    throw new Error("Unexpected tool confirmation response");

  if (options.json) {
    console.log(
      JSON.stringify({
        ...result,
        status: "elicitation_required",
        elicitationId: result.requestId,
      }),
    );
    return;
  }
  console.log("Share this confirmation with the user:");
  console.log(result.actionUrl);
  printLinkInstruction({
    endTurn: true,
    note: "Wait for the user's response.",
  });
}

async function prepareAccountTool(
  routes: McpConnector[],
  toolName: string,
  options: CallOptions,
  upload: McpUpload | undefined,
  signal: AbortSignal,
): Promise<ToolResult> {
  const accountRoute = routes[0];
  if (!accountRoute) throw new Error("MCP connector is unavailable");
  const account = {
    slug: accountRoute.slug,
    connectionId: accountRoute.connectionId,
    toolName,
  };
  if (options.elicitationId !== undefined) {
    return await runAccountTool(
      toolRequestSchema.parse({
        ...account,
        action: "resume",
        requestId: options.elicitationId,
        upload: upload?.reference,
      }),
      signal,
    );
  }
  // Resolve ambiguity before reading stdin. An explicit --server already
  // narrowed the routes. Otherwise only a unique preset can select a server.
  const candidates =
    routes.length === 1
      ? routes
      : routes.filter((route) => {
          return route.toolPermissions?.presets.includes(toolName);
        });
  const selected = candidates[0];
  if (candidates.length !== 1 || !selected?.server)
    throw new Error(
      "Multiple MCP servers are available. Use --server <id> to select one.",
    );
  checkFileRoute([selected], toolName, options);
  const raw = await resolveMcpToolInput(options, signal);
  const input = upload ? attachUpload(raw, toolName, upload) : raw;
  if (isGmailConnector(account.slug) && toolName === "forward") {
    if (
      !productAllowsTool(account.slug, toolName, {
        enabled: selected.toolPermissions?.allowed.includes(toolName) === true,
        endpoint: selected.endpoint,
      })
    ) {
      throw new McpCallFailure(
        "client",
        "tool_not_found",
        "Gmail forwarding is unavailable. Do not use another delivery method.",
        false,
      );
    }
    return runAccountTool(
      toolRequestSchema.parse({
        ...account,
        presentation: options.approval,
        action: "forward",
        server: selected.server,
        arguments: input,
      }),
      signal,
    );
  }
  const request = toolRequestSchema.parse({
    ...account,
    presentation: options.approval,
    action: "call",
    server: selected.server,
    arguments: input,
  });
  if (selected.toolPermissions?.allowed.includes(toolName))
    return { kind: "ready", server: selected.server, arguments: input };
  return await runAccountTool(request, signal);
}

function showForwardResult(result: ToolResult, options: CallOptions) {
  if (result.kind === "forwarded") {
    return printToolResult(
      { content: [], structuredContent: result.message },
      Boolean(options.json),
    );
  }
  if (
    result.kind === "refused" ||
    (result.kind === "approval" && result.source === "provider")
  ) {
    return showApproval(result, options);
  }
  throw new McpCallFailure(
    "protocol",
    "invalid_forward_result",
    "Unexpected Gmail response. Check Gmail and do not retry.",
    false,
  );
}

async function callAccountTool(
  routes: McpConnector[],
  toolName: string,
  options: CallOptions,
  deadline: McpDeadline,
  signal: AbortSignal,
) {
  if (
    options.elicitationAction !== undefined ||
    options.elicitationContent !== undefined
  )
    throw new Error("Only the signed-in member can answer this confirmation");
  if (options.elicitationId && options.server !== undefined)
    throw new Error("A saved confirmation already identifies its MCP server");
  checkFileRoute(routes, toolName, options);
  const upload = await readUpload(options.uploadFile, signal);
  const { presentation } = await approvalFields(options.approval);
  const result = await prepareAccountTool(
    routes,
    toolName,
    { ...options, approval: presentation },
    upload,
    signal,
  );
  if (toolName === "forward" && routes[0] && isGmailConnector(routes[0].slug)) {
    return showForwardResult(result, options);
  }
  if (result.kind === "approval" && result.verifyToolOn) {
    const selected = routes.find((route) => {
      return route.server === result.verifyToolOn;
    });
    if (!selected) throw new Error("MCP server is unavailable");
    const listing = await listMcpTools(selected, deadline, signal);
    printCleanupWarning(listing.cleanupWarning);
    if (
      !listing.value.some(({ name }) => {
        return name === toolName;
      })
    ) {
      throw new McpCallFailure(
        "client",
        "tool_not_found",
        "The MCP server does not list this tool.",
        false,
      );
    }
  }
  if (result.kind !== "ready") return showApproval(result, options);
  const route = routes.find((item) => {
    return item.server === result.server && item.toolPermissions;
  });
  if (!route) throw new Error("Confirmed MCP server is unavailable");
  checkFileRoute([route], toolName, options);
  const wire = markUpload(result.arguments, upload);
  const { replay } = result;
  const input: McpToolInput = replay
    ? async (era) => {
        if (era !== "modern")
          throw new Error("The MCP protocol changed during confirmation");
        return {
          input: wire,
          replay: {
            protocolEra: "modern",
            requestKey: replay.key,
            requestState: replay.state,
            expectedMessage: replay.payload.message,
            expectedTitle: replay.payload.title,
            expectedSchema: replay.payload.requestedSchema,
            response: replay.answer,
          },
        };
      }
    : wire;
  const outcome = await callMcpTool(
    route,
    toolName,
    input,
    deadline,
    replay ? options.elicitationId : undefined,
    signal,
    upload,
  );
  printCleanupWarning(outcome.cleanupWarning);
  if (outcome.value.kind === "completed") {
    const completed = await saveDownload(
      options.outputFile,
      outcome.value.result,
      signal,
    );
    return printToolResult(completed, Boolean(options.json));
  }
  const { elicitation } = outcome.value;
  if (elicitation.protocolEra !== "modern")
    throw new Error("Unsupported MCP confirmation");
  const prompt = await runAccountTool(
    {
      slug: route.slug,
      connectionId: route.connectionId,
      toolName,
      presentation,
      action: "confirm",
      arguments: upload ? result.arguments : outcome.value.input,
      server: result.server,
      prompt: {
        key: elicitation.requestKey,
        state: elicitation.requestState,
        payload: {
          v: 1,
          source: route.slug,
          title: elicitation.title,
          message: elicitation.message,
          requestedSchema: normalizeRequestedSchema(
            elicitation.requestedSchema,
          ),
        },
      },
    },
    signal,
  );
  showApproval(prompt, options);
}

const listCommand = new Command()
  .name("list")
  .description("List MCP connectors available in this Run")
  .option("--json", "Print compact JSON")
  .action(
    withErrorHandler(async (options: JsonOptions) => {
      const connectors = (await listRunMcpConnectors()).map((connector) => {
        return {
          slug: connector.slug,
          target: connector.target,
          connectionId: connector.connectionId,
          displayName: connector.displayName,
          transport: connector.transport,
          server: connector.server,
          endpoint: connector.endpoint,
          runtimeAvailable: connector.runtimeAvailable,
          connectionStatus: connector.connectionStatus,
          reconnectReason: connector.reconnectReason,
          missingRequiredFields: connector.missingRequiredFields,
          configuredFieldKeys: connector.configuredFieldKeys,
        };
      });

      if (options.json) {
        console.log(JSON.stringify({ connectors }));
        return;
      }
      if (connectors.length === 0) {
        console.log(
          chalk.dim("No MCP connectors have an available account in this Run"),
        );
        return;
      }

      const slugWidth = Math.max(
        "SLUG".length,
        ...connectors.map((connector) => {
          return connector.slug.length;
        }),
      );
      const statusWidth = "DISCONNECTED".length;
      console.log(
        chalk.dim(
          [
            "SLUG".padEnd(slugWidth),
            "STATUS".padEnd(statusWidth),
            "TRANSPORT",
            "ENDPOINT",
          ].join("  "),
        ),
      );
      for (const connector of connectors) {
        const status = connector.runtimeAvailable
          ? "connected"
          : "disconnected";
        console.log(
          [
            connector.slug.padEnd(slugWidth),
            status.padEnd(statusWidth),
            connector.transport,
            connector.endpoint,
            ...(connector.server ? ["--server " + connector.server] : []),
          ].join("  "),
        );
      }
    }),
  );

const listToolsCommand = new Command()
  .name("list-tools")
  .description("List tools exposed by an authorized MCP connector")
  .argument(
    "<selector>",
    "MCP connector slug, custom UUID, or unique display name; builtin: and custom: prefixes accepted",
  )
  .option("--server <id>", "List tools on one MCP server")
  .option("--json", "Print compact JSON")
  .action(
    withErrorHandler(async (connectorSlug: string, options: ServerOptions) => {
      const routes = await resolveRunMcpConnectors(
        connectorSlug,
        options.server,
      );
      const tools = await listConnectorTools(routes);
      const slug = routes[0]?.slug;
      if (
        options.json ||
        routes.some((route) => {
          return route.toolPermissions;
        })
      ) {
        console.log(
          JSON.stringify(
            { connectorSlug: slug, tools },
            null,
            options.json ? undefined : 2,
          ),
        );
        return;
      }
      if (tools.length === 0) {
        console.log(chalk.dim(`MCP connector "${slug}" exposes no tools`));
        return;
      }
      for (const tool of tools) {
        const selector = tool.server ? " --server " + tool.server : "";
        console.log(
          chalk.cyan(`Tool: ${JSON.stringify(tool.name)}${selector}`),
        );
        if (tool.description !== undefined) {
          console.log(`  Description: ${JSON.stringify(tool.description)}`);
        }
        console.log("  Input schema:");
        const schema = JSON.stringify(tool.inputSchema, null, 2)
          .split("\n")
          .map((line) => {
            return `    ${line}`;
          })
          .join("\n");
        console.log(schema);
      }
    }),
  );

export function createMcpCallCommand(
  startTimer?: typeof AbortSignal.timeout,
): Command {
  const inputOption = new Option(
    "--input <json>",
    "Tool input as a JSON object",
  ).conflicts(["inputFile", "elicitationId"]);
  const inputFileOption = new Option(
    "--input-file <path>",
    "Read the tool input JSON object from a file",
  ).conflicts(["input", "elicitationId"]);
  const elicitationIdOption = new Option(
    "--elicitation-id <uuid>",
    "Resume a pending MCP form elicitation by its saved ID",
  ).conflicts(["input", "inputFile"]);

  return new Command()
    .name("call")
    .addOption(approvalOption("mcp.elicitation"))
    .description("Call one tool on an authorized MCP connector")
    .argument(
      "<selector>",
      "MCP connector slug, custom UUID, or unique display name; builtin: and custom: prefixes accepted",
    )
    .argument("<tool-name>", "Exact MCP tool name")
    .option("--server <id>", "Select the MCP server by its catalog ID")
    .addOption(inputOption)
    .addOption(inputFileOption)
    .option(
      "--upload-file <path>",
      `Drive create_file or upload_file_revision (up to ${uploadSizeLimit}). Supply contentMimeType and repeat the same file on resume.`,
    )
    .option(
      "--output-file <path>",
      "Save Drive download_file_content to a new file. Repeat the path on resume.",
    )
    .addOption(elicitationIdOption)
    .option(
      "--elicitation-action <action>",
      "User elicitation response action: accept, decline, or cancel",
    )
    .option(
      "--elicitation-content <json>",
      "Validated form content JSON object when --elicitation-action is accept",
    )
    .option(
      "--timeout <duration>",
      "Overall timeout from 1s to 15m",
      parseMcpTimeoutSeconds,
      DEFAULT_TIMEOUT_SECONDS,
    )
    .option("--json", "Print compact JSON")
    .action(
      withErrorHandler(
        async (
          connectorSlug: string,
          toolName: string,
          options: CallOptions,
        ) => {
          let clientFailureCode = "connector_resolution_failed";
          const { deadline, signal } = createMcpDeadline(
            options.timeout,
            startTimer,
          );
          try {
            const routes = await resolveRunMcpConnectors(
              connectorSlug,
              options.server,
              signal,
            );
            clientFailureCode = "invalid_input";
            const restricted = routes.filter((route) => {
              return route.toolPermissions;
            });
            if (
              restricted.length &&
              (restricted.length === routes.length ||
                (options.elicitationId && !options.elicitationAction))
            ) {
              await callAccountTool(
                restricted,
                toolName,
                options,
                deadline,
                signal,
              );
              return;
            }
            const connector = routes[0];
            if (!connector || routes.length !== 1)
              throw new Error(
                "Multiple MCP servers are available. Use --server <id> to select one.",
              );
            if (
              options.uploadFile !== undefined ||
              options.outputFile !== undefined
            ) {
              throw new Error(
                "File transfer requires a built-in Drive MCP account",
              );
            }
            const execution = await resolveCallReplayOrInput(
              connector,
              toolName,
              options,
              signal,
            );
            clientFailureCode = "command_failed";
            const result = await callMcpTool(
              connector,
              toolName,
              execution,
              deadline,
              undefined,
              signal,
            );
            printCleanupWarning(result.cleanupWarning);
            if (result.value.kind === "elicitation_required") {
              await emitPendingElicitation(
                {
                  connector,
                  toolName,
                  input: result.value.input,
                  elicitation: result.value.elicitation,
                  approval: options.approval,
                  jsonOutput: Boolean(options.json),
                },
                signal,
              );
              return;
            }
            printToolResult(result.value.result, Boolean(options.json));
          } catch (cause) {
            const error =
              signal.aborted && !(cause instanceof McpCallFailure)
                ? deadline.failure()
                : cause;
            if (!options.json) {
              throw error;
            }
            const failure =
              error instanceof McpCallFailure
                ? error
                : new McpCallFailure(
                    "client",
                    clientFailureCode,
                    safeErrorMessage(error),
                    false,
                  );
            console.log(JSON.stringify(commandFailure(failure)));
            process.exitCode = 1;
          }
        },
      ),
    );
}

export const mcpCommand = new Command()
  .name("mcp")
  .description("Use this Chat's current MCP connector accounts")
  .addCommand(listCommand)
  .addCommand(listToolsCommand)
  .addCommand(driveUploadCommand)
  .addCommand(createMcpCallCommand())
  .addCommand(requestActionCommand)
  .addCommand(createFormCommand("elicitation-url"))
  .addHelpText(
    "after",
    `
Examples:
  List authorized MCP connectors: okou mcp list
  List connector tools:          okou mcp list-tools _acme-mcp --json
  Select by display name:        okou mcp list-tools "Acme MCP" --json
  Call a tool:                   okou mcp call _acme-mcp search --input '{"query":"okou"}' --json
  Pipe tool input:               printf '{"query":"okou"}' | okou mcp call _acme-mcp search
  Upload a Drive file:           okou mcp call google-workspace-drive-mcp create_file --server drive --upload-file report.pdf --input '{"title":"report.pdf","contentMimeType":"application/pdf"}' --json
  Download a Drive file:         okou mcp call google-workspace-drive-mcp download_file_content --server drive --output-file report.pdf --input '{"fileId":"<id>"}' --json
  Resume an elicitation:         okou mcp call _acme-mcp search --elicitation-id <uuid> --elicitation-action accept --elicitation-content '{"choice":"ALLOW_ONCE"}' --json
  Build a form card URL:         okou mcp elicitation-url --message "Which region?" --schema '{"type":"object","properties":{"region":{"type":"string","title":"Region"}},"required":["region"]}'

Notes:
  - Select by full slug, custom UUID, builtin:<selector>, custom:<selector>, or an exact unique display name
  - Run MCP commands inside a Run with an allowed account in this Chat
  - For Drive transfer, resume with the saved --elicitation-id and the same --upload-file or --output-file. Omit --server and --input when resuming
  - Drive uploads preserve the file format by default. Set disableConversionToGoogleType to false only when conversion is requested
  - Use --server <id> from list-tools to select a server when names overlap
  - For tool names starting with a hyphen, put all options first, then -- <selector> <tool-name>
  - The CLI connects to the MCP server. Runner Firewall checks the endpoint and any tool permissions before injecting credentials
  - When Okou requests member confirmation, the signed-in user answers in Okou. Resume with --elicitation-id alone
  - Successful call JSON is the raw MCP result; failed --json calls use a stable error envelope
  - When a tool requests MCP form elicitation, okou mcp call outputs an action URL and saves server-side state for --elicitation-id replay
  - Tool errors preserve the raw MCP result and exit nonzero; Okou structured details are used when present
  - Tool calls are never automatically retried. A new call can repeat a write, so check the account if the outcome is unknown`,
  );

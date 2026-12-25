import { Command, InvalidArgumentError } from "commander";
import {
  array,
  boolean,
  enum as zEnum,
  number,
  object,
  string,
  type infer as Infer,
} from "zod";
import { withErrorHandler } from "../lib/command/with-error-handler";
import { requestLocalAgentDaemon } from "../lib/remote/daemon";

const harnessSchema = zEnum(["claude", "codex", "antigravity"]);
const sessionStatusSchema = zEnum([
  "waiting_approval",
  "running",
  "done",
  "idle",
  "error",
]);
const hookInstallStatusSchema = zEnum([
  "ready",
  "missing",
  "outdated",
  "untrusted",
  "cli_not_found",
]);
const hooksHealthSchema = object({
  claude: hookInstallStatusSchema,
  codex: hookInstallStatusSchema,
  antigravity: hookInstallStatusSchema,
});
const pendingApprovalSchema = object({
  id: string(),
  harness: harnessSchema,
  sessionId: string(),
  toolName: string(),
  command: string(),
  createdAtMs: number(),
  expiresAtMs: number(),
});
const subagentSchema = object({
  id: string(),
  name: string(),
  status: sessionStatusSchema,
  startedAtMs: number(),
});
const sessionSnapshotSchema = object({
  key: string(),
  harness: harnessSchema,
  sessionId: string(),
  cwd: string(),
  status: sessionStatusSchema,
  startedAtMs: number(),
  updatedAtMs: number(),
  activity: string(),
  canApprove: boolean(),
  subagents: array(subagentSchema),
});
const approvalResolutionSchema = object({
  approvalId: string(),
  harness: harnessSchema,
  outcome: zEnum(["allowed", "denied", "terminal", "timeout"]),
  atMs: number(),
});
const sessionsSnapshotSchema = object({
  revision: number().int().nonnegative(),
  path: string(),
  hooks: hooksHealthSchema,
  approvals: array(pendingApprovalSchema),
  sessions: array(sessionSnapshotSchema),
  lastResolution: approvalResolutionSchema.optional(),
});
const transcriptMessageSchema = object({
  role: zEnum(["user", "assistant"]),
  text: string(),
  timestamp: string().optional(),
});
const sessionMessagesSchema = object({
  session: sessionSnapshotSchema,
  transcriptAvailable: boolean(),
  truncated: boolean(),
  messages: array(transcriptMessageSchema),
});
const approvalAppliedSchema = object({
  status: string(),
});
const alreadyResolvedSchema = object({
  code: string(),
  outcome: string(),
});
const nodeErrorSchema = object({
  error: object({
    code: string(),
    message: string(),
  }),
});

type SessionsSnapshot = Infer<typeof sessionsSnapshotSchema>;
type SessionMessages = Infer<typeof sessionMessagesSchema>;

const DEFAULT_READ_LIMIT = 20;
const MAX_READ_LIMIT = 100;

function parseLimit(value: string): number {
  const parsed = Number(value);
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > MAX_READ_LIMIT) {
    throw new InvalidArgumentError(
      `--limit must be an integer between 1 and ${MAX_READ_LIMIT}`,
    );
  }
  return parsed;
}

function formatNodeError(
  status: number,
  body: unknown,
  fallback: string,
): string {
  const conflict = alreadyResolvedSchema.safeParse(body);
  if (conflict.success) {
    return `${fallback} (${conflict.data.code}: ${conflict.data.outcome})`;
  }
  const err = nodeErrorSchema.safeParse(body);
  if (err.success) {
    return err.data.error.message;
  }
  return `${fallback} (HTTP ${status})`;
}

function formatHooksSummary(hooks: SessionsSnapshot["hooks"]): string {
  return `claude=${hooks.claude}, codex=${hooks.codex}, antigravity=${hooks.antigravity}`;
}

function printSessions(connectionId: string, snapshot: SessionsSnapshot): void {
  if (snapshot.approvals.length === 0 && snapshot.sessions.length === 0) {
    console.log(`No local agent sessions found under ${snapshot.path}.`);
    console.log(`Hooks: ${formatHooksSummary(snapshot.hooks)}`);
    const statuses = [
      snapshot.hooks.claude,
      snapshot.hooks.codex,
      snapshot.hooks.antigravity,
    ];
    if (!statuses.includes("ready")) {
      console.log(
        "Run `okou-node doctor --fix` on the computer to install or repair local agent hooks.",
      );
    }
    return;
  }

  if (snapshot.approvals.length > 0) {
    console.log("Pending approvals:");
    for (const approval of snapshot.approvals) {
      const detail = approval.command || approval.toolName;
      console.log(
        `  ${approval.id}  [${approval.harness}]  ${detail}  (session: ${approval.sessionId})`,
      );
    }
    console.log(
      `Approve or deny with: okou remote local-agent approve|deny <approval-id> --connection-id ${connectionId} --reason "<purpose>"`,
    );
  }

  if (snapshot.sessions.length > 0) {
    if (snapshot.approvals.length > 0) console.log("");
    console.log("Sessions:");
    for (const session of snapshot.sessions) {
      const subagents =
        session.subagents.length > 0
          ? ` (${session.subagents.length} subagent${session.subagents.length === 1 ? "" : "s"})`
          : "";
      const activity = session.activity ? `  ${session.activity}` : "";
      console.log(
        `  ${session.key}  [${session.status}]${subagents}  ${session.cwd}${activity}`,
      );
    }
    console.log(
      `Read transcript with: okou remote local-agent read <session-key> --connection-id ${connectionId} --reason "<purpose>"`,
    );
  }
}

function printMessages(result: SessionMessages): void {
  const { session } = result;
  console.log(`${session.key} [${session.status}] ${session.cwd}`);
  if (!result.transcriptAvailable) {
    console.log("No transcript file is available for this session yet.");
    return;
  }
  if (result.messages.length === 0) {
    console.log(
      "No user or assistant messages recorded in the transcript yet.",
    );
    return;
  }
  if (result.truncated) {
    console.log(
      `(Showing latest ${result.messages.length} message${result.messages.length === 1 ? "" : "s"}; pass --limit up to ${MAX_READ_LIMIT} for more.)`,
    );
  }
  for (const msg of result.messages) {
    const stamp = msg.timestamp ? ` ${msg.timestamp}` : "";
    console.log(`\n[${msg.role}${stamp}]\n${msg.text}`);
  }
}

export interface RemoteLocalAgentDeps {
  readonly connectionIdHelp: string;
  readonly parseReason: (value: string) => string;
  readonly resolveAuthorizedControl: (
    connectionId: string,
    label: string,
  ) => Promise<{
    readonly id: string;
    readonly service: "control" | "shared-control";
  }>;
}

export function createRemoteLocalAgentCommand(
  deps: RemoteLocalAgentDeps,
): Command {
  const localAgent = new Command("local-agent").description(
    "Inspect local coding agent sessions, read transcripts, and resolve pending approvals",
  );

  localAgent
    .command("ls")
    .alias("list")
    .description(
      "List local coding agent sessions and pending approvals on a Desktop/Node connection",
    )
    .requiredOption("--connection-id <id>", deps.connectionIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      deps.parseReason,
    )
    .option(
      "--cwd <path>",
      "Filter to sessions under this remote directory (default: all directories)",
    )
    .option("--json", "Print raw JSON snapshot")
    .action(
      withErrorHandler(
        async (options: {
          readonly connectionId: string;
          readonly reason: string;
          readonly cwd?: string;
          readonly json?: boolean;
        }) => {
          const target = await deps.resolveAuthorizedControl(
            options.connectionId,
            "Remote local-agent",
          );
          const query = new URLSearchParams({ path: options.cwd ?? "/" });
          const response = await requestLocalAgentDaemon(
            target.id,
            target.service,
            {
              type: "local-agent",
              method: "GET",
              path: `/v1/local-agent/sessions?${query.toString()}`,
              reason: options.reason,
            },
          );
          if (response.status !== 200) {
            throw new Error(
              formatNodeError(
                response.status,
                response.body,
                "Cannot list local agent sessions",
              ),
            );
          }
          const snapshot = sessionsSnapshotSchema.parse(response.body);
          if (options.json) {
            console.log(JSON.stringify(snapshot));
            return;
          }
          printSessions(target.id, snapshot);
        },
      ),
    );

  localAgent
    .command("read")
    .description(
      "Read recent user and assistant messages from a local coding agent session transcript",
    )
    .argument(
      "<session>",
      "Session key (<harness>:<sessionId>) or unique session ID from `okou remote local-agent ls`",
    )
    .requiredOption("--connection-id <id>", deps.connectionIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      deps.parseReason,
    )
    .option(
      "--limit <count>",
      `Maximum recent messages to return (1–${MAX_READ_LIMIT}, default: ${DEFAULT_READ_LIMIT})`,
      parseLimit,
    )
    .option("--json", "Print raw JSON transcript payload")
    .action(
      withErrorHandler(
        async (
          session: string,
          options: {
            readonly connectionId: string;
            readonly reason: string;
            readonly limit?: number;
            readonly json?: boolean;
          },
        ) => {
          const trimmed = session.trim();
          if (!trimmed || trimmed.includes("/")) {
            throw new Error(
              "Invalid session identifier. Use a session key or ID from `okou remote local-agent ls`.",
            );
          }
          const target = await deps.resolveAuthorizedControl(
            options.connectionId,
            "Remote local-agent",
          );
          const limit = options.limit ?? DEFAULT_READ_LIMIT;
          const response = await requestLocalAgentDaemon(
            target.id,
            target.service,
            {
              type: "local-agent",
              method: "GET",
              path: `/v1/local-agent/sessions/${encodeURIComponent(trimmed)}/messages?limit=${limit}`,
              reason: options.reason,
            },
          );
          if (response.status !== 200) {
            throw new Error(
              formatNodeError(
                response.status,
                response.body,
                "Cannot read local agent transcript",
              ),
            );
          }
          const result = sessionMessagesSchema.parse(response.body);
          if (options.json) {
            console.log(JSON.stringify(result));
            return;
          }
          printMessages(result);
        },
      ),
    );

  const resolveApproval = async (
    approvalId: string,
    decision: "allow" | "deny",
    options: {
      readonly connectionId: string;
      readonly reason: string;
      readonly message?: string;
      readonly json?: boolean;
    },
  ) => {
    const trimmed = approvalId.trim();
    if (!trimmed || trimmed.includes("/")) {
      throw new Error(
        "Invalid approval ID. Use a pending approval ID from `okou remote local-agent ls`.",
      );
    }
    const target = await deps.resolveAuthorizedControl(
      options.connectionId,
      "Remote local-agent",
    );
    const trimmedMessage = options.message?.trim();
    const payload =
      decision === "deny" && trimmedMessage
        ? { decision, message: trimmedMessage }
        : { decision };
    const response = await requestLocalAgentDaemon(target.id, target.service, {
      type: "local-agent",
      method: "POST",
      path: `/v1/local-agent/approvals/${encodeURIComponent(trimmed)}`,
      body: JSON.stringify(payload),
      reason: options.reason,
    });
    if (response.status !== 200) {
      throw new Error(
        formatNodeError(
          response.status,
          response.body,
          decision === "allow"
            ? `Cannot approve ${trimmed}`
            : `Cannot deny ${trimmed}`,
        ),
      );
    }
    const applied = approvalAppliedSchema.parse(response.body);
    if (options.json) {
      console.log(
        JSON.stringify({ approvalId: trimmed, decision, ...applied }),
      );
      return;
    }
    console.log(
      decision === "allow" ? `Approved ${trimmed}` : `Denied ${trimmed}`,
    );
  };

  localAgent
    .command("approve")
    .description("Approve a pending local coding agent tool permission request")
    .argument(
      "<approval-id>",
      "Pending approval ID from `okou remote local-agent ls`",
    )
    .requiredOption("--connection-id <id>", deps.connectionIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      deps.parseReason,
    )
    .option("--json", "Print JSON result")
    .action(
      withErrorHandler(
        async (
          approvalId: string,
          options: {
            readonly connectionId: string;
            readonly reason: string;
            readonly json?: boolean;
          },
        ) => {
          await resolveApproval(approvalId, "allow", options);
        },
      ),
    );

  localAgent
    .command("deny")
    .description("Deny a pending local coding agent tool permission request")
    .argument(
      "<approval-id>",
      "Pending approval ID from `okou remote local-agent ls`",
    )
    .requiredOption("--connection-id <id>", deps.connectionIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      deps.parseReason,
    )
    .option("--message <text>", "Optional reason returned to the local agent")
    .option("--json", "Print JSON result")
    .action(
      withErrorHandler(
        async (
          approvalId: string,
          options: {
            readonly connectionId: string;
            readonly reason: string;
            readonly message?: string;
            readonly json?: boolean;
          },
        ) => {
          await resolveApproval(approvalId, "deny", options);
        },
      ),
    );

  return localAgent;
}

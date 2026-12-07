import { stripVTControlCharacters } from "node:util";
import {
  finalizeActionUrl,
  printCallbackTurnInstruction,
} from "../connector/action-url";
import { Command } from "commander";
import {
  desktopShellRequestSchema,
  desktopShellResultSchema,
  type DesktopShellRequest,
} from "@okouai/api-contracts/contracts/desktop-shell";
import {
  createDesktopShellCommand,
  requestDesktopShellAccess,
} from "../../lib/api/domains/computer-use";
import { ApiRequestError } from "../../lib/api/core/client-factory";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { addRemoteConnectionOption } from "../remote-connection-option";
import { readRemoteDevicesEnabled } from "./device-access";
import { waitForComputerUseCommand } from "./wait-for-command";

interface ShellOptions {
  connectionId?: string;
  session?: string;
  input?: string;
  key?: string;
  new?: boolean;
  cwd?: string;
  cursor?: string;
  wait?: string;
  all?: boolean;
  json?: boolean;
}

const deviceAccessHelp =
  "Find the Desktop connection with okou remote list --json and pass its --connection-id to Shell commands. Request device access if needed with okou remote request-access <device-id> --reason <purpose>.";

async function shellCapabilityError(): Promise<Error> {
  const deviceAccess = await readRemoteDevicesEnabled();
  const guidance = [
    "Enable Desktop Shell for the workspace and Shell Access in Desktop Developer Tools.",
  ];
  if (deviceAccess === true) {
    guidance.push(deviceAccessHelp);
  }
  if (deviceAccess === false) {
    guidance.push(
      "Use a Web Chat. Run okou connector permission-request computer-use --permission computer-use:write, share the authorization link, and ask the user to select an Okou Desktop host.",
    );
  }
  guidance.push(
    "Start a new run to get the computer-use:shell:write capability.",
  );
  if (deviceAccess === false) {
    guidance.push("Use okou computer-use shell request-access in the new run.");
  }
  return new Error(guidance.join("\n"));
}

async function throwShellAuthorizationGuidanceError(
  error: unknown,
): Promise<never> {
  if (
    error instanceof ApiRequestError &&
    error.status === 403 &&
    error.code === "FORBIDDEN" &&
    error.message === "Missing required capability: computer-use:shell:write"
  ) {
    throw await shellCapabilityError();
  }
  throw error;
}

function integer(value: string | undefined, label: string): number | undefined {
  if (value === undefined) return undefined;
  const parsed = Number(value);
  if (!Number.isSafeInteger(parsed) || parsed < 0)
    throw new Error(`${label} must be a non-negative integer`);
  return parsed;
}

async function run(
  kind: DesktopShellRequest["kind"],
  command: string | undefined,
  options: ShellOptions,
): Promise<void> {
  const token = decodeSandboxTokenPayload();
  if (token && !token.capabilities.includes("computer-use:shell:write")) {
    throw await shellCapabilityError();
  }
  const parsed = desktopShellRequestSchema.safeParse({
    kind,
    hostId: options.connectionId,
    command,
    sessionId: options.session,
    input: options.input,
    key: options.key,
    newSession: options.new,
    cwd: options.cwd,
    cursor: integer(options.cursor, "cursor"),
    waitMs: (integer(options.wait, "wait") ?? 10) * 1000,
    all: options.all,
    realtime: true,
  });
  if (!parsed.success)
    throw new Error(
      parsed.error.issues
        .map((issue) => {
          return issue.message;
        })
        .join("; "),
    );
  const created = await createDesktopShellCommand(parsed.data).catch(
    (cause: unknown) => {
      const mutation =
        command !== undefined ||
        options.input !== undefined ||
        options.key !== undefined;
      if (
        !mutation ||
        (cause instanceof ApiRequestError && cause.status < 500)
      ) {
        return throwShellAuthorizationGuidanceError(cause);
      }
      throw new Error(
        "Shell submission outcome is unknown; input may have been delivered. Use shell list and observe the existing session before deciding what to do. Do not replay input.",
        { cause },
      );
    },
  );
  await waitForComputerUseCommand(
    created,
    parsed.data.waitMs / 1000 + 20,
    async (operation) => {
      const { outputBase64, ...result } = desktopShellResultSchema.parse(
        operation.result,
      );
      const raw =
        outputBase64 === undefined
          ? undefined
          : Buffer.from(outputBase64, "base64").toString("utf8");
      // Escape console control bytes in JSON; preserve lossless bytes separately.
      const output =
        raw === undefined ? undefined : stripVTControlCharacters(raw);
      return JSON.stringify(
        {
          operationId: operation.id,
          hostId: operation.hostId,
          hostName: operation.hostName,
          ...result,
          ...(options.json ? { outputBase64 } : {}),
          output,
        },
        null,
        options.json ? undefined : 2,
      );
    },
    {
      progress: false,
      timeoutGuidance:
        ". Input may have been delivered; do not replay it. Observe the shell session instead.",
    },
  );
}

export function createShellCommand(
  remoteDevicesEnabled?: boolean,
  forHelp = false,
): Command {
  const target = (name: string) => {
    return addRemoteConnectionOption(
      new Command(name),
      "Desktop",
      remoteDevicesEnabled !== true,
    );
  };
  const cmd = target("cmd")
    .description(
      "Run a command, send interactive input, or observe without sending input",
    )
    .argument(
      "[command]",
      "Shell command (Enter is appended); omit to observe the existing session",
    )
    .option("--session <id>", "Exact session ID on the authorized computer")
    .option(
      "--new",
      "Create another session instead of reusing the only live one",
    )
    .option(
      "--cwd <path>",
      "Absolute Mac directory for a new session; defaults to Mac home",
    )
    .option("--input <text>", "Exact interactive input; no newline is added")
    .option("--key <key>", "Ctrl+C, Ctrl+D, Ctrl+Z, Enter, Escape, or Tab")
    .option(
      "--cursor <bytes>",
      "Resume non-consuming output from this byte cursor",
    )
    .option(
      "--wait <seconds>",
      "Bounded observation, 1–30 seconds; running commands remain alive",
      "10",
    )
    .option(
      "--json",
      "Compact JSON with lossless outputBase64 and output cursors",
    )
    .action(
      withErrorHandler(
        async (command: string | undefined, options: ShellOptions) => {
          return run("shell.cmd", command, options);
        },
      ),
    );

  const shell = new Command("shell")
    .description(
      "Interactive terminal sessions on the computer authorized for this run",
    )
    .addHelpText(
      "after",
      `
Sessions belong to this computer, account and workspace; later authorized runs can reuse them.
No session + a command creates one. One live session is reused; multiple require --session.
An observation returning running is not command completion. Never replay uncertain input.
Use the returned nextCursor to observe more output.
Sessions and background jobs stay open until shell close, shell exit, Desktop Stop, logout or Shell Access off.
Close sessions you no longer need; a computer allows 8 live sessions.
idleRemainingSeconds appears only from older Desktop builds, which close a session after that many seconds
without shell cmd interaction.
Expiry or revocation blocks new operations without closing PTYs.
${
  remoteDevicesEnabled === true
    ? "\n" + deviceAccessHelp + "\n"
    : remoteDevicesEnabled === false
      ? "\nUse request-access for one-hour approval for this chat and computer. Share the link and end this Run. Add --callback-prompt when Shell approval is the only access action in this turn. Approval then starts the next round.\n"
      : ""
}

Examples:
  okou computer-use shell cmd 'pwd'
  okou computer-use shell cmd 'cd ~/project && npm test' --session <id> --wait 10
  okou computer-use shell cmd --session <id> --cursor <nextCursor>
  okou computer-use shell cmd --session <id> --input 'yes'
  okou computer-use shell cmd --session <id> --key Enter
  okou computer-use shell cmd --session <id> --key Ctrl+C
  okou computer-use shell list
  okou computer-use shell close --all`,
    );

  if (!forHelp || remoteDevicesEnabled === false) {
    shell.addCommand(
      target("request-access")
        .description("Ask for one-hour Shell access for this chat and computer")
        .requiredOption(
          "--reason <text>",
          "Why the current task needs terminal access",
        )
        .option(
          "--callback-prompt <prompt>",
          "Continue this web chat after approval when this is the turn's only access action",
        )
        .option("--json", "Structured application and authorization state")
        .action(
          withErrorHandler(
            async (options: {
              reason: string;
              connectionId?: string;
              json?: boolean;
              callbackPrompt?: string;
            }) => {
              // Validate callback context before creating a request.
              finalizeActionUrl(
                new URL("https://app.okou.ai"),
                options.callbackPrompt,
              );
              const requested = await requestDesktopShellAccess(
                options.reason,
                options.connectionId,
              ).catch(throwShellAuthorizationGuidanceError);
              const result = {
                ...requested,
                authorizationUrl: finalizeActionUrl(
                  new URL(requested.authorizationUrl),
                  options.callbackPrompt,
                ),
              };
              if (options.json) {
                console.log(JSON.stringify(result));
                return;
              }
              if (result.status === "approved") {
                console.log(
                  `Shell access is already approved for this chat on ${result.computerName} until ${result.grantExpiresAt}. Continue using Shell without requesting another approval.`,
                );
                return;
              }
              console.log(
                `Shell access request for ${result.computerName}: ${result.status}`,
              );
              console.log(result.authorizationUrl);
              if (options.callbackPrompt !== undefined)
                printCallbackTurnInstruction();
              if (result.status !== "pending") {
                console.log(
                  "This request is closed and grants no Shell access. End this Run; request access from a new chat round if the task still needs it.",
                );
                return;
              }
              console.log(
                `The pending request expires at ${result.requestExpiresAt}. Access lasts one hour from approval.`,
              );
              console.log(
                "Share this link with the user and end the current Run. After this Run ends, approval automatically starts the next chat round. Do not wait for approval or replay input with an uncertain outcome.",
              );
            },
          ),
        ),
      { hidden: remoteDevicesEnabled !== false },
    );
  }

  return shell
    .addCommand(cmd)
    .addCommand(
      target("list")
        .description(
          "List this computer's live Okou shell sessions across runs",
        )
        .option("--json", "Compact JSON")
        .action(
          withErrorHandler(async (options: ShellOptions) => {
            return run("shell.list", undefined, options);
          }),
        ),
    )
    .addCommand(
      target("status")
        .description("Inspect a session")
        .argument("<session-id>", "Session ID")
        .option("--json", "Compact JSON")
        .action(
          withErrorHandler(async (session: string, options: ShellOptions) => {
            return run("shell.status", undefined, { ...options, session });
          }),
        ),
    )
    .addCommand(
      target("close")
        .description("Close a session or all sessions on this computer")
        .argument("[session-id]", "Session ID, or use --all")
        .option("--all", "Close all sessions for this account and workspace")
        .option("--json", "Compact JSON")
        .action(
          withErrorHandler(
            async (session: string | undefined, options: ShellOptions) => {
              return run("shell.close", undefined, { ...options, session });
            },
          ),
        ),
    );
}

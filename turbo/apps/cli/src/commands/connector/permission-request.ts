import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../lib/approval";
import { Command, Option } from "commander";
import { UNKNOWN_PERMISSION_GRANT } from "@okouai/connectors/firewall-types";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  computerUsePermissionGuidance,
  isComputerUsePermissionTarget,
} from "./computer-use-guidance";
import {
  currentPermissionCallbackThread,
  permissionActionUrl,
} from "./permission-action-url";
import {
  CALLBACK_PROMPT_MAX_LENGTH,
  resolveActionCallback,
} from "./action-url";
import {
  printCallbackTurnInstruction,
  printLinkInstruction,
} from "../shared/action-link-instruction";
import {
  addAwsDiagnosticOptions,
  validateDiagnosticUrl,
} from "./check-diagnostic";
import {
  diagnosePermissionRequest,
  printAwsPermissionDiagnosticGuidance,
} from "./permission-request-diagnostic";
import { resolvePermissionRequestBatch } from "./permission-request-batch";

interface AwsDiagnosticOptionValues {
  readonly awsService?: string;
  readonly awsAction?: string;
  readonly awsTarget?: string;
  readonly awsQueryParam?: readonly string[];
  readonly awsHeaderPresent?: readonly string[];
}

function assertAwsDiagnosticOptionsSupported(args: {
  readonly isConnector: boolean;
  readonly url: string | undefined;
  readonly options: AwsDiagnosticOptionValues;
}): void {
  const { options } = args;
  const awsSelectorsSupplied =
    options.awsService !== undefined ||
    options.awsAction !== undefined ||
    options.awsTarget !== undefined ||
    (options.awsQueryParam?.length ?? 0) > 0 ||
    (options.awsHeaderPresent?.length ?? 0) > 0;
  if (!awsSelectorsSupplied) return;
  if (args.url === undefined) {
    throw new Error("AWS diagnostic selectors can only be used with --url.");
  }
  if (!args.isConnector) {
    throw new Error(
      "AWS diagnostic selectors are only supported for connector URL permission checks.",
    );
  }
}

function permissionDescription(permission: string): string {
  return permission === UNKNOWN_PERMISSION_GRANT
    ? "unknown endpoints"
    : `the "${permission}" permission`;
}

function printSensitivePermissionGuidance(
  connectorSlug: string,
  permission: string,
): void {
  // Slack chat:write: strongly recommend bot-based messaging over user identity
  if (connectorSlug === "slack" && permission === "chat:write") {
    console.log("");
    console.log(
      "IMPORTANT: Granting chat:write allows sending messages AS THE USER's identity, not as a bot.",
    );
    console.log(
      "Use `okou slack message send --to <channel> -t <text>` to send messages as the bot instead — this is the recommended approach for most use cases.",
    );
    console.log(
      "Only allow this permission below if acting as the user is specifically required.",
    );
    console.log("");
  }

  // Gmail send permissions: strongly recommend draft-based workflow over direct send.
  if (
    connectorSlug === "gmail" &&
    (permission === "messages.send" || permission === "drafts.send")
  ) {
    console.log("");
    console.log(
      "IMPORTANT: Granting Gmail send permissions allows the agent to send emails directly as the user.",
    );
    console.log(
      "Consider keeping messages.send and drafts.send disabled and using drafts.write instead — the agent can create drafts for the user to review and send manually.",
    );
    console.log(
      "Only allow this permission below if direct sending is specifically required.",
    );
    console.log("");
  }
}

function accessGuidance(
  connectorSlug: string,
  permission?: string,
): readonly string[] | undefined {
  if (connectorSlug === "browser") {
    return [
      "Cloud browser access requires no connector grant. Read `okou browser use --help` and run `okou browser use` to open or resume the browser.",
    ];
  }
  if (isComputerUsePermissionTarget({ connectorSlug, permission })) {
    return computerUsePermissionGuidance;
  }
  return undefined;
}

async function outputPermissionRequestMessage(
  connectorSlug: string,
  label: string,
  permission: string,
  callbackPrompt: string | undefined,
  approval?: ApprovalPresentation,
): Promise<void> {
  const url = await permissionActionUrl(
    [{ connectorSlug, permission }],
    callbackPrompt,
    approval,
  );
  printSensitivePermissionGuidance(connectorSlug, permission);
  console.log(
    `You can allow ${permissionDescription(permission)} for your connector access: [Manage ${label} permissions](${url})`,
  );
  if (callbackPrompt !== undefined) {
    printCallbackTurnInstruction();
  } else {
    printLinkInstruction({ endTurn: true });
  }
}

const callbackPromptOption = new Option(
  "--callback-prompt <prompt>",
  `Required for Web Chat approval links. Write the next message in the user's voice (max ${CALLBACK_PROMPT_MAX_LENGTH} characters)`,
);
if (!currentPermissionCallbackThread()) {
  callbackPromptOption.hideHelp();
}
export const permissionRequestCommand = addAwsDiagnosticOptions(
  new Command()
    .name("permission-request")
    .description(
      "Request builtin permissions or get Browser and Computer Use guidance",
    )
    .argument(
      "[selector]",
      "Connector slug, custom UUID, unique display name, browser, or computer-use; builtin:/custom: prefixes accepted",
    )
    .addOption(
      new Option(
        "--permission <name>",
        "Required for a single connector grant",
      ),
    )
    .addOption(
      new Option(
        "--url <URL>",
        "The failed request URL reported to okou connector check",
      ),
    )
    .addOption(
      new Option("--method <METHOD>", "The failed request HTTP method").default(
        "GET",
      ),
    ),
)
  .option(
    "--batch-file <path>",
    "Request 1–20 builtin HTTP permissions from a strict JSON array",
  )
  .addOption(callbackPromptOption)
  .addOption(approvalOption("connector.permission"))
  .addHelpText(
    "after",
    `
Request only the concrete builtin permission diagnosed by connector check.
Inspect okou whoami --permissions first; already-allowed permissions need no approval.
Supply a selector, --permission, the failed --url and --method, plus observed AWS
selectors when applicable. Provider OAuth scope names are not Okou permissions.
Custom HTTP permissions use Connectors settings; MCP has connector-level access.
An unknown-endpoint has no named permission match. An unknown-policy supplies its
fallback. Neither label alone means access was denied. Follow policy.outcome:
allow needs no additional permission approval; unavailable means permission status could not be determined.
For custom unknown endpoints, only deny/ask outcomes need an administrator to review the connector definition.

For several diagnosed operations use --batch-file <path>. The JSON array contains
{ connector, permission, url, method } and optional AWS diagnostic selectors.
The CLI rechecks every item, skips already allowed grants and returns one batch link.
The user chooses the grant duration on the confirmation page.

After approval, Web Chat posts --callback-prompt as the next user message.
Write one short line in the user's language and voice asking to resume the task.
Avoid assistant status updates, internal instructions and secrets.
Example: --callback-prompt "Please run the three tests and summarize the results."

Use one approval link per turn. Batch related permissions with --batch-file
or request separate actions in successive turns.
Return the URL verbatim with all query parameters and end the turn.
Accounts and authorization resolve from your workspace execution context.
Switching accounts never resets permissions.

The browser and computer-use selectors print access instructions without --permission.
To open the cloud browser, run okou browser use.
Browser input requests and Computer Use access have separate approval flows.
`,
  )
  .action(
    withErrorHandler(
      async (
        selector: string | undefined,
        opts: {
          permission?: string;
          batchFile?: string;
          url?: string;
          method: string;
          awsService?: string;
          awsAction?: string;
          awsTarget?: string;
          awsQueryParam?: string[];
          awsHeaderPresent?: string[];
          approval?: ApprovalPresentation;
          callbackPrompt?: string;
        },
        command: Command,
      ) => {
        if (opts.batchFile !== undefined) {
          const singleOnlyOptions = [
            "permission",
            "url",
            "method",
            "awsService",
            "awsAction",
            "awsTarget",
            "awsQueryParam",
            "awsHeaderPresent",
          ];
          if (
            selector !== undefined ||
            singleOnlyOptions.some((name) => {
              return command.getOptionValueSource(name) === "cli";
            })
          ) {
            throw new Error(
              "--batch-file cannot be combined with a selector or single-request diagnostic options (including --method).",
            );
          }
          const batch = await resolvePermissionRequestBatch({
            batchFile: opts.batchFile,
            callbackPrompt: opts.callbackPrompt,
            approval: opts.approval,
          });
          for (const summary of batch.summaries) console.log(summary);
          if (batch.hasAws) printAwsPermissionDiagnosticGuidance();
          if (
            batch.summaries.some((summary) => {
              return summary.endsWith("skipped");
            })
          ) {
            console.log(
              "Already-allowed permissions need no Okou approval; provider authorization failures require provider-side diagnosis.",
            );
          }
          if (batch.url === undefined) {
            console.log(
              "All requested permissions are already allowed. No approval is needed.",
            );
            return;
          }
          for (const item of batch.items)
            printSensitivePermissionGuidance(
              item.connectorSlug,
              item.permission,
            );
          console.log(
            `Request approval for ${batch.items.length} permission(s). The user chooses the duration on the confirmation page:`,
          );
          console.log(batch.url);
          if (opts.callbackPrompt !== undefined) {
            printCallbackTurnInstruction();
          } else {
            printLinkInstruction({ endTurn: true });
          }
          return;
        }
        if (selector === undefined) {
          throw new Error("Supply a selector or use --batch-file <path>.");
        }
        if (opts.url !== undefined) {
          validateDiagnosticUrl(opts.url);
        }
        const guidance = accessGuidance(selector, opts.permission);
        assertAwsDiagnosticOptionsSupported({
          isConnector: guidance === undefined,
          url: opts.url,
          options: opts,
        });
        if (guidance !== undefined) {
          if (opts.callbackPrompt !== undefined) {
            resolveActionCallback(
              opts.callbackPrompt,
              currentPermissionCallbackThread,
            );
          }
          for (const line of guidance) console.log(line);
          return;
        }
        if (opts.permission === undefined) {
          throw new Error("Supply --permission for a single connector grant.");
        }

        const result = await diagnosePermissionRequest(
          selector,
          opts.permission,
          opts,
        );
        if (result.policy.outcome === "allow") {
          throw new Error(
            `${permissionDescription(opts.permission)} is already allowed by Okou for ${result.request.method} ${result.request.url}. Provider authorization failures cannot be fixed with an Okou permission request.`,
          );
        }
        if (result.request.aws !== undefined)
          printAwsPermissionDiagnosticGuidance();

        await outputPermissionRequestMessage(
          result.connectorSlug,
          result.label,
          opts.permission,
          opts.callbackPrompt,
          opts.approval,
        );
      },
    ),
  );

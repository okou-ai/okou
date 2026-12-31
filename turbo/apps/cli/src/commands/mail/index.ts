import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../lib/approval";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { Command } from "commander";

import { workspaceMcpOnly } from "../../lib/okou-env";
import { batchSendCommand } from "./batch-send";
import { connectCommand } from "./connect";
import { linkCommand } from "./link";
import { listCommand } from "./list";
import { MAIL_REVIEW_URL_HELP } from "./shared";

export const mailCommand = new Command()
  .name("mail")
  .description("Review linked email drafts")
  .addHelpText("after", () => {
    const accounts = workspaceMcpOnly()
      ? "Check okou mcp list --json for Gmail and okou mail list for Outlook. Keep the connectionId used for create_draft. For one draft, run okou mail link <draft-id> --connection-id <connectionId>."
      : "Check okou mail list if unclear.";
    return `
Web chat delivery:
  - ${workspaceMcpOnly() ? "For an explicitly requested Gmail forward, use only the official MCP forward tool with the exact messageId and recipients. Gmail includes original attachments. Return Google's confirmation link only if requested and stop on refusal, expiry or uncertainty. All new messages and replies stay draft-only for user review." : "Web email is draft-only. The user sends after review. Never call provider send endpoints."}
  - Use the sender requested or selected in the thread. ${accounts} If Gmail and Outlook are both available and the sender is ambiguous, ask which to use.
  - Before creating or revising a draft, read okou mail link --help. For multiple drafts, read okou mail batch-send --help and prepare all drafts together.
  - For each review, run okou mail link for one draft or okou mail batch-send for multiple drafts. Keep the same draft IDs for revisions.
  - ${MAIL_REVIEW_URL_HELP}`;
  })
  .addCommand(
    new Command("request-attachments")
      .addOption(approvalOption("gmail.attachment"))
      .description(
        "Request one-time access to specific files from one Gmail message",
      )
      .requiredOption("--connection-id <uuid>")
      .requiredOption("--message-id <id>")
      .requiredOption("--from <address>")
      .requiredOption("--file <names...>")
      .option("--json")
      .action(
        async (options: {
          approval?: ApprovalPresentation;
          connectionId: string;
          messageId: string;
          from: string;
          file: string[];
          json?: boolean;
        }) => {
          const url = await requestChatAction(
            {
              actionType: "gmail.attachment",
              arguments: {
                connectionId: options.connectionId,
                messageId: options.messageId,
                sender: options.from,
                filenames: options.file,
              },
            },
            undefined,
            options.approval,
          );
          if (!options.json)
            console.log(
              "The attachment review opens from the exact URL on its own line in this reply.",
            );
          console.log(options.json ? JSON.stringify({ url }) : url);
        },
      ),
  )
  .addCommand(listCommand)
  .addCommand(connectCommand)
  .addCommand(linkCommand)
  .addCommand(batchSendCommand);

import { Command } from "commander";
import {
  chatActionSchema,
  type ApprovalPresentation,
} from "@okouai/api-contracts/contracts/chat-actions";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { resolveActionCallback } from "../connector/action-url";
import { approvalOption } from "../../lib/approval";

export const driveUploadCommand = new Command("request-drive-upload")
  .description(
    "Ask the signed-in member to save uploaded originals to one Drive folder",
  )
  .addOption(approvalOption("drive.upload"))
  .requiredOption(
    "--connection-id <uuid>",
    "Selected google-workspace-drive-mcp connection",
  )
  .requiredOption("--folder-id <id>", "Exact existing destination folder ID")
  .requiredOption(
    "--file-id <ids...>",
    "Okou file IDs from this user's completed uploads",
  )
  .option(
    "--callback-prompt <text>",
    "Only for remaining work after all files arrive. Do not repeat the upload.",
  )
  .option("--json")
  .addHelpText(
    "after",
    `
In Web Chat, check the destination and collect all files before any Drive writes.
For local files, stage private originals with okou web upload-file -f <path> --visibility only-me --json.
Return the action URL unchanged and stop. Only the member can start the upload.
Never request a second copy after a refusal or an uncertain upload.`,
  )
  .action(
    async (options: {
      connectionId: string;
      folderId: string;
      fileId: string[];
      approval?: ApprovalPresentation;
      callbackPrompt?: string;
      json?: boolean;
    }) => {
      const action = chatActionSchema.parse({
        actionType: "drive.upload",
        arguments: {
          connectionId: options.connectionId,
          folderId: options.folderId,
          fileIds: options.fileId,
        },
      });
      const callback =
        options.callbackPrompt === undefined
          ? undefined
          : resolveActionCallback(options.callbackPrompt);
      const url = await requestChatAction(
        action,
        callback?.prompt,
        options.approval,
      );
      console.log(options.json ? JSON.stringify({ url }) : url);
    },
  );

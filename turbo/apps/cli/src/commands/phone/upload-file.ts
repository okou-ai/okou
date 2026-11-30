import { readFileSync, statSync } from "fs";
import { basename, extname } from "path";
import { resolveAudioUploadContentType } from "@okouai/core/upload-content-type";
import { Command, InvalidArgumentError } from "commander";
import {
  completePhoneFileUpload,
  PhoneUploadDeliveryError,
  initPhoneFileUpload,
} from "../../lib/api/domains/integrations-phone";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  JSON_OPTION_DESCRIPTION,
  JSON_OPTION_FLAGS,
  printMessageOutput,
} from "../../lib/command/message-output";
import { phoneFileGroupId, phoneFileToOption } from "./target";

const MIME_BY_EXTENSION: Record<string, string> = {
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".gif": "image/gif",
  ".webp": "image/webp",
  ".svg": "image/svg+xml",
  ".mp4": "video/mp4",
  ".webm": "video/webm",
  ".mov": "video/quicktime",
  ".pdf": "application/pdf",
  ".txt": "text/plain",
  ".csv": "text/csv",
  ".md": "text/markdown",
  ".json": "application/json",
};

function inferContentType(localPath: string): string {
  const ext = extname(localPath).toLowerCase();
  return MIME_BY_EXTENSION[ext] ?? "application/octet-stream";
}

export const uploadFileCommand = new Command()
  .name("upload-file")
  .description("Send a local file to your connected phone or an iMessage group")
  .requiredOption(
    "-f, --file <path>",
    "One local file to upload",
    (path: string, previous: string | undefined) => {
      if (previous !== undefined) {
        throw new InvalidArgumentError(
          "Upload one file at a time. An iMessage voice memo must be sent on its own.",
        );
      }
      return path;
    },
  )
  .addOption(phoneFileToOption())
  .option(
    "--as <agent-id>",
    "Phone agent ID to send as (inferred when omitted)",
  )
  .option("-t, --text <text>", "Caption to accompany the file")
  .option("--content-type <mime>", "Override inferred content type")
  .option(JSON_OPTION_FLAGS, JSON_OPTION_DESCRIPTION)
  .addHelpText(
    "after",
    `
Examples:
  Upload a file:    okou phone upload-file -f /tmp/report.pdf
  With a caption:   okou phone upload-file -f /tmp/photo.jpg -t "Here it is"
  Voice memo:       okou phone upload-file -f /tmp/recording.m4a -t "Meeting notes"
  To a group:       okou phone upload-file --to grp_abc123 -f /tmp/photo.jpg

Notes:
  - iMessage sends audio as a voice memo. A voice memo cannot include text or other attachments.
  - On iMessage, -t sends your caption as a separate message after the voice memo is accepted. Without -t, only the audio is sent.
  - Check the per-message receipts before retrying. Never resend audio that was already accepted.
  - --as selects the official bot or an agent already used in your linked conversation
  - Group uploads require a connected phone that is currently in the group and visible group history

Output:
  Lists accepted message IDs in send order: file first, then any separate caption.
  A partial send exits with an error and includes the IDs already accepted.
  With --json, prints one JSON object:
    {"integration":"phone","chatId":"+15551234567","messages":[{"id":"msg_123","url":null}],"file":{"name":"report.pdf","contentType":"application/pdf","size":12345,"url":"https://..."}}`,
  )
  .action(
    withErrorHandler(
      async (options: {
        file: string;
        to: string;
        as?: string;
        text?: string;
        contentType?: string;
        json?: boolean;
      }) => {
        const groupId = phoneFileGroupId(options.to);
        let fileSize: number;
        try {
          const stat = statSync(options.file);
          if (!stat.isFile()) {
            throw new Error(`Not a regular file: ${options.file}`);
          }
          fileSize = stat.size;
        } catch (error) {
          if (error instanceof Error && error.message.startsWith("Not ")) {
            throw error;
          }
          throw new Error(`File not found: ${options.file}`);
        }

        if (fileSize === 0) {
          throw new Error("File is empty");
        }

        const filename = basename(options.file);
        const contentType = resolveAudioUploadContentType(
          filename,
          options.contentType ?? inferContentType(options.file),
        );

        const prepared = await initPhoneFileUpload({
          filename,
          contentType,
          length: fileSize,
        });

        const fileContent = readFileSync(options.file);
        const uploadResponse = await fetch(prepared.uploadUrl, {
          method: "PUT",
          headers: {
            "Content-Type": prepared.contentType,
            ...prepared.uploadHeaders,
          },
          body: new Uint8Array(fileContent),
        });

        if (!uploadResponse.ok) {
          throw new Error(
            `File upload failed: ${uploadResponse.status} ${uploadResponse.statusText}`,
          );
        }

        const result = await completePhoneFileUpload({
          uploadId: prepared.uploadId,
          groupId,
          agentphoneAgentId: options.as,
          contentType: prepared.contentType,
          caption: options.text,
        });

        printMessageOutput(
          {
            integration: "phone",
            chatId: result.toNumber,
            messages: [
              { id: result.messageId, url: null },
              ...(result.captionMessageId
                ? [{ id: result.captionMessageId, url: null }]
                : []),
            ],
            file: {
              name: result.filename,
              contentType: result.mimetype,
              size: result.size,
              url: result.url,
            },
          },
          options,
        );
      },
      (error, options) => {
        if (!(error instanceof PhoneUploadDeliveryError) || !options.json) {
          return false;
        }
        console.log(
          JSON.stringify({
            integration: "phone",
            messages: (error.result.acceptedMessages ?? []).map(({ id }) => {
              return {
                id,
                url: null,
              };
            }),
            delivery: error.result.delivery,
            error: { ...error.result.error, status: error.status },
          }),
        );
        return true;
      },
    ),
  );

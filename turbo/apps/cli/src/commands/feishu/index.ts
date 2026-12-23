import {
  FEISHU_PLATFORMS,
  type FeishuPlatform,
} from "@okouai/core/feishu-platform";
import { Command } from "commander";

import { createFeishuDownloadCommand } from "./download-file";
import { createFeishuMessageCommand } from "./message";
import { createFeishuUploadCommand } from "./upload-file";

export function createFeishuCommand(platform: FeishuPlatform) {
  const command = new Command()
    .name(platform)
    .description(
      `Send messages and transfer files through ${FEISHU_PLATFORMS[platform].name}`,
    )
    .addCommand(createFeishuMessageCommand(platform))
    .addCommand(createFeishuDownloadCommand(platform))
    .addCommand(createFeishuUploadCommand(platform))
    .addHelpText(
      "after",
      `
Notes:
  - For chats, DMs and replies see okou ${platform} message send --help. For files see okou ${platform} upload-file --help.

Examples:
  Send to a chat:       okou ${platform} message send --to <chat-id> -t "Hello!"
  Send a DM:            okou ${platform} message send --to <open-id> -t "Hello!"
  Reply in a thread:    okou ${platform} message send --reply-to <message-id> --reply-mode thread -t "Reply"
  Upload a file:        okou ${platform} upload-file -f /tmp/report.pdf --to <chat-id>
  Download a file:      okou ${platform} download-file <message-id> <file-key> --type file`,
    );
  return command;
}

export const feishuCommand = createFeishuCommand("feishu");

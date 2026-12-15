import { Command } from "commander";
import { discordChannelCommand } from "./channel";
import { discordMessageCommand } from "./message";
import { uploadFileCommand } from "./upload-file";
import { downloadFileCommand } from "./download-file";
import { connectCommand } from "./connect";
import { installLinkCommand } from "./install-link";

export const discordCommand = new Command()
  .name("discord")
  .description(
    "Connect Discord, read conversations, and transfer messages or files",
  )
  .addCommand(connectCommand)
  .addCommand(installLinkCommand)
  .addCommand(discordChannelCommand)
  .addCommand(discordMessageCommand)
  .addCommand(uploadFileCommand)
  .addCommand(downloadFileCommand)
  .addHelpText(
    "after",
    `
Examples:
  Connect account:  okou discord connect
  Connect in server: okou discord connect --guild-id <id>
  Add a new server: okou discord install-link --invite "https://discord.gg/example" --json
  List channels:    okou discord channel list --json
  Read history:     okou discord message history --channel-id <id> --json
  Read a thread:    okou discord message replies --channel-id <parent-channel-id> --message-id <root-message-id> --json
  Send a message:   okou discord message send --to <id> --text "Hello!"
  Upload a file:    okou discord upload-file --file report.pdf --to <id>
  Download a file:  okou discord download-file <attachment-id> --channel <id> --message <id> --out report.pdf

Notes:
  - For shared channels see okou discord channel list --help and okou discord message history --help. A reply reference alone does not identify a native thread. For delivery see okou discord message send --help or okou discord upload-file --help.
  - Use okou discord connect to open App Works, sign in, and start official Discord consent in your browser.
  - Read, send, and file commands require a verified binding resolved from the current organization. Their optional --guild-id selects a server where you and the bot have access.
  - Attachment URLs are not returned; use download-file with the attachment ID.
  - All Discord IDs are decimal strings. Copy IDs from Discord with Developer Mode enabled.`,
  );

import { Command } from "commander";
import { createPhoneMessageCommand } from "../phone/message";
import { imessageGroupCommand } from "./group";
import { createPhoneReactionCommand } from "../phone/reaction";

const imessageMessageCommand = new Command()
  .name("message")
  .description("Send and react to iMessages")
  .addCommand(createPhoneMessageCommand("imessage"))
  .addCommand(createPhoneReactionCommand("imessage"));

export const imessageCommand = new Command()
  .name("imessage")
  .description(
    "Discover shared groups, send messages, add reactions, and read history",
  )
  .addCommand(imessageMessageCommand)
  .addCommand(imessageGroupCommand)
  .addHelpText(
    "after",
    `\nNotes:
  - Discover known shared groups with okou imessage group list --help. For archived messages see okou imessage group history --help. Follow cursors even on empty pages.
  - For delivery see okou imessage message send --help. Use the discovered groupId (grp_...), never conversationId. A send receipt does not establish delivery or read status.`,
  );

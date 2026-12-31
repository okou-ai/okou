import { workflowTerms } from "../../lib/workflow-terms";
import { Command } from "commander";

import { createFormCommand } from "../shared/chat-form";
import { createOptionsCommand } from "../shared/chat-options";
import { archiveCommand, unarchiveCommand } from "./archive";
import { cancelCommand } from "./cancel";
import { createCommand } from "./create";
import { getCommand } from "./get";
import { moveCommand } from "./move";
import { listCommand } from "./list";
import { messagesCommand } from "./messages";
import { modelCommand } from "./model";
import { renameCommand } from "./rename";
import { sharedCommand } from "./read-shared";
import { sendCommand } from "./send";

export const chatCommand = new Command()
  .name("chat")
  .description("Manage web chat threads")
  .addCommand(createCommand)
  .addCommand(sendCommand)
  .addCommand(createFormCommand("form"))
  .addCommand(createOptionsCommand())
  .addCommand(cancelCommand)
  .addCommand(getCommand)
  .addCommand(messagesCommand)
  .addCommand(sharedCommand)
  .addCommand(listCommand)
  .addCommand(moveCommand)
  .addCommand(modelCommand)
  .addCommand(renameCommand)
  .addCommand(archiveCommand)
  .addCommand(unarchiveCommand)
  .addHelpText(
    "after",
    `
Examples:
  Create a chat:     okou chat create "Launch plan"
  Send a message:    okou chat send --text "Continue"
  Cancel a run:      okou chat cancel --thread-id <thread-id> --run-id <run-id>
  List your chats:  okou chat list
  Show this chat:    okou chat get
  Show another:      okou chat get --thread-id <thread-id>
  Sync messages:     okou chat messages --thread-id <thread-id> --output-dir /tmp/okou-chat-history
  Read shared chat:  okou chat shared <share-url-or-id>
  Switch model:      okou chat model claude-sonnet-5
  Switch another:    okou chat model --thread <thread-id> claude-sonnet-5
  Rename this chat:  okou chat rename "Launch plan"
  Rename another:    okou chat rename --thread <thread-id> "Launch plan"
  Archive this chat: okou chat archive
  Unarchive a chat:  okou chat unarchive --thread-id <thread-id>
  List archived:     okou chat list --archived

Run lifecycle:
  create makes an empty thread; it does not start a run or copy conversation history.
  Send a self-contained first message. send starts or queues a target run and
  returns without waiting; the target run's lifetime is independent.
  messages is a point-in-time read, not a completion subscription. For
  event-driven completion, use a chat-run-finished ${workflowTerms.automation} rather
  than polling.`,
  );

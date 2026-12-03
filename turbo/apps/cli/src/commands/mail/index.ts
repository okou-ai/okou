import { Command } from "commander";

import { batchSendCommand } from "./batch-send";
import { connectCommand } from "./connect";
import { linkCommand } from "./link";
import { listCommand } from "./list";

export const mailCommand = new Command()
  .name("mail")
  .description("Review linked email drafts")
  .addCommand(listCommand)
  .addCommand(connectCommand)
  .addCommand(linkCommand)
  .addCommand(batchSendCommand, { hidden: true });

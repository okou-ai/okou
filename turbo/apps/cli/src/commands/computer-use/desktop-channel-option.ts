import { type Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";

const channelIdSchema = uuid();

export function addDesktopChannelOption(command: Command): Command {
  return command.option(
    "--channel-id <id>",
    "Desktop channel ID from okou remote list --json",
    (value: string) => {
      if (!channelIdSchema.safeParse(value).success) {
        throw new InvalidArgumentError("Expected a Desktop channel UUID");
      }
      return value;
    },
  );
}

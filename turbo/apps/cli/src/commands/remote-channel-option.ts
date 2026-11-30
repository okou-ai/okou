import { type Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";

const channelIdSchema = uuid();

export function addRemoteChannelOption(
  command: Command,
  channel: "Desktop" | "iOS",
): Command {
  return command.option(
    "--channel-id <id>",
    `${channel} channel ID from okou remote list --json`,
    (value: string) => {
      if (!channelIdSchema.safeParse(value).success) {
        throw new InvalidArgumentError(
          `Expected a UUID for the ${channel} channel`,
        );
      }
      return value;
    },
  );
}

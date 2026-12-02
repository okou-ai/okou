import { type Command, InvalidArgumentError, Option } from "commander";
import { uuid } from "zod";

const connectionIdSchema = uuid();

export function addRemoteConnectionOption(
  command: Command,
  kind: "Desktop" | "iOS",
  hidden = false,
): Command {
  const option = new Option(
    "--connection-id <id>",
    kind === "Desktop"
      ? "Desktop connection ID"
      : "iOS connection ID from okou remote list --json",
  ).argParser((value: string) => {
    if (!connectionIdSchema.safeParse(value).success) {
      throw new InvalidArgumentError(
        `Expected a UUID for the ${kind} connection`,
      );
    }
    return value;
  });
  // Commander accepts a second long flag as the short alias. Keep existing
  // commands working while advertising only the canonical flag in help.
  option.short = "--channel-id";
  return command.addOption(option.hideHelp(hidden));
}

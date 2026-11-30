import { type Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";

const connectionIdSchema = uuid();

export function addRemoteConnectionOption(
  command: Command,
  kind: "Desktop" | "iOS",
): Command {
  return command.option(
    "--connection-id <id>",
    `${kind} connection ID from okou remote list --json`,
    (value: string) => {
      if (!connectionIdSchema.safeParse(value).success) {
        throw new InvalidArgumentError(
          `Expected a UUID for the ${kind} connection`,
        );
      }
      return value;
    },
  );
}

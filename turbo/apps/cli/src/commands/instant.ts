import { Command } from "commander";
import { chatThreadInstantContract } from "@okouai/api-contracts/contracts/chat-threads";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { getClientConfig, handleError } from "../lib/api/core/client-factory";
import { withErrorHandler } from "../lib/command/with-error-handler";

export function createInstantCommand(action: "wait" | "finish") {
  return new Command(action)
    .description(
      action === "wait"
        ? "Wait for the current Instant answer and read it"
        : "Accept the complete Instant answer and end this Run",
    )
    .action(
      withErrorHandler(async () => {
        const client = initClient(
          chatThreadInstantContract,
          await getClientConfig(),
        );
        const response = await client.resolve({
          headers: {},
          body: { action },
        });
        if (response.status !== 200)
          handleError(
            response,
            "Instant unavailable. Continue the task normally.",
          );
        console.log(
          action === "finish"
            ? "Instant accepted.\n" + response.body.text
            : response.body.text,
        );
      }),
    );
}

import { command } from "ccstate";
import { billingCheckoutCompletionContract } from "@okouai/api-contracts/client/billing";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { waitLoopUntil } from "../utils.ts";

const CHECKOUT_POLL_INTERVAL_MS = 1000;

export const completePaidCheckout$ = command(
  async ({ get }, sessionId: string, signal: AbortSignal): Promise<void> => {
    const client = get(apiClient$)(billingCheckoutCompletionContract);
    await waitLoopUntil(
      async (loopSignal) => {
        const result = await accept(
          client.complete({
            body: { sessionId },
            fetchOptions: { signal: loopSignal },
          }),
          [200],
        );
        loopSignal.throwIfAborted();
        if (result.body.completed) {
          return true;
        }
        return false;
      },
      CHECKOUT_POLL_INTERVAL_MS,
      signal,
    );
  },
);

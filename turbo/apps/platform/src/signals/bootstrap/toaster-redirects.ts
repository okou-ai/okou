import { command } from "ccstate";
import { handleBillingFeedbackRedirect$ } from "../billing-feedback.ts";
import { handleInvitationRedirect$ } from "../invitation-redirect.ts";
import { isAbortError } from "../utils.ts";
import { realtimeNotice$ } from "../realtime.ts";

export const handleAppToasterReady$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    set(realtimeNotice$, "ready");
    const results = await Promise.allSettled([
      set(handleBillingFeedbackRedirect$, signal),
      set(handleInvitationRedirect$, signal),
    ]);
    signal.throwIfAborted();
    const errors: unknown[] = [];
    let firstAbort: unknown = undefined;
    for (const result of results) {
      if (result.status === "rejected") {
        if (isAbortError(result.reason)) {
          firstAbort ??= result.reason;
        } else {
          errors.push(result.reason);
        }
      }
    }
    if (errors.length === 1) {
      throw errors[0];
    }
    if (errors.length > 1) {
      throw new AggregateError(errors, "App toaster redirect handlers failed");
    }
    if (firstAbort !== undefined) {
      throw firstAbort;
    }
  },
);

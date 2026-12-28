import { reconcileAccountBoundAutomationWatches$ } from "./automation-event-watch-lifecycle.service";
import { command } from "ccstate";

import type { ConnectorAccessOwner } from "./connector-access-owner";
import { repairGmailAutomationProjections$ } from "./gmail-automation-watch.service";
import { repairGoogleCalendarAutomationProjections$ } from "./google-calendar-automation-watch.service";
import { reprojectGoogleFormsAutomationOwnership$ } from "./google-forms-automation-watch.service";
import { repairGoogleMeetAutomationAccountProjectionsForOwner$ } from "./google-meet-automation-watch.service";
import { repairNotionAutomationAccountProjectionsForOwner$ } from "./notion-automation-event.service";

/** Persist listener accounts before attempting best-effort provider watch changes. */
export const synchronizeChatConnectorAutomationAccounts$ = command(
  async (
    { set },
    owner: ConnectorAccessOwner,
    signal: AbortSignal,
  ): Promise<void> => {
    if (owner.target.kind !== "builtin") {
      return;
    }
    const scope = { orgId: owner.orgId, userId: owner.userId };
    switch (owner.target.connectorSlug) {
      case "google-gmail-mcp":
      case "gmail": {
        await set(repairGmailAutomationProjections$, scope, signal);
        break;
      }
      case "google-calendar": {
        await set(repairGoogleCalendarAutomationProjections$, scope);
        signal.throwIfAborted();
        break;
      }
      case "google-forms": {
        await set(reprojectGoogleFormsAutomationOwnership$, scope, signal);
        break;
      }
      case "google-meet": {
        await set(
          repairGoogleMeetAutomationAccountProjectionsForOwner$,
          scope,
          signal,
        );
        break;
      }
      case "notion": {
        await set(
          repairNotionAutomationAccountProjectionsForOwner$,
          scope,
          signal,
        );
        return;
      }
    }
    await set(
      reconcileAccountBoundAutomationWatches$,
      { ...scope, connectorSlug: owner.target.connectorSlug },
      signal,
    );
  },
);

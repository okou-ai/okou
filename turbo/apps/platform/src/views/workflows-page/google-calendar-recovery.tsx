import { useGet, useLoadable, useSet } from "ccstate-react";
import { Loader2 } from "lucide-react";
import { Button } from "@okouai/ui";
import { i18n } from "../../i18n/index.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { relatedCatalogItems$ } from "../../signals/okou-page/settings/connectors.ts";
import {
  googleCalendarRecoveryTarget$,
  openGoogleCalendarRecovery$,
} from "../../signals/workflows-page/google-calendar-recovery.ts";
import type { GoogleCalendarWorkflowAutomationSummary } from "../../signals/workflows-page/workflows-signals.ts";
const GOOGLE_CALENDAR_CONNECTOR_SLUG = "google-calendar";

export function GoogleCalendarReconnectAction({
  automation,
}: {
  readonly automation: GoogleCalendarWorkflowAutomationSummary;
}) {
  const connectorLoadable = useLoadable(relatedCatalogItems$);
  const openRecovery = useSet(openGoogleCalendarRecovery$);
  const recovery = useGet(googleCalendarRecoveryTarget$);
  const viewSignal = useViewSignal();
  const connector =
    connectorLoadable.state === "hasData"
      ? (connectorLoadable.data.find((candidate) => {
          return candidate.slug === GOOGLE_CALENDAR_CONNECTOR_SLUG;
        }) ?? null)
      : null;

  return (
    <Button
      type="button"
      variant="link"
      className="h-auto w-fit p-0 text-xs text-amber-700 dark:text-amber-400"
      disabled={!connector || recovery !== null}
      onClick={() => {
        if (connector) {
          openRecovery(connector, automation, viewSignal);
        }
      }}
    >
      {connectorLoadable.state === "loading" ? (
        <Loader2 size={13} className="animate-spin" />
      ) : null}
      {i18n.t(($) => {
        return $.workflows.automations.calendar.reconnectGoogleCalendar;
      })}
    </Button>
  );
}

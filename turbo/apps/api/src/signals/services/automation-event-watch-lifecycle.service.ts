import { bestEffort } from "../utils";
import { command } from "ccstate";
import { googleFormsResponseSubmittedEventConfigSchema } from "@okouai/api-contracts/contracts/workflows";
import { reconcileGmailWatchesForUser$ } from "./gmail-automation-watch.service";
import {
  parseGoogleCalendarEventAutomationConfig,
  reconcileGoogleCalendarWatchesForUser$,
} from "./google-calendar-automation-watch.service";
import { reconcileGoogleFormsWatchesForUser$ } from "./google-forms-automation-watch.service";
import { reconcileGoogleMeetSubscriptionsForUser$ } from "./google-meet-automation-watch.service";

interface AutomationEventWatchAutomation {
  readonly orgId: string;
  readonly ownerUserId: string;
  readonly eventType: string | null;
  readonly eventConfig: unknown;
  readonly eventConnectorId: string | null;
}

type AutomationEventWatchTarget =
  | {
      readonly provider: "gmail" | "google_forms" | "google_meet";
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string | null;
    }
  | {
      readonly provider: "google_calendar";
      readonly orgId: string;
      readonly userId: string;
      readonly connectorId: string | null;
      readonly calendarId: string;
    };

function automationEventWatchTarget(
  automation: AutomationEventWatchAutomation,
): AutomationEventWatchTarget | null {
  if (
    automation.eventType === "gmail-new-message" ||
    automation.eventType === "gmail-label-applied"
  ) {
    return {
      provider: "gmail",
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      connectorId: automation.eventConnectorId ?? null,
    };
  }
  if (automation.eventType === "google-forms-response-submitted") {
    const config = googleFormsResponseSubmittedEventConfigSchema.safeParse(
      automation.eventConfig,
    );
    if (
      !config.success ||
      automation.eventConnectorId === null ||
      config.data.connectorId !== automation.eventConnectorId
    ) {
      return null;
    }
    return {
      provider: "google_forms",
      orgId: automation.orgId,
      userId: automation.ownerUserId,
      connectorId: automation.eventConnectorId,
    };
  }
  if (automation.eventType === "google-meet-transcript-generated") {
    return automation.eventConnectorId === null
      ? null
      : {
          provider: "google_meet",
          orgId: automation.orgId,
          userId: automation.ownerUserId,
          connectorId: automation.eventConnectorId,
        };
  }
  const calendar = parseGoogleCalendarEventAutomationConfig(automation);
  return calendar
    ? {
        provider: "google_calendar",
        orgId: automation.orgId,
        userId: automation.ownerUserId,
        connectorId: automation.eventConnectorId ?? null,
        calendarId: calendar.calendarId,
      }
    : null;
}

function targetKey(target: AutomationEventWatchTarget): string {
  if (target.provider === "google_forms") {
    return `google_forms:${target.orgId}:${target.userId}`;
  }
  const base = `${target.provider}:${target.orgId}:${target.userId}:${target.connectorId ?? "unavailable"}`;
  return target.provider === "google_calendar"
    ? `${base}:${target.calendarId}`
    : base;
}

const OWNER_WATCH_RECONCILERS = {
  gmail: reconcileGmailWatchesForUser$,
  google_forms: reconcileGoogleFormsWatchesForUser$,
  google_meet: reconcileGoogleMeetSubscriptionsForUser$,
} as const;

const CONNECTOR_SLUG_WATCH_RECONCILERS = {
  "google-gmail-mcp": reconcileGmailWatchesForUser$,
  gmail: reconcileGmailWatchesForUser$,
  "google-calendar": reconcileGoogleCalendarWatchesForUser$,
  "google-forms": reconcileGoogleFormsWatchesForUser$,
  "google-meet": reconcileGoogleMeetSubscriptionsForUser$,
} as const;

export const reconcileAutomationEventWatches$ = command(
  async (
    { set },
    args: {
      readonly automations: readonly AutomationEventWatchAutomation[];
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const targets = new Map<string, AutomationEventWatchTarget>();
    for (const automation of args.automations) {
      const target = automationEventWatchTarget(automation);
      if (target) {
        targets.set(targetKey(target), target);
      }
    }
    let succeeded = true;
    for (const target of targets.values()) {
      const reconciled =
        target.provider === "google_calendar"
          ? await set(
              reconcileGoogleCalendarWatchesForUser$,
              {
                orgId: target.orgId,
                userId: target.userId,
                ...(target.connectorId === null
                  ? {}
                  : { connectorId: target.connectorId }),
                calendarId: target.calendarId,
              },
              signal,
            )
          : await set(
              OWNER_WATCH_RECONCILERS[target.provider],
              { orgId: target.orgId, userId: target.userId },
              signal,
            );
      succeeded &&= reconciled;
    }
    return succeeded;
  },
);

/** Reconcile an owner's full inventory after local account changes have committed. */
export const reconcileAccountBoundAutomationWatches$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly connectorSlug: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const reconciler =
      args.connectorSlug in CONNECTOR_SLUG_WATCH_RECONCILERS
        ? CONNECTOR_SLUG_WATCH_RECONCILERS[
            args.connectorSlug as keyof typeof CONNECTOR_SLUG_WATCH_RECONCILERS
          ]
        : null;
    if (reconciler) {
      await bestEffort(
        set(reconciler, { orgId: args.orgId, userId: args.userId }, signal),
        signal,
      );
    }
  },
);

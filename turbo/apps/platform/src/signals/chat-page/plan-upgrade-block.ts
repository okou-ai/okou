import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { openSettingsBillingPlansDialog$ } from "../okou-page/settings/settings-dialog.ts";
import { command, computed } from "ccstate";
import type { ChatEventSignals } from "./chat-event-signals.ts";
import { i18n } from "../../i18n/index.ts";
import {
  FREE_PRESENTATION_SLIDE_LIMIT,
  PRESENTATION_PAYWALL_RUN_PARAM,
} from "@okouai/core/presentation-generation-instructions";
import { uuid } from "zod";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface PlanUpgradeDescriptor {
  readonly href: string;
  readonly presentationRunId?: string;
}

export interface PlanUpgradeSignals extends PlanUpgradeDescriptor {
  readonly open$: typeof openSettingsBillingPlansDialog$;
  readonly presentation: ReturnType<typeof createPresentationActions> | null;
}

type PlanUpgradeCardSignalsRegistry = CardSignalsRegistry<
  PlanUpgradeDescriptor,
  PlanUpgradeSignals
>;

export function parsePlanUpgradeUrl({
  url,
}: TrustedPlatformLink): PlanUpgradeDescriptor | null {
  if (
    url.pathname !== "/" ||
    url.searchParams.get("settings") !== "billing" ||
    url.searchParams.get("billingView") !== "plans"
  ) {
    return null;
  }

  const run = uuid().safeParse(
    url.searchParams.get(PRESENTATION_PAYWALL_RUN_PARAM),
  );
  return {
    href: "/?settings=billing&billingView=plans",
    ...(run.success ? { presentationRunId: run.data } : {}),
  };
}

function createPresentationActions(events: ChatEventSignals, runId: string) {
  const current$ = computed((get) => {
    return (
      get(events.latestRunId$) === runId &&
      get(events.latestCompletedUserEventId$) !== null
    );
  });
  const generate$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (!get(current$)) {
      return;
    }
    const prompt = i18n.t(
      ($) => {
        return $.chat.billing.presentationPrompt;
      },
      { limit: FREE_PRESENTATION_SLIDE_LIMIT },
    );
    await set(
      events.sendEvent$,
      {
        kind: "input",
        delivery: "run",
        prompt,
        hasTextContent: true,
        userMessage: { version: 1, parts: [{ type: "text", text: prompt }] },
      },
      signal,
    );
  });
  return { current$, generate$ };
}

export function createPlanUpgradeCardSignalsRegistry(
  events: ChatEventSignals,
): PlanUpgradeCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor: PlanUpgradeDescriptor) => {
      return descriptor.presentationRunId ?? descriptor.href;
    },
    (descriptor) => {
      return {
        ...descriptor,
        open$: openSettingsBillingPlansDialog$,
        presentation: descriptor.presentationRunId
          ? createPresentationActions(events, descriptor.presentationRunId)
          : null,
      };
    },
  );
}

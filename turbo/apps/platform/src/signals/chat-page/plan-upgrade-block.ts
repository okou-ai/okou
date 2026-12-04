import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { openSettingsBillingPlansDialog$ } from "../okou-page/settings/settings-dialog.ts";
import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { uuid } from "zod";
import { parseTrustedPlatformActionUrl } from "./platform-action-url.ts";

export interface PlanUpgradeDescriptor {
  readonly href: string;
  readonly presentationRunId?: string;
}

export interface PlanUpgradeSignals extends PlanUpgradeDescriptor {
  readonly open$: typeof openSettingsBillingPlansDialog$;
}

type PlanUpgradeCardSignalsRegistry = CardSignalsRegistry<
  PlanUpgradeDescriptor,
  PlanUpgradeSignals
>;

export function parsePlanUpgradeUrl(
  value: string,
): PlanUpgradeDescriptor | null {
  const url = parseTrustedPlatformActionUrl(value);
  if (
    !url ||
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

export function createPlanUpgradeCardSignalsRegistry(): PlanUpgradeCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor: PlanUpgradeDescriptor) => {
      return descriptor.presentationRunId ?? descriptor.href;
    },
    (descriptor) => {
      return {
        ...descriptor,
        open$: openSettingsBillingPlansDialog$,
      };
    },
  );
}

import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import { openSettingsBillingPlansDialog$ } from "../okou-page/settings/settings-dialog.ts";
import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { uuid } from "zod";
import {
  parseTrustedPlatformLink,
  type TrustedPlatformLink,
} from "./trusted-platform-url.ts";

export interface PlanUpgradeDescriptor {
  readonly href: string;
}

export interface PlanUpgradeSignals extends PlanUpgradeDescriptor {
  readonly open$: typeof openSettingsBillingPlansDialog$;
}

type PlanUpgradeCardSignalsRegistry = CardSignalsRegistry<
  PlanUpgradeDescriptor,
  PlanUpgradeSignals
>;

function planUpgradeKind({ url }: TrustedPlatformLink) {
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
  return run.success ? "presentation" : "general";
}

export function isPresentationUpgradeLink(href: string): boolean {
  if (!href.includes(PRESENTATION_PAYWALL_RUN_PARAM)) {
    return false;
  }
  const link = parseTrustedPlatformLink(href);
  return link !== null && planUpgradeKind(link) === "presentation";
}

export function parsePlanUpgradeUrl(
  link: TrustedPlatformLink,
): PlanUpgradeDescriptor | null {
  // Presentation limits keep the original link in the chat message.
  return planUpgradeKind(link) === "general"
    ? { href: "/?settings=billing&billingView=plans" }
    : null;
}

export function createPlanUpgradeCardSignalsRegistry(): PlanUpgradeCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor: PlanUpgradeDescriptor) => {
      return descriptor.href;
    },
    (descriptor) => {
      return {
        ...descriptor,
        open$: openSettingsBillingPlansDialog$,
      };
    },
  );
}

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

function isPlansUrl(url: URL): boolean {
  return (
    url.pathname === "/" &&
    url.searchParams.get("settings") === "billing" &&
    url.searchParams.get("billingView") === "plans"
  );
}

function presentationRunId(url: URL): string | undefined {
  return uuid().safeParse(url.searchParams.get(PRESENTATION_PAYWALL_RUN_PARAM))
    .data;
}

export function presentationUpgradeRunId(href: string): string | undefined {
  if (!href.includes(PRESENTATION_PAYWALL_RUN_PARAM)) {
    return undefined;
  }
  const link = parseTrustedPlatformLink(href);
  return link && isPlansUrl(link.url) ? presentationRunId(link.url) : undefined;
}

export function parsePlanUpgradeUrl({
  url,
}: TrustedPlatformLink): PlanUpgradeDescriptor | null {
  // Leave the assistant's presentation upgrade link in the sentence it wrote.
  return isPlansUrl(url) && !presentationRunId(url)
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

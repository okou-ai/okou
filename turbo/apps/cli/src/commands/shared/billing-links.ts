import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { uuid } from "zod";

export function planUpgradeUrl(platformOrigin: string): string {
  return `${platformOrigin}/?settings=billing&billingView=plans`;
}

export function presentationPlanUpgradeUrl(platformOrigin: string): string {
  const run = uuid().safeParse(process.env.OKOU_RUN_ID);
  if (!run.success) {
    throw new Error(
      "The presentation upgrade link requires an active Okou Run.",
    );
  }
  const url = new URL(planUpgradeUrl(platformOrigin));
  url.searchParams.set(PRESENTATION_PAYWALL_RUN_PARAM, run.data);
  return url.toString();
}

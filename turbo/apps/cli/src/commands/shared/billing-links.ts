import { PRESENTATION_PAYWALL_RUN_PARAM } from "@okouai/core/presentation-generation-instructions";
import { uuid } from "zod";

export function planUpgradeUrl(platformOrigin: string): string {
  return `${platformOrigin}/?settings=billing&billingView=plans`;
}

export function presentationPlanUpgradeUrl(platformOrigin: string): string {
  const url = new URL(planUpgradeUrl(platformOrigin));
  const run = uuid().safeParse(process.env.OKOU_RUN_ID);
  if (run.success) {
    url.searchParams.set(PRESENTATION_PAYWALL_RUN_PARAM, run.data);
  }
  return url.toString();
}

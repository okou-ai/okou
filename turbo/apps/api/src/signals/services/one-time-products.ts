import { env } from "../../lib/env";

/** Fulfillment policy for previously issued one-time Stripe Checkout sessions. */
interface CampaignPolicy {
  readonly credits: number;
  readonly expiresDays: number;
  readonly source: string;
}

const CAMPAIGN_POLICY = Object.freeze<Record<string, CampaignPolicy>>({
  ZERO100: Object.freeze({
    credits: 100_000,
    expiresDays: 30,
    source: "one_time_purchase",
  }),
});

export function getCampaign(key: string) {
  const policy = CAMPAIGN_POLICY[key];
  const config = env("OKOU_ONE_TIME_CAMPAIGN")?.[key];
  if (!policy || !config) {
    return undefined;
  }
  return policy;
}

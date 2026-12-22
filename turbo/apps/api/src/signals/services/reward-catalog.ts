import { command } from "ccstate";
import {
  number,
  object,
  string,
  record,
  literal,
  type infer as ZodInfer,
} from "zod";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import {
  readProviderResponse$,
  storeProviderResponse$,
} from "../external/provider-response-cache";
import { getStripeClient } from "../external/stripe-client";

const taskLimit = number().int().positive().max(2_147_483_647);
const taskLimits = object({
  connector: taskLimit,
  slack: taskLimit,
  imessage: taskLimit,
  workflow: taskLimit,
  invite: taskLimit,
}).strict();
const credits = number().int().min(1).max(1_000_000);
const rewardCatalogSchema = object({
  productId: string().regex(/^prod_[A-Za-z0-9_]+$/),
  version: string().regex(/^[A-Za-z0-9_-]{1,64}$/),
  validityDays: number().int().min(1).max(365),
  limits: taskLimits,
  rewards: object({
    connector: credits,
    slack: credits,
    imessage: credits,
    workflow: credits,
    invite: credits,
    checkin: credits,
  }).strict(),
}).strict();
export type RewardCatalog = ZodInfer<typeof rewardCatalogSchema>;

/** Each published catalog is a separate Product. Never edit a published version in place. */
function parseRewardCatalog(
  product: unknown,
  expectedId: string,
): RewardCatalog {
  const parsed = object({
    id: literal(expectedId),
    metadata: record(string(), string()),
  }).parse(product);
  const m = parsed.metadata;
  if (m.okou_reward_catalog !== "1") {
    throw new Error("Invalid reward catalog product");
  }
  const integer = (key: string) => {
    return Number(
      string()
        .regex(/^[1-9][0-9]*$/)
        .parse(m[key]),
    );
  };
  return rewardCatalogSchema.parse({
    productId: parsed.id,
    version: m.catalog_version,
    limits: JSON.parse(string().parse(m.task_limits)),
    validityDays: integer("validity_days"),
    rewards: {
      connector: integer("connector_credits"),
      slack: integer("slack_credits"),
      imessage: integer("imessage_credits"),
      workflow: integer("workflow_credits"),
      invite: integer("invite_credits"),
      checkin: integer("checkin_credits"),
    },
  });
}

const REWARD_CATALOG_REUSE_MS = 24 * 60 * 60_000;

/** A Product ID names one immutable catalog version, so its copy cannot drift. */
export const configuredRewardCatalog$ = command(
  async ({ set }, signal: AbortSignal): Promise<RewardCatalog> => {
    const id = env("OKOU_REWARD_CATALOG_PRODUCT_ID");
    if (!id) {
      throw new Error("Reward catalog is not configured");
    }
    const key = `reward-catalog:${id}`;
    const stored = rewardCatalogSchema.safeParse(
      await set(readProviderResponse$, key, signal),
    );
    if (stored.success) {
      return stored.data;
    }
    const catalog = parseRewardCatalog(
      await getStripeClient().products.retrieve(id),
      id,
    );
    signal.throwIfAborted();
    await set(
      storeProviderResponse$,
      {
        key,
        value: catalog,
        expiresAt: new Date(now() + REWARD_CATALOG_REUSE_MS),
      },
      signal,
    );
    return catalog;
  },
);

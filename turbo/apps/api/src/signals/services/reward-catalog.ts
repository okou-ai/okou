import {
  number,
  object,
  string,
  record,
  literal,
  type infer as ZodInfer,
} from "zod";
import { env, envSingleton } from "../../lib/env";
import { getStripeClient } from "../external/stripe-client";

const credits = number().int().min(1).max(1_000_000);
const rewardCatalogSchema = object({
  productId: string().regex(/^prod_[A-Za-z0-9_]+$/),
  version: string().regex(/^[A-Za-z0-9_-]{1,64}$/),
  validityDays: number().int().min(1).max(365),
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

const cached = envSingleton<{ catalog: RewardCatalog | undefined }>(() => {
  return { catalog: undefined };
});
export async function readConfiguredRewardCatalog(): Promise<RewardCatalog | null> {
  const id = env("OKOU_REWARD_CATALOG_PRODUCT_ID");
  // #1122 retires the unconfigured display path after catalog readers/writers
  // are deployed and retained legacy producers and queues are reconciled.
  if (!id) {
    return null;
  }
  const cache = cached();
  if (cache.catalog) {
    return cache.catalog;
  }
  const catalog = parseRewardCatalog(
    await getStripeClient().products.retrieve(id),
    id,
  );
  cache.catalog = catalog;
  return catalog;
}

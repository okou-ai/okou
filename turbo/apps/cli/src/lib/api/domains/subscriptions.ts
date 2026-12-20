import type { UsageRecordRange } from "@okouai/api-contracts/contracts/usage-record";
import { usageSubscriptionTokensContract } from "@okouai/api-contracts/contracts/usage-subscription-tokens";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  personalModelProvidersMainContract,
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { getClientConfig, handleError } from "../core/client-factory";

export async function listSubscriptions() {
  const client = initClient(
    personalModelProvidersMainContract,
    await getClientConfig(),
  );
  const result = await client.list({ headers: {} });
  if (result.status === 200) {
    return result.body.modelProviders;
  }
  handleError(result, "Failed to list personal subscriptions");
}

export async function getSubscription(id: string) {
  const client = initClient(
    personalSubscriptionsContract,
    await getClientConfig(),
  );
  const result = await client.get({ params: { id }, headers: {} });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read personal subscription");
}

export async function switchSubscription(id: string) {
  const client = initClient(
    personalModelProviderAccountsByIdContract,
    await getClientConfig(),
  );
  const result = await client.activate({
    params: { id },
    body: {},
    headers: {},
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to switch personal subscription");
}

export async function getSubscriptionTokenUsage(
  range: UsageRecordRange,
  tz: string,
) {
  const client = initClient(usageSubscriptionTokensContract, {
    ...(await getClientConfig()),
    validateResponse: true,
  });
  const result = await client.get({ headers: {}, query: { range, tz } });
  if (result.status === 200) {
    return result.body;
  }
  if (result.status === 404) {
    throw new Error(
      "Personal subscription token usage is unavailable in this workspace.",
    );
  }
  handleError(result, "Failed to read subscription token usage");
}

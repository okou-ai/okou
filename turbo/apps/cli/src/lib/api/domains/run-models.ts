import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import type { V2ModelsResponse } from "@okouai/api-contracts/contracts/models";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { getClientConfig, handleError } from "../core/client-factory";

/**
 * Load the current member's saved model preference and available run models.
 */
export async function listV2Models(): Promise<V2ModelsResponse> {
  const config = await getClientConfig();
  const client = initClient(modelControlsContract, config);

  const result = await client.models({ headers: {} });

  if (result.status === 200) {
    return result.body;
  }

  handleError(result, "Failed to list available models");
}

/**
 * The API requires `serviceTier` on every write and treats null as "clear",
 * so callers pass the tier to store explicitly. A null model selects Auto.
 */
export async function selectRunModel(
  model: string | null,
  serviceTier: "priority" | null,
) {
  const client = initClient(
    userModelPreferenceContract,
    await getClientConfig(),
  );
  const result = await client.update({
    headers: {},
    body: { selectedModel: model, serviceTier },
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to select default model");
}

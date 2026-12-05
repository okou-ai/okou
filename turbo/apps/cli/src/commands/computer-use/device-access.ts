import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { getClientConfig } from "../../lib/api/core/client-factory";

// Used to select help and recovery text. The API authorizes every operation.
export async function readRemoteDevicesEnabled(): Promise<boolean | undefined> {
  try {
    const client = initClient(featureSwitchesContract, await getClientConfig());
    const response = await client.enabled({
      fetchOptions: { signal: AbortSignal.timeout(2000) },
    });
    if (response.status === 200) {
      return response.body.enabled.includes(FeatureSwitchKey.RemoteDevices);
    }
  } catch {
    // Help remains available without a connection to the API.
  }
  return undefined;
}

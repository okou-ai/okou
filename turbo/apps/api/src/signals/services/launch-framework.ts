import type { ModelProviderType } from "@okouai/api-contracts/contracts/model-providers";
import { MODEL_PROVIDER_TYPES } from "../../lib/model-provider-config";

export type LaunchFramework<T extends ModelProviderType = ModelProviderType> =
  (typeof MODEL_PROVIDER_TYPES)[T]["framework"];

// Account responses keep their published framework names. Launch and
// admission use the actual CLI, including the native Antigravity harness.
export function launchFrameworkForProviderType<T extends ModelProviderType>(
  type: T,
): LaunchFramework<T> {
  return MODEL_PROVIDER_TYPES[type].framework;
}

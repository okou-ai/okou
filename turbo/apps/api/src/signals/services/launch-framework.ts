import {
  getFrameworkForType,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";

/** The CLI harness a non-Pi run launches for its model provider. */
export type LaunchFramework =
  ReturnType<typeof getFrameworkForType> | "antigravity";

/**
 * The public provider framework keeps its Claude-compatible fallback for
 * Antigravity so client contracts stay unchanged, while launch and runtime
 * prompts distinguish the dedicated `agy` harness.
 */
export function launchFrameworkForProviderType<T extends ModelProviderType>(
  type: T,
): ReturnType<typeof getFrameworkForType<T>> | "antigravity" {
  return type === "antigravity" ? "antigravity" : getFrameworkForType(type);
}

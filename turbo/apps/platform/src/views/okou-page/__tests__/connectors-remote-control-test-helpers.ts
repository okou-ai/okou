import {
  cloudflareAccessContract,
  type ScopedCloudflareAccessConfig,
} from "@okouai/api-contracts/contracts/cloudflare-access";
import {
  tailscaleContract,
  type TailscaleConfig,
} from "@okouai/api-contracts/contracts/tailscale";

import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

export const REMOTE_TIMESTAMP = "2026-10-27T00:00:00.000Z";

export function remoteId(prefix: string, index: number): string {
  return `${prefix}0000000-0000-4000-8000-${String(index).padStart(12, "0")}`;
}

/**
 * The owner's remote access inventory as the API reports it. Tests change the
 * arrays between reads to model server-side updates.
 */
export interface RemoteInventory {
  tailscale: TailscaleConfig[];
  cloudflare: ScopedCloudflareAccessConfig[];
}

export function mockRemoteInventory(
  context: TestContext,
  initial: Partial<RemoteInventory> = {},
): RemoteInventory {
  const inventory: RemoteInventory = {
    tailscale: [],
    cloudflare: [],
    ...initial,
  };
  context.mocks.api(tailscaleContract.list, ({ respond }) => {
    return respond(200, { configs: [...inventory.tailscale] });
  });
  context.mocks.api(cloudflareAccessContract.list, ({ respond }) => {
    return respond(200, { configs: [...inventory.cloudflare] });
  });
  return inventory;
}

import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import { accept } from "../lib/accept.ts";
import type { ApiClientFactory } from "./api-client.ts";
import type { PlatformConnectorPermissionMetadata } from "./connector-domain.ts";

export async function readFirewallPermissionMetadata(
  createClient: ApiClientFactory,
  key: string,
): Promise<PlatformConnectorPermissionMetadata | null> {
  if (!connectorSlugSchema.safeParse(key).success) {
    return null;
  }
  const client = createClient(connectorCatalogContract);
  const result = await accept(
    client.permissions({
      params: { connectorSlug: key },
    }),
    [200, 404],
  );
  if (result.status === 404) {
    return null;
  }
  const permissions = result.body.permissions;
  if (permissions.connectorSlug !== key) {
    throw new Error(
      `Permission metadata connector slug mismatch: expected ${key}, got ${permissions.connectorSlug}`,
    );
  }
  return permissions;
}

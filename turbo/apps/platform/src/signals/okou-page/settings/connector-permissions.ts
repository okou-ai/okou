import { permissionGrantsRevision$ } from "../../permission-allow/permission-allow-signals.ts";
import {
  localConnectorDirectory$,
  type SavedDirectory,
} from "../../connector-directory.ts";
import { computed } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { readFirewallPermissionMetadata } from "../../firewall-permission-metadata.ts";
import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { authenticatedSessionKey$ } from "../../auth.ts";
import { managedConnectorAccessSlug$ } from "./connector-access-management.ts";
import type { PermissionDrawerSnapshot } from "./permission-drawer-session.ts";

async function initialGrants(
  directory: Promise<SavedDirectory | undefined>,
  slug: string,
) {
  const saved = await directory;
  return saved ? (saved.grantsBySlug.get(slug) ?? null) : undefined;
}
const drawerGrants$ = computed((get) => {
  const slug = get(managedConnectorAccessSlug$);
  const directory = get(localConnectorDirectory$);
  if (!slug || !directory) {
    return undefined;
  }
  if (directory instanceof Promise) {
    return initialGrants(directory, slug);
  }
  return directory.grantsBySlug.get(slug) ?? null;
});

export const connectorPermissions$ = computed(
  async (get): Promise<PermissionDrawerSnapshot | null> => {
    const connectorSlug = get(managedConnectorAccessSlug$);
    if (!connectorSlug || !get(authenticatedSessionKey$)) {
      return null;
    }
    const target = { kind: "builtin", connectorSlug } as const;
    const client = get(apiClient$);
    const grants = await get(drawerGrants$);
    if (grants === null) {
      return null;
    }
    if (grants) {
      const metadata = await readFirewallPermissionMetadata(
        client,
        connectorSlug,
      );
      return metadata ? { metadata, grants } : null;
    }
    // A synced directory already invalidates only the affected slug. The
    // member-wide notice is needed for the direct request alone.
    get(permissionGrantsRevision$);
    const [rules, metadata] = await Promise.all([
      accept(
        client(connectorPermissionsContract).get({ query: target }),
        [200],
      ),
      readFirewallPermissionMetadata(client, connectorSlug),
    ]);
    if (!metadata) {
      return null;
    }
    return {
      metadata,
      grants: rules.body.grants.map((grant) => {
        return { ...grant, connectorSlug };
      }),
    };
  },
);

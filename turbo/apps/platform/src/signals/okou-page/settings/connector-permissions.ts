import { permissionGrantsRevision$ } from "../../permission-allow/permission-allow-signals.ts";
import { computed } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { readFirewallPermissionMetadata } from "../../firewall-permission-metadata.ts";
import { accept } from "../../../lib/accept.ts";
import { apiClient$ } from "../../api-client.ts";
import { authenticatedSessionKey$ } from "../../auth.ts";
import { managedConnectorAccessSlug$ } from "./connector-access-management.ts";
import type { PermissionDrawerSnapshot } from "./permission-drawer-session.ts";

export const connectorPermissions$ = computed(
  async (get): Promise<PermissionDrawerSnapshot | null> => {
    const connectorSlug = get(managedConnectorAccessSlug$);
    if (!connectorSlug || !get(authenticatedSessionKey$)) {
      return null;
    }
    get(permissionGrantsRevision$);
    const target = { kind: "builtin", connectorSlug } as const;
    const client = get(apiClient$);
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

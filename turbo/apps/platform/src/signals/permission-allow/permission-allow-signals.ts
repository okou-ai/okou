import { localConnectorDirectory$ } from "../connector-directory.ts";
import { command, computed, state } from "ccstate";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";

import { apiClient$ } from "../api-client.ts";
import { accept } from "../../lib/accept.ts";
import { builtinConnectorsReloadVersion$ } from "../external/connectors.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { readFirewallPermissionMetadata } from "../firewall-permission-metadata.ts";
import { setAblyLoop$ } from "../realtime.ts";
import type { PlatformUserPermissionGrant } from "../connector-domain.ts";

const internalUserPermissionGrantsReload$ = state(0);

/** Newly approved tools can add names to the member’s catalog. */
export function permissionMetadataForApproval(connectorSlug: string) {
  return computed(async (get) => {
    get(internalUserPermissionGrantsReload$);
    get(builtinConnectorsReloadVersion$);
    await get(featureSwitches$);
    return readFirewallPermissionMetadata(get(apiClient$), connectorSlug);
  });
}

export const permissionGrantsRevision$ = computed((get) => {
  return get(internalUserPermissionGrantsReload$);
});

const onPermissionUpdated$ = command(({ set }) => {
  set(internalUserPermissionGrantsReload$, (version) => {
    return version + 1;
  });
  return false;
});

export const subscribePermissionUpdate$ = command(
  ({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: "connectorPermissionUpdated",
        loopCommand$: onPermissionUpdated$,
      },
      signal,
    );
  },
);

/** Confirmation cards read the member's grants for the requested connectors. */
export function permissionGrantsForConnectors(
  connectorSlugs: readonly string[],
) {
  return computed(
    async (get): Promise<readonly PlatformUserPermissionGrant[]> => {
      get(internalUserPermissionGrantsReload$);

      const directory = await get(localConnectorDirectory$);
      if (directory) {
        return [...new Set(connectorSlugs)].flatMap((slug) => {
          return directory.grantsBySlug.get(slug) ?? [];
        });
      }
      const client = get(apiClient$)(connectorPermissionsContract);
      const grants = await Promise.all(
        [...new Set(connectorSlugs)].map(async (connectorSlug) => {
          const result = await accept(
            client.get({ query: { kind: "builtin", connectorSlug } }),
            [200, 404],
          );
          return result.status === 200
            ? result.body.grants.map((grant) => {
                return { connectorSlug, ...grant };
              })
            : [];
        }),
      );
      return grants.flat();
    },
  );
}

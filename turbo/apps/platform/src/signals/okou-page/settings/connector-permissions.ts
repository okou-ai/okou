import {
  localConnectorDirectory$,
  type SavedDirectory,
} from "../../connector-directory.ts";
import { computed } from "ccstate";
import { readFirewallPermissionMetadata } from "../../firewall-permission-metadata.ts";
import { apiClient$ } from "../../api-client.ts";
import { authenticatedSessionKey$ } from "../../auth.ts";
import { managedConnectorAccessSlug$ } from "./connector-access-management.ts";
import type { PermissionDrawerSnapshot } from "./permission-drawer-session.ts";

async function initialGrants(
  directory: Promise<SavedDirectory | undefined>,
  slug: string,
) {
  const saved = await directory;
  return saved?.grantsBySlug.get(slug) ?? null;
}

const drawerGrants$ = computed((get) => {
  const slug = get(managedConnectorAccessSlug$);
  const directory = get(localConnectorDirectory$);
  if (!slug || !directory) {
    return null;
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
    const grants = await get(drawerGrants$);
    if (!grants) {
      return null;
    }
    const metadata = await readFirewallPermissionMetadata(
      get(apiClient$),
      connectorSlug,
    );
    return metadata ? { metadata, grants } : null;
  },
);

import { computed } from "ccstate";
import { firewallPermissionMetadataByConnector } from "../firewall-permission-metadata.ts";
import { auditPage$ } from "./audit-page-signals.ts";

const connectorLookups$ = computed(async (get) => {
  const page = await get(auditPage$);
  const slugs = new Set(
    page.events.flatMap((event) => {
      return event.connectorSlug ? [event.connectorSlug] : [];
    }),
  );
  return [...slugs].map((connectorSlug) => {
    return {
      connectorSlug,
      metadata$: firewallPermissionMetadataByConnector({ connectorSlug }),
    };
  });
});

/** Optional display metadata is independent of the authoritative audit records. */
export const auditConnectorMetadata$ = computed(async (get) => {
  const lookups = await get(connectorLookups$);
  const entries = await Promise.all(
    lookups.map(async ({ connectorSlug, metadata$ }) => {
      return [connectorSlug, await get(metadata$)] as const;
    }),
  );
  return new Map(entries);
});

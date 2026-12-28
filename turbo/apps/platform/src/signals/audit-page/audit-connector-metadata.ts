import { computed } from "ccstate";
import { readFirewallPermissionMetadata } from "../firewall-permission-metadata.ts";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { auditPage$ } from "./audit-page-signals.ts";

export const auditConnectorMetadata$ = computed(async (get) => {
  const client = get(apiClient$);
  const page = await get(auditPage$);
  const slugs = new Set(
    page.events.flatMap((event) => {
      return event.connectorSlug ? [event.connectorSlug] : [];
    }),
  );
  await get(featureSwitches$);
  const entries = await Promise.all(
    [...slugs].map(async (slug) => {
      return [
        slug,
        await readFirewallPermissionMetadata(client, slug),
      ] as const;
    }),
  );
  return new Map(entries);
});

import { and, eq, gte, lt } from "drizzle-orm";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
/** Reuses the publishing owner's definition fence; never acquires another lock. */
export function customConnectorNetworkPublicationCondition(args: {
  readonly definitionUpdatedAt: Date;
}) {
  return and(
    eq(orgCustomConnectors.enabled, true),
    gte(orgCustomConnectors.updatedAt, args.definitionUpdatedAt),
    lt(
      orgCustomConnectors.updatedAt,
      new Date(args.definitionUpdatedAt.getTime() + 1),
    ),
  );
}

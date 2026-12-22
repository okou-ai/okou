import { memberModelRouteContextFromAccounts } from "./effective-model-route.service";
import {
  modelCatalogWithAutoPreset,
  type ModelCatalog,
} from "./model-catalog.service";
import type { memberModelSourcesFromRows } from "./model-source-context.service";
import type { ExecutionOrgPlan } from "./execution-org-context.service";

export type OrgModelBootstrap = ReturnType<typeof modelFactsFromSnapshot>;
export type MemberModelBootstrap = ReturnType<
  typeof memberModelBootstrapFromSources
>;
export interface RunOrgMetadata {
  readonly credits: number;
  readonly openrouterPreset: string | null;
}

export function memberModelBootstrapFromSources({
  orgId,
  userId,
  rows,
  providers,
}: ReturnType<typeof memberModelSourcesFromRows>) {
  const accounts = [
    ...new Map(
      rows.map((row) => {
        return [row.account.id, row.account];
      }),
    ).values(),
  ];
  const member = memberModelRouteContextFromAccounts(
    accounts.map((account) => {
      return {
        ...account,
        providerId: account.modelProviderId,
      };
    }),
  );
  return { orgId, userId, rows, accounts, member, providers };
}
export function modelFactsFromSnapshot(
  orgId: string,
  capabilities: ExecutionOrgPlan | null,
  org: RunOrgMetadata | null,
  globalCatalog: ModelCatalog,
) {
  const catalog = modelCatalogWithAutoPreset(
    globalCatalog,
    org?.openrouterPreset,
  );
  return { orgId, org, capabilities, catalog };
}

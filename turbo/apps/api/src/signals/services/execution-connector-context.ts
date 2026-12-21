import type { SQL } from "drizzle-orm";
import { computed, type Computed } from "ccstate";
import {
  type ConnectorMember,
  customSkillPublicationColumns,
  memberConnectorRuleColumns,
  memberConnectorSelectionQueries,
} from "./member-connector-selection";
import { array, object, string, unknown as zUnknown } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";
import { contextJsonRows, contextProjectionSchema } from "./context-rowset";
import { executionConnectorSelectionFromRows } from "./execution-connector-selection";
import {
  customConnectorExecutionDefinitionSelection,
  customConnectorExecutionOAuthSelection,
} from "./custom-connector-definition-selection";

const connectorDefinitionColumns =
  customConnectorExecutionDefinitionSelection();
const oauthColumns = customConnectorExecutionOAuthSelection();
const connectorSlugRow = object({ connectorSlug: string() });
const permissionGrantRow = connectorSlugRow.and(
  contextProjectionSchema(memberConnectorRuleColumns),
);

/** These related selections are included in the first account/environment statement. */
export function memberConnectorContextColumns(
  member: ConnectorMember,
  at: Date,
  onDemandConnectorSkills: SQL.Aliased,
) {
  const { custom, permissions } = memberConnectorSelectionQueries(
    member,
    at,
    onDemandConnectorSkills,
  );
  return {
    custom: contextJsonRows(custom).mapWith(zodDriverValueDecoder(zUnknown())),
    permissions: contextJsonRows(permissions).mapWith(
      zodDriverValueDecoder(zUnknown()),
    ),
  };
}

export function createExecutionConnectorContext(
  raw$: Computed<
    Promise<{
      readonly accounts: readonly { readonly connectorSlug: string | null }[];
      readonly custom: unknown;
      readonly permissions: unknown;
    }>
  >,
  orgId: string,
) {
  const connectorSelection$ = computed(async (get) => {
    const row = await get(raw$);
    const custom = array(
      object({
        connector: contextProjectionSchema(connectorDefinitionColumns),
        skillPublication: contextProjectionSchema(
          customSkillPublicationColumns,
        ).nullable(),
        oauthConfig: contextProjectionSchema(oauthColumns).nullable(),
      }),
    ).parse(row.custom);
    return executionConnectorSelectionFromRows(
      row.accounts,
      custom.map(({ connector, oauthConfig, skillPublication }) => {
        return {
          connector: { ...connector, orgId },
          oauthConfig,
          skillPublication,
        };
      }),
    );
  });
  const permissionGrants$ = computed(async (get) => {
    return array(permissionGrantRow).parse((await get(raw$)).permissions);
  });
  return { connectorSelection$, permissionGrants$ };
}

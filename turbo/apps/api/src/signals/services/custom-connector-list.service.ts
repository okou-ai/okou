import {
  customConnectorVisibleTo,
  connectorAccess,
  customConnectorSharing,
} from "./custom-connector-access";
import { computed, type Computed } from "ccstate";
import {
  isIntegrationManagedCustomConnector,
  type CustomConnectorResponse,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { orgCustomConnectorOauthConfigs } from "@okouai/db/schema/org-custom-connector-oauth-config";
import { and, eq } from "drizzle-orm";

import { db$ } from "../external/db";
import {
  normaliseCustomConnectorRow,
  serialiseCustomConnectorWithManagedStatus,
} from "./custom-connector.service";
import { customConnectorDefinitionSelection } from "./custom-connector-definition-selection";
import {
  createCustomConnectorConnectedConnections,
  createCustomConnectorValueMarkers,
} from "./custom-connector-credential-access.service";

export function createCustomConnectorList(
  scope$: Computed<{
    readonly orgId: string;
    readonly userId: string;
  }>,
): Computed<Promise<readonly CustomConnectorResponse[]>> {
  const definitions$ = computed(async (get) => {
    const args = get(scope$);
    const db = get(db$);
    const connectorRows = await db
      .select({
        connector: customConnectorDefinitionSelection(),
        oauthConfig: {
          providerAdapter: orgCustomConnectorOauthConfigs.providerAdapter,
          clientId: orgCustomConnectorOauthConfigs.clientId,
          authorizationUrl: orgCustomConnectorOauthConfigs.authorizationUrl,
          tokenUrl: orgCustomConnectorOauthConfigs.tokenUrl,
          tokenEndpointAuthMethod:
            orgCustomConnectorOauthConfigs.tokenEndpointAuthMethod,
          pkceMethod: orgCustomConnectorOauthConfigs.pkceMethod,
          scopes: orgCustomConnectorOauthConfigs.scopes,
          authorizationParams:
            orgCustomConnectorOauthConfigs.authorizationParams,
        },
      })
      .from(orgCustomConnectors)
      .leftJoin(
        orgCustomConnectorOauthConfigs,
        and(
          eq(
            orgCustomConnectorOauthConfigs.connectorId,
            orgCustomConnectors.id,
          ),
          eq(orgCustomConnectorOauthConfigs.orgId, orgCustomConnectors.orgId),
        ),
      )
      .where(
        and(
          eq(orgCustomConnectors.orgId, args.orgId),
          customConnectorVisibleTo(args.userId),
        ),
      )
      .orderBy(orgCustomConnectors.displayName);
    return connectorRows.map((row) => {
      return normaliseCustomConnectorRow(row.connector, row.oauthConfig);
    });
  });
  const managedOwner$ = computed(async (get) => {
    const args = get(scope$);
    const definitions = await get(definitions$);
    return {
      orgId: args.orgId,
      userId: args.userId,
      connectorIds: definitions
        .filter(isIntegrationManagedCustomConnector)
        .map((definition) => {
          return definition.id;
        }),
    };
  });
  const markers$ = createCustomConnectorValueMarkers(managedOwner$);
  const connectedConnections$ =
    createCustomConnectorConnectedConnections(managedOwner$);
  return computed(async (get): Promise<readonly CustomConnectorResponse[]> => {
    const scope = get(scope$);
    const [definitions, markers, connectedConnections, sharing] =
      await Promise.all([
        get(definitions$),
        get(markers$),
        get(connectedConnections$),
        get(customConnectorSharing(scope)),
      ]);
    return definitions.map((definition) => {
      const response = serialiseCustomConnectorWithManagedStatus({
        definition,
        valueMarkers: markers,
        connectedConnections,
      });
      return !isIntegrationManagedCustomConnector(definition)
        ? { ...response, ...connectorAccess(definition, scope.userId, sharing) }
        : response;
    });
  });
}

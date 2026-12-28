import { connectorAccountMutationIntentSchema } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectors } from "@okouai/db/runtime/connector";
import { builtinConnectorAccountOauthBindings } from "@okouai/db/schema/connector-account-oauth-binding";
import { secrets } from "@okouai/db/schema/secret";
import { variables } from "@okouai/db/schema/variable";
import { eq, sql, type SQLWrapper } from "drizzle-orm";

import { zodDriverValueDecoder } from "../../lib/db-structured-result";

const storedConnectorAccountMutationDecoder = zodDriverValueDecoder(
  connectorAccountMutationIntentSchema,
);

export const connectorCredentialDeletionKinds = [
  "secret",
  "variable",
  "builtin-oauth",
] as const;

export function connectorCredentialDeletion(
  kind: (typeof connectorCredentialDeletionKinds)[number],
  connection: { readonly id: string },
) {
  switch (kind) {
    case "secret": {
      return {
        from: secrets,
        where: eq(secrets.connectorId, connection.id),
      };
    }
    case "variable": {
      return {
        from: variables,
        where: eq(variables.connectorId, connection.id),
      };
    }
    case "builtin-oauth": {
      return {
        from: builtinConnectorAccountOauthBindings,
        where: eq(
          builtinConnectorAccountOauthBindings.connectorAccountId,
          connection.id,
        ),
      };
    }
  }
}

export function storedConnectorAccountMutationSelection(
  accountMutation: SQLWrapper,
) {
  return sql`${accountMutation}`.mapWith(storedConnectorAccountMutationDecoder);
}

type ConnectorConnectionTarget =
  | {
      readonly kind: "builtin";
      readonly connectorSlug: string;
      readonly oauthClientId?: string | null;
      readonly identity:
        | {
            readonly kind: "local";
            readonly issuer?: string;
            readonly oauthRequestedScopes?: readonly string[];
            readonly oauthGrantedScopes?: readonly string[];
          }
        | {
            readonly kind: "external";
            readonly issuer?: string;
            readonly externalId: string;
            readonly externalUsername: string | null;
            readonly externalEmail: string | null;
            readonly oauthRequestedScopes: readonly string[] | null;
            readonly oauthGrantedScopes: readonly string[] | null;
          };
    }
  | {
      readonly kind: "custom";
      readonly customConnectorId: string;
      readonly oauthScopes: readonly string[] | null;
      readonly identity:
        | { readonly kind: "local"; readonly issuer?: string }
        | {
            readonly kind: "external";
            readonly issuer?: string;
            readonly externalId: string;
            readonly externalUsername: string | null;
            readonly externalEmail: string | null;
          };
    };

export interface ConnectorConnectionMetadataArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly authMethod: string;
  readonly automaticAuthType?: "none" | "oauth";
  readonly storageVersion: number;
  readonly tokenExpiresAt: Date | null;
  readonly target: ConnectorConnectionTarget;
  readonly insertConnectionId?: string;
}

export function connectorConnectionIdentityValues(
  target: ConnectorConnectionMetadataArgs["target"],
) {
  const values =
    target.kind === "custom"
      ? {
          externalId:
            target.identity.kind === "external"
              ? target.identity.externalId
              : null,
          externalUsername:
            target.identity.kind === "external"
              ? target.identity.externalUsername
              : null,
          externalEmail:
            target.identity.kind === "external"
              ? target.identity.externalEmail
              : null,
          oauthScopes:
            target.oauthScopes === null
              ? null
              : JSON.stringify(target.oauthScopes),
          oauthGrantedScopes: null,
        }
      : target.identity.kind === "external"
        ? {
            externalId: target.identity.externalId,
            externalUsername: target.identity.externalUsername,
            externalEmail: target.identity.externalEmail,
            oauthScopes:
              target.identity.oauthRequestedScopes === null
                ? null
                : JSON.stringify(target.identity.oauthRequestedScopes),
            oauthGrantedScopes:
              target.identity.oauthGrantedScopes === null
                ? null
                : JSON.stringify(target.identity.oauthGrantedScopes),
          }
        : {
            externalId: null,
            externalUsername: null,
            externalEmail: null,
            oauthScopes: target.identity.oauthRequestedScopes
              ? JSON.stringify(target.identity.oauthRequestedScopes)
              : null,
            oauthGrantedScopes: target.identity.oauthGrantedScopes
              ? JSON.stringify(target.identity.oauthGrantedScopes)
              : null,
          };
  return {
    ...values,
    externalIssuer: target.identity.issuer ?? "",
    oauthClientId:
      target.kind === "builtin" ? (target.oauthClientId ?? null) : null,
  };
}

export function connectorConnectionTargetValues(
  target: ConnectorConnectionMetadataArgs["target"],
) {
  return target.kind === "builtin"
    ? {
        connectorSlug: target.connectorSlug,
        customConnectorId: null,
      }
    : {
        connectorSlug: null,
        customConnectorId: target.customConnectorId,
      };
}

export function connectorConnectionReplacementValues(
  authMethod: string,
  automaticAuthType: "none" | "oauth" | null,
  storageVersion: number,
  identityValues: ReturnType<typeof connectorConnectionIdentityValues>,
  tokenExpiresAt: Date | null,
) {
  return {
    authMethod,
    automaticAuthType,
    storageVersion,
    ...identityValues,
    tokenExpiresAt,
    needsReconnect: false,
    reconnectReason: null,
  };
}

export function connectorConnectionDefaultConflict(kind: "builtin" | "custom") {
  return kind === "builtin"
    ? {
        target: [connectors.orgId, connectors.userId, connectors.connectorSlug],
        where: sql`${connectors.connectorSlug} IS NOT NULL AND ${connectors.isDefault} = true`,
      }
    : {
        target: [
          connectors.orgId,
          connectors.userId,
          connectors.customConnectorId,
        ],
        where: sql`${connectors.customConnectorId} IS NOT NULL AND ${connectors.isDefault} = true`,
      };
}

/** Provider identity is scoped to its owner and connector, never its display label. */
export function connectorConnectionExternalConflict(
  kind: "builtin" | "custom",
) {
  return kind === "builtin"
    ? {
        target: [
          connectors.orgId,
          connectors.userId,
          connectors.connectorSlug,
          connectors.externalId,
          connectors.externalIssuer,
          connectorConnectionExternalPrincipal(),
        ],
        where: sql`${connectors.connectorSlug} IS NOT NULL AND ${connectors.externalId} IS NOT NULL AND ${connectors.externalId} <> ''`,
      }
    : {
        target: [
          connectors.orgId,
          connectors.userId,
          connectors.customConnectorId,
          connectors.externalId,
          connectors.externalIssuer,
        ],
        where: sql`${connectors.customConnectorId} IS NOT NULL AND ${connectors.externalId} IS NOT NULL AND ${connectors.externalId} <> ''`,
      };
}

/** AWS needs its STS principal; workspace grants need their provider namespace. */
export function connectorConnectionExternalPrincipal() {
  return sql`CASE WHEN ${connectors.connectorSlug} = 'aws'
    THEN substring(${connectors.externalUsername} from '[(]([^()]+)[)]$')
    WHEN ${connectors.connectorSlug} IN ('notion', 'slack', 'hubspot') AND ${connectors.externalIssuer} = ''
    THEN NULL ELSE '' END`;
}

export function connectorConnectionPrincipalValue(
  connectorSlug: string | null,
  externalUsername: string | null | undefined,
): string {
  return connectorSlug === "aws"
    ? (externalUsername?.match(/[(]([^()]+)[)]$/u)?.[1] ?? "")
    : "";
}

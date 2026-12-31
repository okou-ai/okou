import {
  type FirewallApi,
  extractFirewallTemplateReferences,
  resolveFirewallBaseUrlVars,
} from "@okouai/connectors/firewall-types";
import {
  connectorAuthMethodAccessMetadata,
  connectorRefreshMetadataHasRefreshableSecret,
} from "@okouai/connectors/connector-auth-method";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { optionalEnv } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { settle } from "../utils";
import {
  builtinConnectorCredentialConnectionReadPlan,
  builtinConnectorCredentialConnectionFromRow,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
} from "./builtin-connector-credential-runtime.service";
import { builtinRuntimeValueColumns } from "./builtin-connector-runtime-values";
import { resolveBuiltinRuntimeConfiguration } from "./builtin-connector-runtime-configuration";
import type { ConnectorRuntimeAuthSelection } from "./connector-catalog-slug-source.service";
import { readCurrentCustomConnectorAuthRefs$ } from "./custom-connector-firewall-credentials.service";
import { resolveCustomConnectorNetworkAdmission$ } from "./custom-connector-network-authority.service";
import { CustomConnectorNetworkError } from "./custom-connector-network-error";
import {
  resolveCurrentCustomConnectorOAuth2AccessToken$,
  CustomConnectorOAuth2TokenRefreshError,
} from "./custom-connector-oauth2.service";
import { CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY } from "./custom-connector.service";
import { decryptStoredSecretValue } from "./crypto.utils";
import type { ConnectorMember } from "./member-connector-selection";

interface Selection extends ConnectorMember {
  connectorId: string;
  connectorSlug: string;
  snapshot: ConnectorRuntimeAuthSelection;
}

// Read only the selected account's routing fields and credential names until
// the method and destination have been authorized.
export const builtinProxyAccount$ = command(
  async ({ get }, selection: Selection, signal: AbortSignal) => {
    const plan = builtinConnectorCredentialConnectionReadPlan(selection);
    const [row] = await get(db$)
      .select({
        ...plan.columns,
        ...builtinRuntimeValueColumns(selection),
      })
      .from(connectors)
      .where(plan.condition)
      .limit(1);
    signal.throwIfAborted();
    if (!row || row.needsReconnect) {
      return null;
    }
    const loaded = builtinConnectorCredentialConnectionFromRow(selection, row);
    if (loaded.kind !== "ok") {
      return null;
    }
    const { connection } = loaded;
    const catalog = selection.snapshot.serverFirewalls;
    const source = catalog.getRuntimeFirewall(selection.connectorSlug);
    if (
      !source ||
      catalog.isMcp(selection.connectorSlug) ||
      catalog.getExecutionMetadata(selection.connectorSlug)?.billable
    ) {
      return { kind: "denied" as const };
    }
    const config = resolveBuiltinRuntimeConfiguration(
      connection.runtimeMethod,
      row,
      catalog,
    );
    if ("reason" in config) {
      return null;
    }
    const [firewall] = resolveFirewallBaseUrlVars([source], config.baseUrlVars);
    if (!firewall) {
      return null;
    }
    return {
      kind: "builtin" as const,
      firewall,
      config,
      connection,
      selection,
      secretNames: row.secretNames,
    };
  },
);

type BuiltinAccount = Extract<
  Awaited<ReturnType<typeof builtinProxyAccount$.write>>,
  { kind: "builtin" }
>;

export const builtinProxyCredentials$ = command(
  async (
    { set },
    account: BuiltinAccount,
    api: FirewallApi,
    {
      featureSwitchContext,
      canRefresh,
    }: { featureSwitchContext: FeatureSwitchContext; canRefresh: boolean },
    signal: AbortSignal,
  ) => {
    const { connection, selection, config } = account;
    const refs = extractFirewallTemplateReferences([api]);
    const bindings = config.runtimeBindings.filter((binding) => {
      return refs.secrets.includes(binding.envName);
    });
    if (
      bindings.length !== refs.secrets.length ||
      refs.vars.some((name) => {
        return !Object.hasOwn(config.vars, name);
      })
    ) {
      return null;
    }

    const access = connectorAuthMethodAccessMetadata(
      connection.runtimeMethod.method,
    );
    const remaining = connection.tokenExpiresAt
      ? connection.tokenExpiresAt.getTime() - nowDate().getTime()
      : Infinity;
    const expired = bindings.find(({ source }) => {
      return (
        source.kind === "connector-secret" &&
        connectorRefreshMetadataHasRefreshableSecret(access, source.name) &&
        (remaining <= 60_000 || !account.secretNames.includes(source.name))
      );
    });
    if (expired && canRefresh) {
      const refreshed = await set(
        refreshBuiltinConnectorCredentialAccess$,
        {
          connection,
          orgId: selection.orgId,
          userId: selection.userId,
          runtimeEnvironmentName: expired.envName,
          featureSwitchContext,
          persist: { markNeedsReconnectOnFailure: true },
        },
        signal,
      );
      signal.throwIfAborted();
      // Refresh can rotate several fields together. Read the committed revision
      // and authorize it again before resolving any of its bindings.
      return refreshed.kind === "ok"
        ? { kind: "reload" as const, externalId: connection.externalId }
        : null;
    }
    if (remaining <= 0) {
      return null;
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection,
        connectorUpdatedAt: connection.stateRevision,
        featureSwitchContext,
        valueRefs: bindings
          .filter((binding) => {
            return binding.source.kind === "connector-secret";
          })
          .map((binding) => {
            return binding.valueRef;
          }),
      },
      signal,
    );
    signal.throwIfAborted();
    const secrets: Record<string, string> = {};
    for (const { envName, valueRef, source } of bindings) {
      const value =
        source.kind === "platform-secret"
          ? optionalEnv(source.name)
          : values.get(valueRef);
      if (!value) {
        return null;
      }
      secrets[envName] = value;
    }
    return {
      kind: "ready" as const,
      secrets,
      vars: config.vars,
      credentials: Object.values(secrets),
    };
  },
);

interface CustomSelection extends ConnectorMember {
  customConnectorId: string;
  sourceId: string;
  definitionUpdatedAt: Date;
  accountUpdatedAt: Date;
}

export const customProxyCredentials$ = command(
  async (
    { set },
    selection: CustomSelection,
    api: FirewallApi,
    featureContext: FeatureSwitchContext,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, customConnectorId, sourceId, definitionUpdatedAt } =
      selection;
    const current = await set(readCurrentCustomConnectorAuthRefs$, selection);
    signal.throwIfAborted();
    if (current.kind !== "available" || !current.runtimeAvailable) {
      return null;
    }
    const secrets: Record<string, string> = {};
    const credentials: string[] = [];
    let reauthorize = false;
    for (const name of extractFirewallTemplateReferences([api]).secrets) {
      const ref = current.authRefs.find((field) => {
        return field.secretName === name;
      });
      if (!ref) {
        return null;
      }
      if (ref.kind === "variable") {
        if (!ref.value) {
          return null;
        }
        secrets[name] = ref.value;
        continue;
      }
      let encrypted = ref.encryptedValue;
      if (
        ref.key === CUSTOM_CONNECTOR_OAUTH_ACCESS_TOKEN_RUNTIME_KEY &&
        !encrypted
      ) {
        const result = await settle(
          set(
            resolveCurrentCustomConnectorOAuth2AccessToken$,
            {
              orgId,
              userId,
              customConnectorId,
              memberConnectorId: sourceId,
              featureContext,
            },
            signal,
          ),
          signal,
        );
        if (!result.ok) {
          if (result.error instanceof CustomConnectorOAuth2TokenRefreshError) {
            return null;
          }
          throw result.error;
        }
        if (result.value.kind !== "available") {
          return null;
        }
        // Permission can change during a refresh even if another request
        // persisted the token we ended up loading.
        reauthorize = result.value.status !== "current";
        encrypted = result.value.encryptedAccessToken;
      }
      if (!encrypted) {
        return null;
      }
      secrets[name] = await decryptStoredSecretValue(encrypted, featureContext);
      signal.throwIfAborted();
      credentials.push(secrets[name]);
    }
    const admitted = await settle(
      set(
        resolveCustomConnectorNetworkAdmission$,
        {
          orgId,
          connectorId: customConnectorId,
          definitionUpdatedAt,
        },
        signal,
      ),
      signal,
    );
    if (!admitted.ok) {
      if (admitted.error instanceof CustomConnectorNetworkError) {
        return null;
      }
      throw admitted.error;
    }
    return {
      kind: reauthorize ? ("reauthorize" as const) : ("ready" as const),
      secrets,
      vars: {},
      credentials,
    };
  },
);

import { command } from "ccstate";
import { toolAccessEnvironmentName } from "@okouai/connectors/connector-catalog/artifacts/v5";
import { nowDate } from "../../lib/time";
import {
  type BuiltinConnectorCredentialConnection,
  builtinConnectorCredentialRuntimeValueRef,
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
} from "./builtin-connector-credential-runtime.service";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import type { ToolOwner } from "./connector-tool-route";

function credentialBinding(connection: BuiltinConnectorCredentialConnection) {
  const { grant, access } = connection.runtimeMethod.method;
  if (
    connection.needsReconnect ||
    !connection.externalId ||
    grant.kind !== "auth-code" ||
    access.kind !== "refresh-token" ||
    grant.scopes?.some((scope) => {
      return (
        scope !== "https://www.googleapis.com/auth/userinfo.email" &&
        !connection.oauthScopes?.includes(scope)
      );
    })
  ) {
    return null;
  }
  return toolAccessEnvironmentName(access);
}

export const connectorToolCredential$ = command(
  async (
    { set },
    owner: ToolOwner & { connectionId: string },
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug, connectionId } = owner;
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      { connectorSlugs: [slug] },
      signal,
    );
    const args = {
      snapshot,
      orgId,
      userId,
      connectorSlug: slug,
      connectorId: connectionId,
    };
    let loaded = await set(loadBuiltinConnectorCredentialConnection$, args);
    signal.throwIfAborted();
    if (loaded.kind !== "ok") {
      return null;
    }
    const { connection } = loaded;
    const runtimeEnvironmentName = credentialBinding(connection);
    if (!runtimeEnvironmentName) {
      return null;
    }
    if (
      !connection.tokenExpiresAt ||
      connection.tokenExpiresAt.getTime() <= nowDate().getTime() + 60_000
    ) {
      const refreshed = await set(
        refreshBuiltinConnectorCredentialAccess$,
        {
          connection,
          orgId,
          userId,
          runtimeEnvironmentName,
          persist: { markNeedsReconnectOnFailure: true },
        },
        signal,
      );
      if (refreshed.kind !== "ok") {
        return null;
      }
      loaded = await set(loadBuiltinConnectorCredentialConnection$, args);
      signal.throwIfAborted();
      if (loaded.kind !== "ok") {
        return null;
      }
    }
    const current = loaded.connection;
    if (credentialBinding(current) !== runtimeEnvironmentName) {
      return null;
    }
    const ref = builtinConnectorCredentialRuntimeValueRef(
      current,
      runtimeEnvironmentName,
    );
    if (!ref) {
      return null;
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection: current,
        connectorUpdatedAt: current.stateRevision,
        valueRefs: [ref],
      },
      signal,
    );
    signal.throwIfAborted();
    const token = values.get(ref);
    return token
      ? {
          token,
          stateRevision: current.stateRevision,
          email: current.externalEmail,
        }
      : null;
  },
);

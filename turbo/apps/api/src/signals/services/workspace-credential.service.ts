import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { connectors } from "@okouai/db/runtime/connector";
import { db$ } from "../external/db";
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

function compatible(connection: BuiltinConnectorCredentialConnection) {
  const { grant, access } = connection.runtimeMethod.method;
  const scopes = connection.oauthScopes;
  return (
    !connection.needsReconnect &&
    Boolean(connection.externalId) &&
    grant.kind === "auth-code" &&
    access.kind === "refresh-token" &&
    Boolean(
      scopes &&
      grant.scopes?.every((scope) => {
        return scope.endsWith("/userinfo.email") || scopes.includes(scope);
      }),
    )
  );
}

// Activation only inspects credentials. It never refreshes, replaces an account
// or sets needsReconnect when the migration cannot prove compatibility.
export const canActivateWorkspaceGroup$ = command(
  async ({ get, set }, owner: ToolOwner, signal: AbortSignal) => {
    const { slug, orgId, userId } = owner;
    const accounts = await get(db$)
      .select({ id: connectors.id })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, orgId),
          eq(connectors.userId, userId),
          eq(connectors.connectorSlug, slug),
        ),
      );
    signal.throwIfAborted();
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      { connectorSlugs: [slug] },
      signal,
    );
    for (const { id } of accounts) {
      const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
        snapshot,
        orgId,
        userId,
        connectorSlug: slug,
        connectorId: id,
      });
      signal.throwIfAborted();
      if (loaded.kind !== "ok" || !compatible(loaded.connection)) {
        return false;
      }
      const { connection } = loaded;
      const { access } = connection.runtimeMethod.method;
      if (access.kind !== "refresh-token") {
        return false;
      }
      const { accessToken } = access.outputs;
      const { refreshToken } = access.inputs;
      if (!accessToken || !refreshToken) {
        return false;
      }
      const values = await set(
        loadBuiltinConnectorCredentialValues$,
        {
          connection,
          connectorUpdatedAt: connection.stateRevision,
          valueRefs: [accessToken, refreshToken],
        },
        signal,
      );
      signal.throwIfAborted();
      if (!values.get(accessToken) || !values.get(refreshToken)) {
        return false;
      }
    }
    return accounts.length > 0;
  },
);

export const workspaceCredential$ = command(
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
    if (loaded.kind !== "ok" || !compatible(loaded.connection)) {
      return null;
    }
    const { connection } = loaded;
    const { access, grant } = connection.runtimeMethod.method;
    if (access.kind !== "refresh-token" || grant.kind !== "auth-code") {
      return null;
    }
    const binding = Object.entries(access.envBindings ?? {}).find(
      ([, value]) => {
        return (
          (typeof value === "string" ? value : value.valueRef) ===
          access.outputs.accessToken
        );
      },
    );
    if (!binding) {
      return null;
    }
    const [runtimeEnvironmentName] = binding;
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
      if (loaded.kind !== "ok" || loaded.connection.needsReconnect) {
        return null;
      }
    }
    const current = loaded.connection;
    if (!compatible(current)) {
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

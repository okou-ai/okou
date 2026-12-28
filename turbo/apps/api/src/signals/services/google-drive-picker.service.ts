import type { GoogleDrivePickerSession } from "@okouai/api-contracts/contracts/google-drive-picker";
import { getConnectorAuthProviderRegistrationCapabilities } from "@okouai/connectors/auth-providers";
import { resolveConnectorAuthClient } from "@okouai/connectors/connector-auth-method";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { connectors } from "@okouai/db/runtime/connector";
import { command } from "ccstate";
import { and, desc, eq, inArray } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import {
  chatThreadNotFound,
  notConfigured,
  providerUnavailable,
  resourceUnavailable,
} from "../../lib/error";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import {
  chatGoogleDriveAccount$,
  driveTokenEnvironmentName,
  isDriveSlug,
  ownedGoogleDriveThreadContext$,
} from "./artifact-google-drive-authorization.service";
import {
  builtinConnectorCredentialRuntimeValueRef,
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
  type BuiltinConnectorCredentialConnection,
  type BuiltinConnectorCredentialRefreshResult,
} from "./builtin-connector-credential-runtime.service";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { DRIVE_MCP, workspaceMcpOnly } from "./google-workspace-access";
import { memberConnectorAccountAllowedSql } from "./member-connector-account-access";

const PICKER_TOKEN_VALIDITY_SKEW_MS = 60_000;
const PICKER_DRIVE_SCOPES = Object.freeze([
  "https://www.googleapis.com/auth/drive",
  "https://www.googleapis.com/auth/drive.readonly",
  "https://www.googleapis.com/auth/drive.file",
]);

interface PickerOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId?: string;
  readonly requestedConnectionId?: string;
}

interface ResolvedPickerAccount {
  readonly kind: "account";
  readonly connectorSlug: "google-drive" | typeof DRIVE_MCP;
  readonly connectionId: string;
  readonly authMethod: string;
}

type PickerAccount =
  | ResolvedPickerAccount
  | {
      readonly kind:
        | "connect"
        | "account-required"
        | "thread-not-found"
        | "selection-unavailable";
    };

type PickerSessionResponse =
  | { readonly status: 200; readonly body: GoogleDrivePickerSession }
  | ReturnType<typeof chatThreadNotFound>
  | ReturnType<typeof notConfigured>
  | ReturnType<typeof providerUnavailable>
  | ReturnType<typeof resourceUnavailable>;

function pickerSlugs(allowDriveMcp: boolean) {
  return allowDriveMcp ? ["google-drive", DRIVE_MCP] : ["google-drive"];
}

const effectivePickerAccount$ = command(
  async (
    { get, set },
    owner: PickerOwner & {
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PickerAccount> => {
    let currentConnectionId: string | undefined;
    if (owner.chatThreadId) {
      const thread = {
        orgId: owner.orgId,
        userId: owner.userId,
        threadId: owner.chatThreadId,
        featureSwitchContext: owner.featureSwitchContext,
      };
      if (!(await set(ownedGoogleDriveThreadContext$, thread, signal))) {
        return { kind: "thread-not-found" };
      }
      if (!owner.requestedConnectionId) {
        const current = await set(chatGoogleDriveAccount$, thread, signal);
        if (current.type === "resolved") {
          currentConnectionId = current.connectorId;
        }
      }
    }
    const connectionId = owner.requestedConnectionId ?? currentConnectionId;
    const allowDriveMcp = workspaceMcpOnly(
      owner.featureSwitchContext,
      DRIVE_MCP,
    );
    const [account, other] = await get(db$)
      .select({
        connectionId: connectors.id,
        connectorSlug: connectors.connectorSlug,
        authMethod: connectors.authMethod,
        isDefault: connectors.isDefault,
        allowed: memberConnectorAccountAllowedSql(),
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.orgId, owner.orgId),
          eq(connectors.userId, owner.userId),
          inArray(connectors.connectorSlug, pickerSlugs(allowDriveMcp)),
          connectionId ? eq(connectors.id, connectionId) : undefined,
        ),
      )
      .orderBy(desc(connectors.isDefault))
      // Each connector has its own default. Two defaults require a choice.
      .limit(2);
    signal.throwIfAborted();
    if (owner.requestedConnectionId && !account?.allowed) {
      return { kind: "selection-unavailable" };
    }
    if (!account) {
      return { kind: currentConnectionId ? "account-required" : "connect" };
    }
    if (!isDriveSlug(account.connectorSlug)) {
      return { kind: "selection-unavailable" };
    }
    if (
      !owner.requestedConnectionId &&
      (!account.allowed ||
        other?.isDefault ||
        (owner.chatThreadId ? !currentConnectionId : !account.isDefault))
    ) {
      return { kind: "account-required" };
    }
    return {
      kind: "account",
      connectionId: account.connectionId,
      connectorSlug: account.connectorSlug,
      authMethod: account.authMethod,
    };
  },
);

function pickerConnectionCompatibility(
  connection: BuiltinConnectorCredentialConnection,
  clientId: string,
): "compatible" | "authorize" | "configuration-unavailable" {
  const { method } = connection.runtimeMethod;
  if (
    connection.needsReconnect ||
    method.grant.kind !== "auth-code" ||
    method.access.kind !== "refresh-token" ||
    !connection.oauthScopes?.some((scope) => {
      return PICKER_DRIVE_SCOPES.includes(scope);
    }) ||
    method.client?.clientRegistration !== "static" ||
    method.client.clientType !== "confidential"
  ) {
    return "authorize";
  }
  const client = resolveConnectorAuthClient(method.client, optionalEnv);
  if (!client) {
    return "configuration-unavailable";
  }
  return client.clientId === clientId ? "compatible" : "authorize";
}

function usablePickerExpiry(expiresAt: Date | null): expiresAt is Date {
  return (
    expiresAt !== null &&
    expiresAt.getTime() > now() + PICKER_TOKEN_VALIDITY_SKEW_MS
  );
}

const loadPickerConnection$ = command(
  async (
    { set },
    args: PickerOwner & {
      readonly connectionId: string;
      readonly connectorSlug: string;
    },
    signal: AbortSignal,
  ) => {
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      { connectorSlugs: [args.connectorSlug] },
      signal,
    );
    const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
      orgId: args.orgId,
      userId: args.userId,
      connectorSlug: args.connectorSlug,
      connectorId: args.connectionId,
      snapshot,
    });
    signal.throwIfAborted();
    return loaded;
  },
);

const readPickerAccessToken$ = command(
  async (
    { set },
    args: {
      readonly connection: BuiltinConnectorCredentialConnection;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ) => {
    const valueRef = builtinConnectorCredentialRuntimeValueRef(
      args.connection,
      driveTokenEnvironmentName(args.connection.connectorSlug),
    );
    if (!valueRef) {
      return undefined;
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        ...args,
        connectorUpdatedAt: args.connection.stateRevision,
        valueRefs: [valueRef],
      },
      signal,
    );
    return values.get(valueRef);
  },
);

type PickerCredentialResult =
  | {
      readonly kind: "ok";
      readonly connection: BuiltinConnectorCredentialConnection;
      readonly accessToken: string;
    }
  | Exclude<BuiltinConnectorCredentialRefreshResult, { readonly kind: "ok" }>;

const readOrRefreshPickerCredential$ = command(
  async (
    { set },
    args: PickerOwner & {
      readonly connection: BuiltinConnectorCredentialConnection;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PickerCredentialResult> => {
    if (usablePickerExpiry(args.connection.tokenExpiresAt)) {
      const accessToken = await set(readPickerAccessToken$, args, signal);
      if (accessToken) {
        return { kind: "ok", connection: args.connection, accessToken };
      }
    }
    const refreshed = await set(
      refreshBuiltinConnectorCredentialAccess$,
      {
        ...args,
        runtimeEnvironmentName: driveTokenEnvironmentName(
          args.connection.connectorSlug,
        ),
        persist: {},
      },
      signal,
    );
    if (refreshed.kind !== "ok") {
      return refreshed;
    }
    if (!usablePickerExpiry(refreshed.tokenExpiresAt)) {
      return { kind: "invalid-output" };
    }
    const persisted = await set(
      loadPickerConnection$,
      {
        ...args,
        connectionId: args.connection.connectorId,
        connectorSlug: args.connection.connectorSlug,
      },
      signal,
    );
    if (
      persisted.kind !== "ok" ||
      persisted.connection.tokenExpiresAt?.getTime() !==
        refreshed.tokenExpiresAt.getTime()
    ) {
      return { kind: "connection-changed" };
    }
    // Only publish the persisted token at its exact revision, not an obsolete refresh result.
    const accessToken = await set(
      readPickerAccessToken$,
      {
        connection: persisted.connection,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    if (!accessToken || accessToken !== refreshed.accessToken) {
      return { kind: "connection-changed" };
    }
    return { kind: "ok", connection: persisted.connection, accessToken };
  },
);

const publishedPickerCredential$ = command(
  async (
    { set },
    args: PickerOwner & {
      readonly connection: BuiltinConnectorCredentialConnection;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<Extract<
    PickerCredentialResult,
    { readonly kind: "ok" }
  > | null> => {
    const published = await set(
      loadPickerConnection$,
      {
        ...args,
        connectionId: args.connection.connectorId,
        connectorSlug: args.connection.connectorSlug,
      },
      signal,
    );
    if (
      published.kind !== "ok" ||
      published.connection.needsReconnect ||
      published.connection.access.authMethodId !==
        args.connection.access.authMethodId ||
      published.connection.storageVersion !== args.connection.storageVersion ||
      published.connection.externalId !== args.connection.externalId ||
      !usablePickerExpiry(published.connection.tokenExpiresAt)
    ) {
      return null;
    }
    const accessToken = await set(
      readPickerAccessToken$,
      {
        connection: published.connection,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    return accessToken
      ? { kind: "ok", connection: published.connection, accessToken }
      : null;
  },
);

const admitPickerSession$ = command(
  async (
    { set },
    args: PickerOwner & {
      readonly clientId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly account: ResolvedPickerAccount;
      readonly credential: Extract<
        PickerCredentialResult,
        { readonly kind: "ok" }
      >;
    },
    signal: AbortSignal,
  ): Promise<PickerSessionResponse> => {
    const owner = {
      orgId: args.orgId,
      userId: args.userId,
      chatThreadId: args.chatThreadId,
      requestedConnectionId: args.requestedConnectionId,
      featureSwitchContext:
        args.account.connectorSlug === DRIVE_MCP
          ? await set(
              loadUserFeatureSwitchContext$,
              args.orgId,
              args.userId,
              signal,
            )
          : args.featureSwitchContext,
    };
    const currentConnection = await set(
      loadPickerConnection$,
      { ...owner, ...args.account },
      signal,
    );
    const currentAccount = await set(effectivePickerAccount$, owner, signal);
    if (
      currentAccount.kind !== "account" ||
      currentAccount.connectionId !== args.account.connectionId ||
      currentAccount.connectorSlug !== args.account.connectorSlug ||
      currentAccount.authMethod !== args.account.authMethod ||
      currentConnection.kind !== "ok" ||
      currentConnection.connection.stateRevision !==
        args.credential.connection.stateRevision
    ) {
      return resourceUnavailable("Google Drive account is unavailable");
    }
    const compatibility = pickerConnectionCompatibility(
      currentConnection.connection,
      args.clientId,
    );
    if (compatibility === "configuration-unavailable") {
      return notConfigured("Google Drive OAuth is not configured");
    }
    const expiresAt = currentConnection.connection.tokenExpiresAt;
    if (compatibility !== "compatible" || !usablePickerExpiry(expiresAt)) {
      return {
        status: 200,
        body: {
          kind: "authorize",
          connectionId: args.account.connectionId,
          authMethod: args.account.authMethod,
        },
      };
    }
    return {
      status: 200,
      body: {
        kind: "ready",
        connectionId: args.account.connectionId,
        accessToken: args.credential.accessToken,
        expiresAt: expiresAt.toISOString(),
      },
    };
  },
);

export const prepareGoogleDrivePickerSession$ = command(
  async (
    { set },
    args: PickerOwner & {
      readonly clientId: string;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<PickerSessionResponse> => {
    const account = await set(effectivePickerAccount$, args, signal);
    if (account.kind === "thread-not-found") {
      return chatThreadNotFound();
    }
    if (account.kind === "selection-unavailable") {
      return resourceUnavailable("Google Drive account is unavailable");
    }
    if (account.kind !== "account") {
      return { status: 200, body: { kind: account.kind } };
    }
    const authorize: PickerSessionResponse = {
      status: 200,
      body: {
        kind: "authorize",
        connectionId: account.connectionId,
        authMethod: account.authMethod,
      },
    };
    const loaded = await set(
      loadPickerConnection$,
      { ...args, ...account },
      signal,
    );
    if (loaded.kind !== "ok") {
      // Configuration filtering can remove the runtime method before credential loading.
      const registration =
        getConnectorAuthProviderRegistrationCapabilities().find((candidate) => {
          return (
            candidate.connectorSlug === account.connectorSlug &&
            candidate.authMethodId === account.authMethod
          );
        });
      if (
        loaded.kind === "unavailable" &&
        registration?.requiredConfigurationNames.some((name) => {
          return !optionalEnv(name);
        })
      ) {
        return notConfigured("Google Drive OAuth is not configured");
      }
      return authorize;
    }
    const compatibility = pickerConnectionCompatibility(
      loaded.connection,
      args.clientId,
    );
    if (compatibility === "configuration-unavailable") {
      return notConfigured("Google Drive OAuth is not configured");
    }
    if (compatibility !== "compatible") {
      return authorize;
    }
    const credential = await set(
      readOrRefreshPickerCredential$,
      { ...args, connection: loaded.connection },
      signal,
    );
    switch (credential.kind) {
      case "configuration-unavailable": {
        return notConfigured("Google Drive OAuth is not configured");
      }
      case "provider-failed": {
        return providerUnavailable(
          "Google Drive authorization is temporarily unavailable",
        );
      }
      case "connection-changed": {
        // A competing refresh may have won publication. Read its persisted token once;
        // never retry the provider or use this request's losing refresh output.
        const published = await set(
          publishedPickerCredential$,
          { ...args, connection: loaded.connection },
          signal,
        );
        return published
          ? await set(
              admitPickerSession$,
              { ...args, account, credential: published },
              signal,
            )
          : resourceUnavailable("Google Drive account is unavailable");
      }
      case "ok": {
        return await set(
          admitPickerSession$,
          { ...args, account, credential },
          signal,
        );
      }
      default: {
        return authorize;
      }
    }
  },
);

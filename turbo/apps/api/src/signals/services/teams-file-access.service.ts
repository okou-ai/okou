import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { command } from "ccstate";
import { and, eq, isNull, or } from "drizzle-orm";

import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { permissionGrantsToFirewallPolicies } from "@okouai/connectors/firewall-metadata/policy";
import { teamsFileAccount } from "./teams-custom-connector.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { customConnectorInternalName } from "./custom-connector.service";
import { teamsFilePermissionBundle } from "./custom-connector-permission-bundle.service";
import { decryptStoredSecretValue } from "./crypto.utils";
import { settle } from "../utils";
import {
  CustomConnectorOAuth2TokenRefreshError,
  resolveCurrentCustomConnectorOAuth2AccessToken$,
} from "./custom-connector-oauth2.service";
import { networkPolicyForFirewallPolicy } from "./firewall-network-policy.service";
import {
  TEAMS_FILES_PREFIX,
  TEAMS_FILES_PERMISSION,
} from "./teams-file-connector";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import type { TeamsGraphFileAccess } from "../external/teams-bot-client";
import {
  builtinConnectorCredentialRuntimeValueRef,
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
} from "./builtin-connector-credential-runtime.service";
import {
  chatConnectorExecutionFromRows,
  chatConnectorExecutionReadPlan,
  type ChatConnectorExecutionOwner,
} from "./chat-connector-execution";
import { readConnectorRuntimeAuthSelection$ } from "./connector-catalog-slug-source.service";
import { readActiveNetworkPolicyRefreshes$ } from "./connector-network-policy-refresh.service";
import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
  memberConnectorRuleColumns,
} from "./member-connector-selection";

const managedFileAccess$ = command(
  async (
    { get, set },
    owner: ChatConnectorExecutionOwner,
    objectId: string,
    featureContext: FeatureSwitchContext,
    signal: AbortSignal,
  ): Promise<TeamsGraphFileAccess | null> => {
    const db = get(db$);
    // Managed Teams grants have one account per member. Check the active identity,
    // Chat selection and member permissions against the same database snapshot.
    const files = teamsFileAccount(owner, objectId);
    const chat = chatConnectorExecutionReadPlan(owner).as("file_accounts");
    const rows = await db
      .select({
        connectionId: files.connectionId,
        customConnectorId: files.customConnectorId,
        rule: memberConnectorRuleColumns,
      })
      .from(files)
      .innerJoin(
        chat,
        and(
          eq(chat.connectionId, files.connectionId),
          eq(chat.enabled, true),
          or(
            isNull(chat.selectedConnectionId),
            eq(chat.selectedConnectionId, files.connectionId),
          ),
        ),
      )
      .leftJoin(
        connectorPermissionGrants,
        and(
          activeMemberConnectorPermissionCondition(owner, nowDate()),
          eq(
            connectorPermissionGrants.customConnectorId,
            files.customConnectorId,
          ),
        ),
      );
    signal.throwIfAborted();
    const account = rows[0];
    if (!account) {
      return null;
    }
    const { customConnectorId, connectionId } = account;
    const bundle = teamsFilePermissionBundle();
    const name = customConnectorInternalName(customConnectorId);
    const rules = rows.flatMap(({ rule }) => {
      return rule ? [{ ...rule, connectorSlug: name }] : [];
    });
    const overlay = permissionGrantsToFirewallPolicies(rules)?.[name];
    const policy = networkPolicyForFirewallPolicy([...bundle.permissionNames], {
      policies: {
        ...bundle.defaultPolicies,
        ...overlay?.policies,
      },
      unknownPolicy: "deny",
    });
    if (!policy.allow.includes(TEAMS_FILES_PERMISSION)) {
      return null;
    }
    const result = await settle(
      set(
        resolveCurrentCustomConnectorOAuth2AccessToken$,
        {
          orgId: owner.orgId,
          userId: owner.userId,
          customConnectorId,
          memberConnectorId: connectionId,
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
    const token = result.value;
    if (token.kind !== "available") {
      return null;
    }
    const accessToken = await decryptStoredSecretValue(
      token.encryptedAccessToken,
      featureContext,
    );
    signal.throwIfAborted();
    return {
      accessToken,
      policy,
      firewall: {
        name,
        apis: [
          {
            base: TEAMS_FILES_PREFIX,
            auth: {},
            permissions: [...bundle.permissions],
          },
        ],
      },
    };
  },
);

const connectorSlug = "microsoft-365";
const runtimeEnvironmentName = "MICROSOFT_365_TOKEN";

const standaloneFileAccess$ = command(
  async (
    { get, set },
    owner: ChatConnectorExecutionOwner,
    aadObjectId: string,
    signal: AbortSignal,
  ): Promise<TeamsGraphFileAccess | null> => {
    const db = get(db$);
    const rows = await db
      .select()
      .from(
        chatConnectorExecutionReadPlan(owner, connectorSlug).as(
          "file_accounts",
        ),
      );
    signal.throwIfAborted();
    const [account] = chatConnectorExecutionFromRows(rows).selections;
    const pinned = rows[0]?.selectedConnectionId;
    if (!account || (pinned && pinned !== account.connectionId)) {
      return null;
    }
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      {
        connectorSlugs: [connectorSlug],
        firewallConnectorSlugs: [connectorSlug],
      },
      signal,
    );
    const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
      orgId: owner.orgId,
      userId: owner.userId,
      connectorId: account.connectionId,
      connectorSlug,
      snapshot,
    });
    signal.throwIfAborted();
    if (
      loaded.kind !== "ok" ||
      loaded.connection.needsReconnect ||
      loaded.connection.runtimeMethod.authMethodId !== "oauth" ||
      loaded.connection.externalId !== aadObjectId
    ) {
      return null;
    }

    const memberRules = await db
      .select(memberConnectorPermissionColumns())
      .from(connectorPermissionGrants)
      .where(
        and(
          activeMemberConnectorPermissionCondition(owner, nowDate()),
          eq(connectorPermissionGrants.connectorSlug, connectorSlug),
        ),
      );
    signal.throwIfAborted();
    const [permissions] = await set(readActiveNetworkPolicyRefreshes$, {
      connectorSlugs: [connectorSlug],
      snapshot,
      memberRules,
    });
    signal.throwIfAborted();
    const firewall = snapshot.serverFirewalls.getRuntimeFirewall(connectorSlug);
    const policy = permissions?.networkPolicy;
    // /shares can address either a OneDrive file or a SharePoint library.
    if (
      !firewall ||
      !policy?.allow.includes("Files.ReadWrite.All") ||
      !policy.allow.includes("Sites.ReadWrite.All")
    ) {
      return null;
    }

    const { connection } = loaded;
    if (
      !connection.tokenExpiresAt ||
      connection.tokenExpiresAt.getTime() <= nowDate().getTime() + 60_000
    ) {
      const refreshed = await set(
        refreshBuiltinConnectorCredentialAccess$,
        {
          connection,
          orgId: owner.orgId,
          userId: owner.userId,
          runtimeEnvironmentName,
          persist: { markNeedsReconnectOnFailure: true },
        },
        signal,
      );
      return refreshed.kind === "ok"
        ? { accessToken: refreshed.accessToken, firewall, policy }
        : null;
    }
    const ref = builtinConnectorCredentialRuntimeValueRef(
      connection,
      runtimeEnvironmentName,
    );
    if (!ref) {
      return null;
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection,
        connectorUpdatedAt: connection.stateRevision,
        valueRefs: [ref],
      },
      signal,
    );
    const accessToken = values.get(ref);
    return accessToken ? { accessToken, firewall, policy } : null;
  },
);

/** During rollout each member has exactly one credential path. */
export const teamsGraphFileAccess$ = command(
  async (
    { set },
    owner: ChatConnectorExecutionOwner,
    aadObjectId: string | null,
    signal: AbortSignal,
  ): Promise<TeamsGraphFileAccess | null> => {
    if (!aadObjectId) {
      return null;
    }
    const features = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    if (isFeatureEnabled(FeatureSwitchKey.TeamsFileConnector, features)) {
      return await set(
        managedFileAccess$,
        owner,
        aadObjectId,
        features,
        signal,
      );
    }
    return set(standaloneFileAccess$, owner, aadObjectId, signal);
  },
);

import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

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
} from "./member-connector-selection";

const connectorSlug = "microsoft-365";
const runtimeEnvironmentName = "MICROSOFT_365_TOKEN";

/** Teams and Microsoft 365 independently verify the directory object via /me. */
export const teamsGraphFileAccess$ = command(
  async (
    { get, set },
    owner: ChatConnectorExecutionOwner,
    aadObjectId: string | null,
    signal: AbortSignal,
  ): Promise<TeamsGraphFileAccess | null> => {
    if (!aadObjectId) {
      return null;
    }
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

import { chatConnectorAccessContract } from "@okouai/api-contracts/client/chat-connector-access";
import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import { connectorPermissionsContract } from "@okouai/api-contracts/client/connector-permissions";
import { customConnectorByIdContract } from "@okouai/api-contracts/client/custom-connectors";
import type { MemberConnectorOverviewEntry } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  UNKNOWN_PERMISSION_GRANT,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-contracts";
import { expandFirewallMetadataDefaultPolicy } from "@okouai/connectors/firewall-metadata/policy";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { invalidateRemoteDeviceDirectory$ } from "../remote-devices.ts";

async function permissionDefaults(
  client: ApiClientFactory,
  { target, hasPermissions }: MemberConnectorOverviewEntry,
  signal: AbortSignal,
) {
  if (target.kind === "custom") {
    const result = await accept(
      client(customConnectorByIdContract).permissions({
        fetchOptions: { signal },
        params: { id: target.customConnectorId },
      }),
      [200, 404],
      signal,
    );
    return result.status === 200 ? result.body : null;
  }
  if (!hasPermissions) {
    return null;
  }
  const {
    body: { permissions: metadata },
  } = await accept(
    client(connectorCatalogContract).permissions({
      fetchOptions: { signal },
      params: { connectorSlug: target.connectorSlug },
    }),
    [200],
    signal,
  );
  const defaults = expandFirewallMetadataDefaultPolicy(metadata);
  return {
    permissions: [
      ...metadata.permissions,
      { name: UNKNOWN_PERMISSION_GRANT, description: undefined },
    ],
    defaultPolicies: {
      ...defaults.policies,
      [UNKNOWN_PERMISSION_GRANT]: defaults.unknownPolicy,
    },
  };
}

async function readRules(
  client: ApiClientFactory,
  entry: MemberConnectorOverviewEntry,
  signal: AbortSignal,
) {
  const defaults = await permissionDefaults(client, entry, signal);
  if (!defaults) {
    return null;
  }
  const { body } = await accept(
    client(connectorPermissionsContract).get({
      fetchOptions: { signal },
      query: entry.target,
    }),
    [200],
    signal,
  );
  const grants = new Map(
    body.grants.map((grant) => {
      return [grant.permission, grant] as const;
    }),
  );
  const policies: Readonly<Record<string, FirewallPolicyValue | undefined>> =
    defaults.defaultPolicies;
  return defaults.permissions.map(({ name, description }) => {
    return {
      name,
      description,
      grant: grants.get(name),
      defaultAction: policies[name],
    };
  });
}

export const readPermissionDetails$ = command(
  async ({ get }, entry: MemberConnectorOverviewEntry, signal: AbortSignal) => {
    const client = get(apiClient$);
    const [policies, rules] = await Promise.all([
      accept(
        client(chatConnectorAccessContract).accountPolicies({
          fetchOptions: { signal },
          query: entry.target,
        }),
        [200],
        signal,
      ),
      readRules(client, entry, signal),
    ]);
    signal.throwIfAborted();
    return { accounts: policies.body, rules };
  },
);

const reload$ = state(0);
export const reloadAuditPermissions$ = command(({ set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
  set(invalidateRemoteDeviceDirectory$);
});

// The member overview is independent of chat overrides and the paginated audit log.
// Only an expanded row needs account expiry times and the full permission catalog.
export const auditPermissionConnectors$ = computed(async (get) => {
  get(reload$);
  if (!get(authenticatedSessionKey$)) {
    return null;
  }
  const client = get(apiClient$);
  const { body } = await accept(
    client(chatConnectorAccessContract).memberOverview({
      query: {},
    }),
    [200],
  );
  return body.flatMap((entry) => {
    const accounts = entry.accounts.filter((account) => {
      return account.enabled;
    });
    return accounts.length ? [{ ...entry, accounts }] : [];
  });
});
const query$ = state("");
export const auditPermissionQuery$ = computed((get) => {
  return get(query$);
});
export const setAuditPermissionQuery$ = command(({ set }, query: string) => {
  set(query$, query);
});

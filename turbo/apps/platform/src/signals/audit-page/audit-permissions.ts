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
import { command, computed, state, type Computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import {
  invalidateRemoteDeviceDirectory$,
  subscribeRemoteDevicesChanged$,
} from "../remote-devices.ts";
import { onRef } from "../utils.ts";

async function permissionDefaults(
  client: ApiClientFactory,
  { target, hasPermissions }: MemberConnectorOverviewEntry,
  signal: AbortSignal,
) {
  if (target.kind === "custom") {
    const result = await accept(
      client(customConnectorByIdContract).permissions({
        params: { id: target.customConnectorId },
        fetchOptions: { signal },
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
      params: { connectorSlug: target.connectorSlug },
      fetchOptions: { signal },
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
      query: entry.target,
      fetchOptions: { signal },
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

async function readDetails(
  client: ApiClientFactory,
  entry: MemberConnectorOverviewEntry,
  signal: AbortSignal,
) {
  const [policies, rules] = await Promise.all([
    accept(
      client(chatConnectorAccessContract).accountPolicies({
        query: entry.target,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    ),
    readRules(client, entry, signal),
  ]);
  return { accounts: policies.body, rules };
}

const revision$ = state(0);
const invalidateConnectors$ = command(({ set }) => {
  set(revision$, (value) => {
    return value + 1;
  });
});

export const retryAuditPermissions$ = command(({ set }) => {
  set(invalidateConnectors$);
  set(invalidateRemoteDeviceDirectory$);
});

// The member overview is independent of chat overrides and the paginated audit log.
// Only an expanded row needs account expiry times and the full permission catalog.
function permissionRequests(signal: AbortSignal) {
  return async (
    client: ApiClientFactory,
  ): Promise<AuditPermissionConnector[]> => {
    const { body } = await accept(
      client(chatConnectorAccessContract).memberOverview({
        query: {},
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    return body.flatMap((entry) => {
      const accounts = entry.accounts.filter((account) => {
        return account.enabled;
      });
      if (!accounts.length) {
        return [];
      }
      const details = () => {
        return readDetails(client, entry, signal);
      };
      return [
        {
          ...entry,
          accounts,
          details$: computed(details),
        },
      ];
    });
  };
}

const requests$ = state<ReturnType<typeof permissionRequests> | null>(null);
export const auditPermissionConnectors$ = computed(async (get) => {
  get(revision$);
  const requests = get(requests$);
  return requests && get(authenticatedSessionKey$)
    ? await requests(get(apiClient$))
    : null;
});

// The tab's search narrows the rows already loaded and clears when the tab
// unmounts, so it never hides rows on a later visit.
const query$ = state("");
export const auditPermissionQuery$ = computed((get) => {
  return get(query$);
});
export const setAuditPermissionQuery$ = command(({ set }, query: string) => {
  set(query$, query);
});

export interface AuditPermissionConnector extends MemberConnectorOverviewEntry {
  readonly details$: Computed<ReturnType<typeof readDetails>>;
}

export const mountAuditPermissions$ = onRef(
  command(({ set }, _element: HTMLElement, signal: AbortSignal) => {
    set(requests$, () => {
      return permissionRequests(signal);
    });
    signal.addEventListener(
      "abort",
      () => {
        set(requests$, null);
        set(query$, "");
      },
      { once: true },
    );
    set(invalidateRemoteDeviceDirectory$);
    set(subscribeRemoteDevicesChanged$, signal);
    for (const topic of [
      "connector:changed",
      "connectorAccountAccessChanged",
      "connectorPermissionUpdated",
    ]) {
      set(
        setAblyInvalidationLoop$,
        { scope: "member", topic, invalidations: [invalidateConnectors$] },
        signal,
      );
    }
  }),
);

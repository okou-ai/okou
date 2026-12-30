import {
  connectorAccountsContract,
  type ConnectorAccountProxyBody,
} from "@okouai/api-contracts/contracts/connector-accounts";
import {
  matchFirewallBaseUrl,
  isFirewallRequestAllowedByPolicy,
} from "@okouai/connectors/firewall-rule-matcher";
import { hasUnsafeFirewallPath } from "@okouai/connectors/firewall-types";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import {
  badRequestMessage,
  httpError,
  notFound,
  resourceUnavailable,
} from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { sendConnectorApiRequest } from "../external/connector-api-proxy";
import { db$ } from "../external/db";
import {
  builtinConnectorCredentialRuntimeValueRef,
  loadBuiltinConnectorCredentialConnection$,
  loadBuiltinConnectorCredentialValues$,
  refreshBuiltinConnectorCredentialAccess$,
  type BuiltinConnectorCredentialConnection,
} from "../services/builtin-connector-credential-runtime.service";
import {
  readConnectorRuntimeAuthSelection$,
  type ConnectorRuntimeAuthSelection,
} from "../services/connector-catalog-slug-source.service";
import { readActiveNetworkPolicyRefreshes$ } from "../services/connector-network-policy-refresh.service";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
} from "../services/member-connector-selection";
import { settle } from "../utils";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const providers = {
  github: { base: "https://api.github.com", token: "GITHUB_TOKEN" },
  slack: { base: "https://slack.com/api", token: "SLACK_TOKEN" },
} as const;

function providerUrl({
  connectorSlug,
  method,
  path,
  body,
}: ConnectorAccountProxyBody) {
  const { base } = providers[connectorSlug];
  const raw = base + path;
  if (
    (method === "GET" && body !== undefined) ||
    path.startsWith("//") ||
    path.includes("#") ||
    hasUnsafeFirewallPath(path.split("?", 1)[0]!, "request") ||
    !matchFirewallBaseUrl(raw, base)
  ) {
    return null;
  }

  const url = new URL(raw);
  for (const key of ["token", "access_token", "authorization"]) {
    if (
      url.searchParams.has(key) ||
      (body && typeof body === "object" && Object.hasOwn(body, key))
    ) {
      return null;
    }
  }
  return url;
}

const allowed$ = command(
  async (
    { get, set },
    snapshot: ConnectorRuntimeAuthSelection,
    { connectorSlug, method }: ConnectorAccountProxyBody,
    url: URL,
    signal: AbortSignal,
  ) => {
    const firewall = snapshot.serverFirewalls.getRuntimeFirewall(connectorSlug);
    const { base, token } = providers[connectorSlug];
    const api = firewall?.apis.find((candidate) => {
      return candidate.base === base;
    });
    if (
      !firewall ||
      api?.auth.headers?.Authorization !== `Bearer \${{ secrets.${token} }}`
    ) {
      return false;
    }

    const owner = get(organizationAuthContext$);
    const memberRules = await get(db$)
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
    return isFirewallRequestAllowedByPolicy({
      firewall,
      policy: permissions?.networkPolicy,
      method,
      url: url.href,
      base,
    });
  },
);

const accessToken$ = command(
  async (
    { get, set },
    connection: BuiltinConnectorCredentialConnection,
    runtimeEnvironmentName: string,
    signal: AbortSignal,
  ) => {
    const ref = builtinConnectorCredentialRuntimeValueRef(
      connection,
      runtimeEnvironmentName,
    );
    if (!ref) {
      return null;
    }
    const featureSwitchContext = await get(features$);
    signal.throwIfAborted();
    if (connection.tokenExpiresAt) {
      const remaining =
        connection.tokenExpiresAt.getTime() - nowDate().getTime();
      if (
        remaining <= 60_000 &&
        connection.runtimeMethod.method.access.kind === "refresh-token"
      ) {
        const { orgId, userId } = get(organizationAuthContext$);
        const refreshed = await set(
          refreshBuiltinConnectorCredentialAccess$,
          {
            connection,
            orgId,
            userId,
            runtimeEnvironmentName,
            featureSwitchContext,
            persist: { markNeedsReconnectOnFailure: true },
          },
          signal,
        );
        return refreshed.kind === "ok" ? refreshed.accessToken : null;
      }
      if (remaining <= 0) {
        return null;
      }
    }

    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection,
        connectorUpdatedAt: connection.stateRevision,
        valueRefs: [ref],
        featureSwitchContext,
      },
      signal,
    );
    return values.get(ref);
  },
);

const route = connectorAccountsContract.proxy;
const proxy$ = command(
  async ({ get, set }, rootSignal: AbortSignal): Promise<unknown> => {
    const request = get(request$);
    const signal = AbortSignal.any([rootSignal, request.raw.signal]);
    const features = await get(features$);
    signal.throwIfAborted();
    if (!isFeatureEnabled(FeatureSwitchKey.ConnectorApiProxy, features)) {
      return notFound("Not found");
    }
    if (
      request.header("content-type")?.split(";", 1)[0]?.trim().toLowerCase() !==
      "application/json"
    ) {
      return badRequestMessage("Expected application/json");
    }
    const parsed = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!parsed.ok) {
      return parsed.response;
    }
    const url = providerUrl(parsed.data);
    if (!url) {
      return badRequestMessage("Invalid connector API request");
    }

    const { connectorSlug } = parsed.data;
    const { connectionId } = get(pathParamsOf(route));
    const { orgId, userId } = get(organizationAuthContext$);
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      {
        connectorSlugs: [connectorSlug],
        firewallConnectorSlugs: [connectorSlug],
      },
      signal,
    );
    const loaded = await set(loadBuiltinConnectorCredentialConnection$, {
      orgId,
      userId,
      connectorId: connectionId,
      connectorSlug,
      snapshot,
    });
    signal.throwIfAborted();
    if (loaded.kind !== "ok" || loaded.connection.needsReconnect) {
      return notFound("Connector account not found");
    }
    if (!(await set(allowed$, snapshot, parsed.data, url, signal))) {
      return resourceUnavailable("Connector permission required");
    }

    const token = await set(
      accessToken$,
      loaded.connection,
      providers[connectorSlug].token,
      signal,
    );
    signal.throwIfAborted();
    if (!token) {
      return notFound("Connector account unavailable");
    }
    const result = await settle(
      sendConnectorApiRequest(url, parsed.data, token, signal),
      signal,
    );
    return result.ok
      ? result.value
      : httpError(502, "PROVIDER_UNAVAILABLE", "Connector API request failed");
  },
);

export const connectorAccountProxy$ = authRoute(
  {
    requireOrganization: true,
    accept: ["session", "pat"],
    missingOrganizationStatus: 401,
  },
  proxy$,
);

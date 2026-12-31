import {
  connectorAccountsContract,
  type ConnectorAccountProxyBody,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { isSensitiveAwsDiagnosticQueryKey } from "@okouai/connectors/firewall-expander";
import {
  matchCredentialedFirewallRequest,
  rawPathFromUrl,
} from "@okouai/connectors/firewall-rule-matcher";
import type { FirewallApi } from "@okouai/connectors/firewall-types";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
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
import { now, nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import {
  awsRequestContext,
  connectorRequestHeaders,
  prepareConnectorApiRequest,
  sendConnectorApiRequest,
} from "../external/connector-api-proxy";
import { db$ } from "../external/db";
import { resolveTemplates } from "../services/agent-webhook-firewall-auth.service";
import { readConnectorRuntimeAuthSelection$ } from "../services/connector-catalog-slug-source.service";
import { readActiveNetworkPolicyRefreshes$ } from "../services/connector-network-policy-refresh.service";
import {
  builtinProxyAccount$,
  builtinProxyCredentials$,
  customProxyCredentials$,
} from "../services/connector-proxy-credentials.service";
import { resolveCustomProxyTarget$ } from "../services/connector-runtime-sync.service";
import { isGmailConnector } from "../services/connector-tool-policy";
import { runnerCredentialsAllowed } from "../services/connector-tool-route";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  isLegacyFileConnector,
  workspaceMcpOnly,
} from "../services/google-workspace-access";
import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
} from "../services/member-connector-selection";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";
import { safeUrlParse, settle } from "../utils";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const route = connectorAccountsContract.proxy;

function parseProviderUrl(input: ConnectorAccountProxyBody) {
  const url = safeUrlParse(input.url);
  if (
    !url ||
    url.username ||
    url.password ||
    input.url.includes("#") ||
    (input.method === "GET" && input.body !== undefined)
  ) {
    return null;
  }
  // Fetch may normalize the host and encode query values. Its path must
  // still be the exact path the firewall checks on the original URL.
  if (rawPathFromUrl(input.url) !== url.pathname) {
    return null;
  }
  return url;
}

function overridesCredentials(
  api: FirewallApi,
  url: URL,
  { body }: ConnectorAccountProxyBody,
) {
  const reserved = new Set([
    "token",
    "access_token",
    "authorization",
    ...Object.keys(api.auth.query ?? {}).map((key) => {
      return key.toLowerCase();
    }),
  ]);
  const bodyKeys = body && typeof body === "object" ? Object.keys(body) : [];
  return [...url.searchParams.keys(), ...bodyKeys].some((key) => {
    return (
      reserved.has(key.toLowerCase()) ||
      (api.auth.awsSigv4 && isSensitiveAwsDiagnosticQueryKey(key))
    );
  });
}

const proxyAccount$ = command(
  async (
    { get, set },
    input: ConnectorAccountProxyBody,
    connectionId: string,
    signal: AbortSignal,
  ) => {
    const owner = get(organizationAuthContext$);
    const memberRules = await get(db$)
      .select(memberConnectorPermissionColumns())
      .from(connectorPermissionGrants)
      .where(
        and(
          activeMemberConnectorPermissionCondition(owner, nowDate()),
          "connectorSlug" in input
            ? eq(connectorPermissionGrants.connectorSlug, input.connectorSlug)
            : eq(
                connectorPermissionGrants.customConnectorId,
                input.customConnectorId,
              ),
        ),
      );
    signal.throwIfAborted();
    if ("customConnectorId" in input) {
      return await set(
        resolveCustomProxyTarget$,
        {
          ...owner,
          customConnectorId: input.customConnectorId,
          connectionId,
          memberRules,
        },
        signal,
      );
    }

    const { connectorSlug } = input;
    const snapshot = await set(
      readConnectorRuntimeAuthSelection$,
      {
        connectorSlugs: [connectorSlug],
        firewallConnectorSlugs: [connectorSlug],
      },
      signal,
    );
    const account = await set(
      builtinProxyAccount$,
      {
        ...owner,
        connectorId: connectionId,
        connectorSlug,
        snapshot,
      },
      signal,
    );
    if (account?.kind !== "builtin") {
      return account;
    }
    const [current] = await set(readActiveNetworkPolicyRefreshes$, {
      connectorSlugs: [connectorSlug],
      snapshot,
      memberRules,
    });
    signal.throwIfAborted();
    return {
      ...account,
      policy: current?.networkPolicy,
      nextRefreshAt: current?.nextRefreshAt,
    };
  },
);

type Account = Exclude<
  Awaited<ReturnType<typeof proxyAccount$.write>>,
  null | { kind: "denied" }
>;

function accountAllowsApi(
  account: Account,
  base: string,
  features: FeatureSwitchContext,
) {
  if (account.kind === "custom") {
    return true;
  }
  const { connectorSlug, snapshot } = account.selection;
  if (
    (isGmailConnector(connectorSlug) || isLegacyFileConnector(connectorSlug)) &&
    workspaceMcpOnly(features, connectorSlug)
  ) {
    return false;
  }
  return runnerCredentialsAllowed(snapshot, connectorSlug, {
    base,
    routingVariables: account.config.baseUrlVars ?? {},
  });
}

function policyDue(nextRefreshAt: string | null | undefined) {
  return (
    typeof nextRefreshAt === "string" && now() >= Date.parse(nextRefreshAt)
  );
}

const authorize$ = command(
  async (
    { get, set },
    input: ConnectorAccountProxyBody,
    signal: AbortSignal,
  ) => {
    const { connectionId } = get(pathParamsOf(route));
    const account = await set(proxyAccount$, input, connectionId, signal);
    signal.throwIfAborted();
    if (!account) {
      return notFound("Connector account not found");
    }
    const denied = resourceUnavailable("Connector permission required");
    if (account.kind === "denied") {
      return denied;
    }
    const invalid = badRequestMessage("Invalid connector API request");
    const url = parseProviderUrl(input);
    if (!url) {
      return invalid;
    }

    const { firewall, policy } = account;
    const match = matchCredentialedFirewallRequest({
      firewall,
      policy,
      method: input.method,
      url: input.url,
      aws: firewall.apis.some((api) => {
        return api.auth.awsSigv4;
      })
        ? awsRequestContext(url, new Headers(input.headers))
        : undefined,
    });
    if (match.kind === "invalid") {
      return invalid;
    }
    if (match.kind === "denied") {
      return denied;
    }
    const { api, relativePath } = match;
    if (
      relativePath.startsWith("//") ||
      overridesCredentials(api, url, input)
    ) {
      return invalid;
    }
    const headers = connectorRequestHeaders(api, input);
    if (!headers) {
      return invalid;
    }
    const features = await get(features$);
    signal.throwIfAborted();
    if (!accountAllowsApi(account, api.base, features)) {
      return denied;
    }
    return {
      account,
      connectionId,
      target: { api, url, relativePath, headers },
      features,
    };
  },
);

const validateDestination$ = command(
  async ({ set }, input: ConnectorAccountProxyBody, signal: AbortSignal) => {
    const access = await set(authorize$, input, signal);
    if ("status" in access) {
      return access;
    }
    const {
      account,
      target: { api, url },
    } = access;
    if (
      account.kind === "custom" ||
      api.hostPolicy?.kind === "publicDestination"
    ) {
      const destination = await settle(
        validateObservedPublicDestination(url, signal),
        signal,
      );
      if (!destination.ok || destination.value !== undefined) {
        return resourceUnavailable("Connector permission required");
      }
    }
    // DNS can outlive a grant. Re-evaluate the remaining policy before any
    // credential read or refresh, keeping the already validated destination.
    return policyDue(account.nextRefreshAt)
      ? await set(authorize$, input, signal)
      : access;
  },
);

const prepare$ = command(
  async (
    { get, set },
    input: ConnectorAccountProxyBody,
    signal: AbortSignal,
  ) => {
    const access = await set(validateDestination$, input, signal);
    if ("status" in access) {
      return access;
    }
    const { account, connectionId, features } = access;
    let { target } = access;
    let { nextRefreshAt } = account;
    let material =
      account.kind === "custom"
        ? await set(
            customProxyCredentials$,
            {
              ...get(organizationAuthContext$),
              sourceId: connectionId,
              customConnectorId: account.customConnectorId,
              definitionUpdatedAt: account.definitionUpdatedAt,
              accountUpdatedAt: account.accountUpdatedAt,
            },
            target.api,
            features,
            signal,
          )
        : await set(
            builtinProxyCredentials$,
            account,
            target.api,
            { featureSwitchContext: features, canRefresh: true },
            signal,
          );
    signal.throwIfAborted();
    // An OAuth round trip may outlive a temporary grant. Reauthorize both
    // credential sources before dispatch, without repeating the refresh.
    if (material && material.kind !== "ready") {
      const current = await set(validateDestination$, input, signal);
      if ("status" in current) {
        return current;
      }
      const changed = notFound("Connector account changed");
      target = current.target;
      nextRefreshAt = current.account.nextRefreshAt;
      if (material.kind === "reload") {
        if (
          current.account.kind !== "builtin" ||
          current.account.connection.externalId !== material.externalId
        ) {
          return changed;
        }
        material = await set(
          builtinProxyCredentials$,
          current.account,
          target.api,
          { featureSwitchContext: features, canRefresh: false },
          signal,
        );
        signal.throwIfAborted();
      } else if (
        account.kind !== "custom" ||
        current.account.kind !== "custom" ||
        current.account.definitionUpdatedAt.getTime() !==
          account.definitionUpdatedAt.getTime()
      ) {
        return changed;
      }
    }
    if (!material || material.kind === "reload") {
      return notFound("Connector account unavailable");
    }
    const { api } = target;
    const auth = resolveTemplates({
      authHeaders: api.auth.headers ?? {},
      authBase: api.auth.base,
      authQuery: api.auth.query,
      authAwsSigv4: api.auth.awsSigv4,
      secrets: material.secrets,
      vars: material.vars,
    });
    return { target, auth, credentials: material.credentials, nextRefreshAt };
  },
);

const proxy$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<unknown> => {
    const request = get(request$);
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
    const input = parsed.data;
    const prepared = await set(prepare$, input, signal);
    if ("status" in prepared) {
      return prepared;
    }
    const outbound = await settle(
      prepareConnectorApiRequest(
        prepared.target,
        input,
        prepared.auth,
        prepared.credentials,
        signal,
      ),
      signal,
    );
    const failure = httpError(
      502,
      "PROVIDER_UNAVAILABLE",
      "Connector API request failed",
    );
    if (!outbound.ok) {
      return failure;
    }
    // Credential reads, private base resolution and signing are asynchronous.
    if (policyDue(prepared.nextRefreshAt)) {
      const current = await set(authorize$, input, signal);
      if ("status" in current) {
        return current;
      }
    }
    const result = await settle(
      sendConnectorApiRequest(outbound.value),
      signal,
    );
    if (!result.ok) {
      return failure;
    }
    // Only expose the filtered response to origins already allowed by Okou.
    set(
      setResHeader$,
      "Access-Control-Expose-Headers",
      [...result.value.headers.keys()].join(", "),
      { append: true },
    );
    return result.value;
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

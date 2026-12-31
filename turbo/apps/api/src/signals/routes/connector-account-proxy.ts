import { isDeepStrictEqual } from "node:util";
import { CONNECTOR_PROXY_TARGET_HEADER } from "@okouai/api-contracts/contracts/client-headers";
import type { HttpMethod } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  connectorAccountsContract,
  type ConnectorAccountTarget,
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
import { request$, route$, setResHeader$ } from "../context/hono";
import { pathParamsOf, queryOf } from "../context/request";
import {
  bufferConnectorBody,
  providerRequestHeaders,
  readConnectorPayload,
  type ConnectorPayload,
} from "../external/connector-api-request";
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
  isLegacyWorkspaceConnector,
  workspaceMcpOnly,
} from "../services/google-workspace-access";
import {
  activeMemberConnectorPermissionCondition,
  memberConnectorPermissionColumns,
} from "../services/member-connector-selection";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";
import { safeUrlParse, settle } from "../utils";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
// All five methods share the same path and account query.
const route = connectorAccountsContract.proxyGet;

interface ProxyInput {
  readonly method: HttpMethod;
  readonly url: string;
  readonly headers: Headers;
  readonly payload: ConnectorPayload;
}

function parseProviderUrl(raw: string) {
  const url = safeUrlParse(raw);
  if (
    !url ||
    url.username ||
    url.password ||
    !/^https:\/\//iu.test(raw) ||
    raw.includes("#")
  ) {
    return null;
  }
  // Fetch may normalize the host and encode query values. Its path must
  // still be the exact path the firewall checks on the original URL.
  if (rawPathFromUrl(raw) !== url.pathname) {
    return null;
  }
  return url;
}

function overridesCredentials(
  api: FirewallApi,
  url: URL,
  bodyKeys: readonly string[],
) {
  const reserved = new Set([
    "token",
    "access_token",
    "authorization",
    ...Object.keys(api.auth.query ?? {}).map((key) => {
      return key.toLowerCase();
    }),
  ]);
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
    input: ConnectorAccountTarget,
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
    (isGmailConnector(connectorSlug) ||
      isLegacyWorkspaceConnector(connectorSlug)) &&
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
  async ({ get, set }, input: ProxyInput, signal: AbortSignal) => {
    const { connectionId } = get(pathParamsOf(route));
    const account = await set(
      proxyAccount$,
      get(queryOf(route)),
      connectionId,
      signal,
    );
    signal.throwIfAborted();
    if (!account) {
      return notFound("Connector account not found");
    }
    const denied = resourceUnavailable("Connector permission required");
    if (account.kind === "denied") {
      return denied;
    }
    const invalid = badRequestMessage("Invalid connector API request");
    const url = parseProviderUrl(input.url);
    if (!url) {
      return invalid;
    }

    const { firewall, policy } = account;
    const aws = firewall.apis.some((api) => {
      return api.auth.awsSigv4;
    })
      ? awsRequestContext(url, input.headers, input.payload.actions)
      : undefined;
    if (aws === null) {
      return invalid;
    }
    const match = matchCredentialedFirewallRequest({
      firewall,
      policy,
      method: input.method,
      url: input.url,
      aws,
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
      overridesCredentials(api, url, input.payload.keys)
    ) {
      return invalid;
    }
    const headers = connectorRequestHeaders(
      api,
      input.headers,
      input.payload.body !== null,
    );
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
      target: { api, url, relativePath, headers, method: input.method },
      hashPayload: Boolean(api.auth.awsSigv4) && aws?.sigv4Service !== "s3",
      features,
    };
  },
);

type Access = Extract<
  Awaited<ReturnType<typeof authorize$.write>>,
  { account: Account }
>;

// The input URL and method stay fixed. A new grant may authorize them through
// another API template, or the account may have been reconnected in the meantime.
function dispatchBinding({ account, target }: Access) {
  return {
    base: target.api.base,
    relativePath: target.relativePath,
    auth: target.api.auth,
    revision:
      account.kind === "builtin"
        ? account.connection.stateRevision
        : {
            definition: account.definitionUpdatedAt,
            account: account.accountUpdatedAt,
          },
  };
}

const validateDestination$ = command(
  async ({ set }, input: ProxyInput, signal: AbortSignal) => {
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

const authorizeCredentials$ = command(
  async ({ get, set }, input: ProxyInput, signal: AbortSignal) => {
    const access = await set(validateDestination$, input, signal);
    if ("status" in access) {
      return access;
    }
    const { account, connectionId, features, target } = access;
    const material =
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
    if (!material) {
      return notFound("Connector account unavailable");
    }
    if (material.kind === "ready") {
      return { access, material };
    }

    // An OAuth round trip may outlive a grant. Use the entire new decision
    // without repeating the refresh, even if another request saved the token.
    const current = await set(validateDestination$, input, signal);
    if ("status" in current) {
      return current;
    }
    if (material.kind === "reload") {
      if (
        current.account.kind !== "builtin" ||
        current.account.connection.externalId !== material.externalId
      ) {
        return notFound("Connector account changed");
      }
      const reloaded = await set(
        builtinProxyCredentials$,
        current.account,
        current.target.api,
        { featureSwitchContext: current.features, canRefresh: false },
        signal,
      );
      signal.throwIfAborted();
      return reloaded?.kind === "ready"
        ? { access: current, material: reloaded }
        : notFound("Connector account unavailable");
    }
    if (
      account.kind !== "custom" ||
      current.account.kind !== "custom" ||
      current.account.definitionUpdatedAt.getTime() !==
        account.definitionUpdatedAt.getTime()
    ) {
      return notFound("Connector account changed");
    }
    return { access: current, material };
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
    const method = get(route$).method;
    const url = request.header(CONNECTOR_PROXY_TARGET_HEADER);
    const headers = providerRequestHeaders(request.raw.headers);
    const encoding = request.header("content-encoding");
    if (
      request.method !== method ||
      !url ||
      !headers ||
      (method === "GET" && request.raw.body) ||
      (encoding && encoding.toLowerCase() !== "identity")
    ) {
      return badRequestMessage("Invalid connector API request");
    }
    const payload = await readConnectorPayload(request.raw, signal);
    if ("status" in payload) {
      return payload;
    }
    const input = { method, url, headers, payload };
    const prepared = await set(authorizeCredentials$, input, signal);
    if ("status" in prepared) {
      return prepared;
    }
    const { access, material } = prepared;
    const { api } = access.target;
    const auth = resolveTemplates({
      authHeaders: api.auth.headers ?? {},
      authBase: api.auth.base,
      authQuery: api.auth.query,
      authAwsSigv4: api.auth.awsSigv4,
      secrets: material.secrets,
      vars: material.vars,
    });
    let { body } = payload;
    if (body instanceof ReadableStream && access.hashPayload) {
      const bytes = await bufferConnectorBody(request.raw, signal);
      if ("status" in bytes) {
        return bytes;
      }
      body = bytes;
    }
    const outbound = await settle(
      prepareConnectorApiRequest(
        access.target,
        body,
        auth,
        material.credentials,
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
    // After signing, a fresh grant can only confirm the already prepared request.
    if (policyDue(access.account.nextRefreshAt)) {
      const current = await set(authorize$, input, signal);
      if ("status" in current) {
        return current;
      }
      if (
        !isDeepStrictEqual(dispatchBinding(access), dispatchBinding(current))
      ) {
        return notFound("Connector account changed");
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

import { createChatAction$ } from "../services/chat-actions";
import type { ChatAction } from "@okouai/api-contracts/contracts/chat-actions";
import type { BuiltinConnectorSearchResponse } from "@okouai/api-contracts/contracts/connectors";
import { mcpConnectContract } from "@okouai/api-contracts/contracts/mcp-connect";
import {
  extractFirewallTemplateReferences,
  type FirewallApi,
  type Firewall,
} from "@okouai/connectors/firewall-types";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { matchFirewallRequestDecision } from "@okouai/connectors/firewall-rule-matcher";
import { contentBundleKey } from "@okouai/core/content-bundle";

import { connectors } from "@okouai/db/runtime/connector";
import { connectorPermissionGrants } from "@okouai/db/schema/connector-permission-grant";
import { command, computed } from "ccstate";
import { and, eq, inArray, isNotNull, sql } from "drizzle-orm";
import type { infer as Infer } from "zod";
import { env } from "../../lib/env";
import { badRequestMessage, providerUnavailable } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { db$ } from "../external/db";
import { signPresignedGetUrl$ } from "../external/s3";
import type { RouteEntry } from "../route-entry";
import { resolveTemplates } from "../services/agent-webhook-firewall-auth.service";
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
import { builtinConnectorSearch$ } from "../services/connector-data.service";
import { readActiveNetworkPolicyRefreshes$ } from "../services/connector-network-policy-refresh.service";
import { connectorPermissionGrantOwner } from "../services/connector-permissions-sql";
import {
  connectedSkillBundle,
  connectedSkillSlugs,
} from "../services/connector-skill.service";
import { runnerCredentialsAllowed } from "../services/connector-tool-route";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  workspaceMcpOnly,
  isLegacyWorkspaceConnector,
} from "../services/google-workspace-access";
import { memberConnectorAccountAllowedSql } from "../services/member-connector-account-access";
import { validateObservedPublicDestination } from "../services/mcp-oauth-safe-fetch.service";
import {
  readBoundedResponseText,
  safeSync,
  safeUrlParse,
  settle,
} from "../utils";

const features$ = createUserFeatureSwitchContext(organizationAuthContext$);
const skills$ = connectedSkillSlugs(organizationAuthContext$);
const searchBody$ = bodyResultOf(mcpConnectContract.search);
const skill$ = connectedSkillBundle(
  organizationAuthContext$,
  computed(async (get) => {
    const body = await get(searchBody$);
    return { slug: body.ok ? (body.data.query ?? "") : "" };
  }),
);
const authorize$ = command(
  async ({ set }, request: ChatAction, signal: AbortSignal) => {
    const result = await set(
      createChatAction$,
      { schemaVersion: 1, request },
      signal,
    );
    signal.throwIfAborted();
    return result?.url;
  },
);
function setup(slug: string, connectionId?: string): ChatAction {
  return {
    actionType: "connector.connect",
    arguments: { connectorSlug: slug, connectionId },
  };
}
interface ConnectorAccountRow {
  readonly slug: string | null;
  readonly id: string;
  readonly email: string | null;
  readonly username: string | null;
  readonly needsReconnect: boolean;
}

const connectorAccountColumns = Object.freeze({
  slug: connectors.connectorSlug,
  id: connectors.id,
  email: connectors.externalEmail,
  username: connectors.externalUsername,
  needsReconnect: connectors.needsReconnect,
});

function connectorAccountsWhere(
  userId: string,
  orgId: string,
  slugs?: readonly string[],
) {
  return and(
    eq(connectors.userId, userId),
    eq(connectors.orgId, orgId),
    slugs
      ? inArray(connectors.connectorSlug, [...slugs])
      : isNotNull(connectors.connectorSlug),
    memberConnectorAccountAllowedSql(),
  );
}

function formatSearchConnectors(
  items: BuiltinConnectorSearchResponse["connectors"],
  accounts: readonly ConnectorAccountRow[],
  links: ReadonlyMap<string, string>,
  query: string | undefined,
  skill:
    ({ readonly downloadUrl: string } & Record<string, unknown>) | undefined,
) {
  return items.map(({ slug, label, description, skillAvailable }) => {
    const matches = accounts.filter((a) => {
      return a.slug === slug;
    });
    const connected = matches.some((a) => {
      return !a.needsReconnect;
    });
    const authorizationUrl = links.get(slug);
    return {
      slug,
      label,
      description,
      connected,
      accounts: matches.map(({ id, username, email, needsReconnect }) => {
        return {
          id,
          username,
          email,
          needsReconnect,
          ...(needsReconnect ? { authorizationUrl: links.get(id) } : {}),
        };
      }),
      ...(authorizationUrl ? { authorizationUrl } : {}),
      skillAvailable: skillAvailable && connected,
      ...(slug === query && skill ? { skill } : {}),
    };
  });
}

const search$ = command(async ({ get, set }, signal: AbortSignal) => {
  const parsed = await get(searchBody$);
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const query = parsed.data.query || undefined;
  const connectedOnly = parsed.data.connectedOnly ?? !query;
  const { limit } = parsed.data;
  const { userId, orgId } = get(organizationAuthContext$);
  const features = await get(features$);
  signal.throwIfAborted();
  const skillSlugs = await get(skills$);
  signal.throwIfAborted();
  let accounts: ConnectorAccountRow[];
  let result: BuiltinConnectorSearchResponse;
  if (connectedOnly) {
    accounts = await get(db$)
      .select(connectorAccountColumns)
      .from(connectors)
      .where(connectorAccountsWhere(userId, orgId));
    signal.throwIfAborted();
    const connectedSlugs = [
      ...new Set(
        accounts.flatMap((account) => {
          return account.slug && !account.needsReconnect ? [account.slug] : [];
        }),
      ),
    ];
    result = await set(builtinConnectorSearch$, {
      keyword: query,
      limit,
      custom: [],
      features,
      skillSlugs,
      connectorSlugs: connectedSlugs,
    });
    signal.throwIfAborted();
  } else {
    result = await set(builtinConnectorSearch$, {
      keyword: query,
      limit: limit ?? 8,
      custom: [],
      features,
      skillSlugs,
    });
    signal.throwIfAborted();
    accounts = await get(db$)
      .select(connectorAccountColumns)
      .from(connectors)
      .where(
        connectorAccountsWhere(
          userId,
          orgId,
          result.connectors.map((c) => {
            return c.slug;
          }),
        ),
      );
    signal.throwIfAborted();
  }
  const slugs = result.connectors.map((c) => {
    return c.slug;
  });
  const slugSet = new Set(slugs);
  const bundle =
    query &&
    accounts.some((a) => {
      return a.slug === query && !a.needsReconnect;
    })
      ? await get(skill$)
      : undefined;
  const skill = bundle
    ? {
        ...bundle,
        downloadUrl: await set(signPresignedGetUrl$, {
          bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
          key: contentBundleKey(bundle.sha256),
          publicEndpoint: true,
          expiresInSeconds: 60,
          responseCacheControl: "private, no-store",
        }),
      }
    : undefined;
  signal.throwIfAborted();
  const links = new Map<string, string>();
  if (!connectedOnly) {
    for (const slug of slugs) {
      const url = await set(authorize$, setup(slug), signal);
      signal.throwIfAborted();
      if (!url) {
        return providerUnavailable("Cannot issue a connection request");
      }
      links.set(slug, url);
    }
  }
  for (const account of accounts) {
    if (
      !account.needsReconnect ||
      !account.slug ||
      !slugSet.has(account.slug)
    ) {
      continue;
    }
    const url = await set(authorize$, setup(account.slug, account.id), signal);
    signal.throwIfAborted();
    if (!url) {
      return providerUnavailable("Cannot issue a reconnection request");
    }
    links.set(account.id, url);
  }
  return {
    status: 200 as const,
    body: {
      total: result.total,
      connectors: formatSearchConnectors(
        result.connectors,
        accounts,
        links,
        query,
        skill,
      ),
    },
  };
});

type Input = Infer<typeof mcpConnectContract.request.body>;
function denied(reason: string, authorizationUrl?: string) {
  return {
    status: 403 as const,
    body: { error: { code: "FORBIDDEN", message: reason }, authorizationUrl },
  };
}
function target(input: Input, firewall: Firewall) {
  // The only authority for a destination is a fixed, published HTTPS API.
  const bases = firewall.apis.flatMap((api) => {
    const base = safeUrlParse(api.base);
    return base &&
      !api.hostPolicy &&
      !/[{}*$]/u.test(api.base) &&
      base.protocol === "https:" &&
      !base.port &&
      !base.username &&
      !base.password
      ? [base]
      : [];
  });
  const origins = new Set(
    bases.map((base) => {
      return base.origin;
    }),
  );
  const raw =
    input.url.startsWith("/") &&
    !input.url.startsWith("//") &&
    origins.size === 1
      ? bases[0]?.origin + input.url
      : input.url;
  const url = safeUrlParse(raw);
  if (
    !url ||
    !origins.has(url.origin) ||
    url.username ||
    url.password ||
    url.hash ||
    url.href !== raw
  ) {
    return;
  }
  return url;
}

const permissionError$ = command(
  async (
    { set },
    owner: { userId: string; orgId: string; target: { connectorSlug: string } },
    permissions: readonly string[],
    rules: readonly { permission: string; action: string }[],
    signal: AbortSignal,
  ) => {
    if (
      !permissions.length ||
      permissions.length > 20 ||
      rules.some((rule) => {
        return rule.action === "deny" && permissions.includes(rule.permission);
      })
    ) {
      return denied("Endpoint is not approved for this connector");
    }
    const items = permissions.map((permission) => {
      return {
        connectorSlug: owner.target.connectorSlug,
        permission,
      };
    });
    return denied(
      "User approval required",
      await set(
        authorize$,
        { actionType: "connector.permission", arguments: { items } },
        signal,
      ),
    );
  },
);

const check$ = command(
  async (
    { get, set },
    args: {
      input: Input;
      snapshot: ConnectorRuntimeAuthSelection;
      firewall: Firewall;
      url: URL;
      connection: BuiltinConnectorCredentialConnection;
    },
    signal: AbortSignal,
  ) => {
    const { userId, orgId } = get(organizationAuthContext$);
    const { input, snapshot, firewall, url, connection } = args;
    const connectorSlug = input.connector;
    const owner = {
      userId,
      orgId,
      target: { kind: "builtin" as const, connectorSlug },
    };
    const db = get(db$);
    const [current] = await db
      .select({ id: connectors.id })
      .from(connectors)
      .where(
        and(
          eq(connectors.userId, userId),
          eq(connectors.orgId, orgId),
          eq(connectors.connectorSlug, connectorSlug),
          eq(connectors.id, connection.connectorId),
          eq(connectors.needsReconnect, false),
          eq(sql`${connectors.updatedAt}::text`, connection.stateRevision),
          memberConnectorAccountAllowedSql(),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!current) {
      return {
        error: denied("Account access is unavailable"),
      };
    }
    const rules = await db
      .select({
        permission: connectorPermissionGrants.permission,
        action: connectorPermissionGrants.action,
        expiresAt: connectorPermissionGrants.expiresAt,
      })
      .from(connectorPermissionGrants)
      .where(connectorPermissionGrantOwner(owner));
    signal.throwIfAborted();
    const [currentPolicy] = await set(readActiveNetworkPolicyRefreshes$, {
      connectorSlugs: [connectorSlug],
      snapshot,
      memberRules: rules.map((rule) => {
        return { ...rule, connectorSlug };
      }),
    });
    signal.throwIfAborted();
    if (!currentPolicy) {
      return { error: denied("No HTTP policy is available") };
    }
    const policy = currentPolicy.networkPolicy;
    const decision = matchFirewallRequestDecision(
      [firewall],
      input.method,
      url.href,
      { [firewall.name]: policy },
      { status: "present", value: connectorSlug },
    );
    // The catalog models ungranted write permissions as default-denied.
    // Only a user can change those. An explicit refusal stays final.
    if (decision.kind === "block" && decision.reason === "permission_denied") {
      return {
        error: await set(
          permissionError$,
          owner,
          decision.permissions,
          rules,
          signal,
        ),
      };
    }
    if (decision.kind !== "allow" || !decision.permission) {
      return { error: denied("Endpoint is not approved for this connector") };
    }
    const api = firewall.apis.find((item) => {
      return item.base === decision.base;
    });
    if (
      !api ||
      safeUrlParse(api.base)?.origin !== url.origin ||
      api.hostPolicy ||
      api.auth.base ||
      api.auth.awsSigv4 ||
      api.auth.query ||
      !runnerCredentialsAllowed(snapshot, connectorSlug, {
        base: api.base,
        routingVariables: {},
      }) ||
      (isLegacyWorkspaceConnector(connectorSlug) &&
        workspaceMcpOnly(await get(features$), connectorSlug))
    ) {
      return {
        error: denied("This endpoint requires a different connector transport"),
      };
    }
    return { api };
  },
);

const headers$ = command(
  async (
    { get, set },
    connection: BuiltinConnectorCredentialConnection,
    api: FirewallApi,
    signal: AbortSignal,
  ) => {
    const references = extractFirewallTemplateReferences([api]);
    if (!references.secrets.length || references.vars.length) {
      return;
    }
    const bindings = new Map<string, string>();
    for (const key of references.secrets) {
      const ref = builtinConnectorCredentialRuntimeValueRef(connection, key);
      if (!ref) {
        return;
      }
      bindings.set(key, ref);
    }
    const values = await set(
      loadBuiltinConnectorCredentialValues$,
      {
        connection,
        featureSwitchContext: await get(features$),
        valueRefs: [...bindings.values()],
      },
      signal,
    );
    signal.throwIfAborted();
    const secrets: Record<string, string> = {};
    for (const [key, ref] of bindings) {
      const value = values.get(ref);
      if (!value) {
        return;
      }
      secrets[key] = value;
    }
    const resolved = resolveTemplates({
      authHeaders: api.auth.headers ?? {},
      secrets,
      vars: {},
    });
    return {
      headers: resolved.headers,
      redact: [...Object.values(secrets), ...Object.values(resolved.headers)],
    };
  },
);

function clientHeaders(input: Input) {
  const headers = new Headers();
  for (const [name, value] of Object.entries(input.headers ?? {})) {
    if (
      !/^(?:accept|content-type|if-match|if-none-match|notion-version|x-github-api-version|idempotency-key)$/iu.test(
        name,
      ) ||
      !/^[\x20-\x7e]*$/u.test(value)
    ) {
      return;
    }
    headers.set(name, value);
  }
  if (input.body !== undefined) {
    if (input.method === "GET" || input.method === "HEAD") {
      return;
    }
    if (!headers.has("Content-Type")) {
      headers.set("Content-Type", "application/json");
    }
  }
  return headers;
}

async function send(
  input: Input,
  url: URL,
  headers: Headers,
  redact: readonly string[],
  signal: AbortSignal,
) {
  const body =
    input.body === undefined || typeof input.body === "string"
      ? input.body
      : JSON.stringify(input.body);
  if (body !== undefined && Buffer.byteLength(body) > 1024 * 1024) {
    return badRequestMessage("Request exceeds 1 MiB");
  }
  const response = await fetch(url, {
    method: input.method,
    body,
    headers,
    signal,
    redirect: "manual",
    credentials: "omit",
  });
  const result = await readBoundedResponseText(response, 1024 * 1024, signal);
  if (result.kind !== "text") {
    return providerUnavailable(
      "Response exceeded 1 MiB. Check the result before retrying.",
    );
  }
  const payload = safeSync(() => {
    return JSON.parse(result.text) as unknown;
  });
  const serialized = "ok" in payload ? JSON.stringify(payload.ok) : result.text;
  if (
    redact.some((secret) => {
      return (
        secret &&
        (serialized.includes(secret) ||
          result.text.includes(secret) ||
          result.text.includes(encodeURIComponent(secret)))
      );
    })
  ) {
    return denied("Provider echoed protected credentials");
  }
  return {
    status: 200 as const,
    body: {
      status: response.status,
      body: "ok" in payload ? payload.ok : result.text,
    },
  };
}

const selectAccount$ = command(
  async (
    { get, set },
    input: Input,
    snapshot: ConnectorRuntimeAuthSelection,
    signal: AbortSignal,
  ) => {
    const { userId, orgId } = get(organizationAuthContext$);
    const connectorSlug = input.connector;
    const accounts = await get(db$)
      .select({
        id: connectors.id,
        allowed: memberConnectorAccountAllowedSql(),
        eligible: connectors.chatAccessAllowed,
      })
      .from(connectors)
      .where(
        and(
          eq(connectors.userId, userId),
          eq(connectors.orgId, orgId),
          eq(connectors.connectorSlug, connectorSlug),
          input.account ? eq(connectors.id, input.account) : undefined,
        ),
      )
      .limit(2);
    signal.throwIfAborted();
    const [account] = accounts;
    if (!account) {
      return denied(
        "Connect or authorize the selected account",
        await set(authorize$, setup(connectorSlug), signal),
      );
    }
    if (accounts.length !== 1) {
      return badRequestMessage("Select one account ID from connector_search");
    }
    if (!account.allowed) {
      return denied(
        "Account access is unavailable",
        account.eligible
          ? await set(
              authorize$,
              {
                actionType: "connector.account",
                arguments: {
                  target: { kind: "builtin", connectorSlug },
                  connectionId: account.id,
                },
              },
              signal,
            )
          : undefined,
      );
    }
    const selection = {
      userId,
      orgId,
      connectorSlug,
      connectorId: account.id,
      snapshot,
    };
    const loaded = await set(
      loadBuiltinConnectorCredentialConnection$,
      selection,
    );
    signal.throwIfAborted();
    const reconnect = async () => {
      return denied(
        "Reconnect this account",
        await set(authorize$, setup(connectorSlug, account.id), signal),
      );
    };
    if (loaded.kind !== "ok" || loaded.connection.needsReconnect) {
      return reconnect();
    }
    return { selection, reconnect, connection: loaded.connection };
  },
);

function resolveDestination(
  input: Input,
  snapshot: ConnectorRuntimeAuthSelection,
) {
  const connectorSlug = input.connector;
  const catalog = snapshot.serverFirewalls;
  const firewall = catalog.getRuntimeFirewall(connectorSlug);
  if (
    !firewall ||
    catalog.isMcp(connectorSlug) ||
    isGmailConnector(connectorSlug) ||
    catalog.getExecutionMetadata(connectorSlug)?.billable !== false
  ) {
    return denied("This connector does not offer a direct HTTP API");
  }
  const url = target(input, firewall);
  if (!url) {
    return badRequestMessage(
      "Use a canonical HTTPS URL from the selected connector or an unambiguous absolute path",
    );
  }
  return { firewall, url };
}

const requestBody$ = bodyResultOf(mcpConnectContract.request);
const request$ = command(async ({ get, set }, signal: AbortSignal) => {
  const parsed = await get(requestBody$);
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const input = parsed.data;
  const { userId, orgId } = get(organizationAuthContext$);
  const connectorSlug = input.connector;
  const headers = clientHeaders(input);
  if (!headers) {
    return badRequestMessage(
      "Use safe content headers and omit credentials. GET and HEAD take no body.",
    );
  }
  const snapshot = await set(
    readConnectorRuntimeAuthSelection$,
    {
      connectorSlugs: [connectorSlug],
      firewallConnectorSlugs: [connectorSlug],
    },
    signal,
  );
  const destination = resolveDestination(input, snapshot);
  if ("status" in destination) {
    return destination;
  }
  const { firewall, url } = destination;
  const account = await set(selectAccount$, input, snapshot, signal);
  if ("status" in account) {
    return account;
  }
  const { selection, reconnect } = account;
  let connection = account.connection;
  const initial = await set(
    check$,
    { input, snapshot, firewall, url, connection },
    signal,
  );
  if (initial.error) {
    return initial.error;
  }
  const publicDestination = await settle(
    validateObservedPublicDestination(url, signal),
    signal,
  );
  if (!publicDestination.ok) {
    return denied("The provider destination is unavailable");
  }
  if (
    connection.tokenExpiresAt &&
    connection.tokenExpiresAt.getTime() <= nowDate().getTime() + 60_000
  ) {
    const [runtimeEnvironmentName] = extractFirewallTemplateReferences([
      initial.api,
    ]).secrets;
    if (!runtimeEnvironmentName) {
      return reconnect();
    }
    const refreshed = await set(
      refreshBuiltinConnectorCredentialAccess$,
      {
        connection,
        orgId,
        userId,
        runtimeEnvironmentName,
        featureSwitchContext: await get(features$),
        persist: { markNeedsReconnectOnFailure: true },
      },
      signal,
    );
    if (refreshed.kind !== "ok") {
      return reconnect();
    }
    const updated = await set(
      loadBuiltinConnectorCredentialConnection$,
      selection,
    );
    signal.throwIfAborted();
    if (
      updated.kind !== "ok" ||
      updated.connection.externalId !== connection.externalId
    ) {
      return reconnect();
    }
    connection = updated.connection;
  }
  const material = await set(headers$, connection, initial.api, signal);
  if (!material) {
    return reconnect();
  }
  const final = await set(
    check$,
    { input, snapshot, firewall, url, connection },
    signal,
  );
  signal.throwIfAborted();
  if (final.error) {
    return final.error;
  }
  for (const [name, value] of Object.entries(material.headers)) {
    headers.set(name, value);
  }
  const sent = await settle(
    send(
      input,
      url,
      headers,
      material.redact,
      AbortSignal.any([signal, AbortSignal.timeout(30_000)]),
    ),
    signal,
  );
  return sent.ok
    ? sent.value
    : providerUnavailable(
        "The provider did not return a usable response. Check the outcome before retrying.",
      );
});

export const mcpConnectorRoutes: readonly RouteEntry[] = [
  {
    route: mcpConnectContract.search,
    handler: authRoute(
      {
        accept: ["oauth"],
        requireOrganization: true,
        oauthScope: "okou:connector:read",
      },
      search$,
    ),
  },
  {
    route: mcpConnectContract.request,
    handler: authRoute(
      {
        accept: ["oauth"],
        requireOrganization: true,
        oauthScope: "okou:connector:request",
      },
      request$,
    ),
  },
];

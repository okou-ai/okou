import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { featureSwitchesRoutes } from "../feature-switches";
import {
  builtinConnectorNoAuthGrantContract,
  builtinConnectorsSearchContract,
  connectorSkillContract,
} from "@okouai/api-contracts/contracts/connectors";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { getCustomConnectorSkillName } from "@okouai/core/storage-names";
import { builtinConnectorsRoutes } from "../connectors";
import { mockNintendoStoreExternalCodeProvider } from "./helpers/connector-auth-provider-fixtures";
import { randomUUID } from "node:crypto";
import { connectedConnectorsContract } from "@okouai/api-contracts/contracts/connected-connectors";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { connectorCheckContract } from "@okouai/api-contracts/contracts/connector-check";
import {
  runSecondaryContextContract,
  type ConnectorRuntimeTarget,
} from "@okouai/api-contracts/contracts/runners";
import { expect, test } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { runSecondaryContextRoutes } from "../run-secondary-context";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";

import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { connectedConnectorsRoutes } from "../connected-connectors";
import { connectorAccountRoutes } from "../connector-accounts";
import { connectorCheckRoutes } from "../connector-check";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createChatConnectorAccessApi } from "./helpers/chat-connector-access";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readExecutionContentBundle } from "./helpers/execution-content-bundle";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const api = createBddApi(context);
const connectors = createConnectorBddApi(context);
const chatAccess = createChatConnectorAccessApi(context);
const runs = createRunsApi(context);
const directory = setupApp({ context, routes: connectedConnectorsRoutes })(
  connectedConnectorsContract,
);
const diagnostics = setupApp({ context, routes: connectorCheckRoutes })(
  connectorCheckContract,
);
const accounts = setupApp({ context, routes: connectorAccountRoutes })(
  connectorAccountsContract,
);
const connectorClient = setupApp({ context, routes: builtinConnectorsRoutes });
const secondary = setupApp({ context, routes: runSecondaryContextRoutes })(
  runSecondaryContextContract,
);
const mcpGuidance =
  "# MCP Connectors\nokou mcp --help and okou mcp list --json. Verify connectivity.";
const switches = setupApp({ context, routes: featureSwitchesRoutes })(
  featureSwitchesContract,
);
const skills = connectorClient(connectorSkillContract);
const search = connectorClient(builtinConnectorsSearchContract);
const gitlab = { kind: "builtin", connectorSlug: "gitlab" } as const;
const empty = Object.freeze({ builtinConnectors: [], customConnectors: [] });
const lookupBase = "https://docs-fixture.example.com/v1";
const lookupUrl = `${lookupBase}/release-notes`;
const secretField = Object.freeze({
  key: "token",
  label: "Service token",
  kind: "secret" as const,
  required: true,
});

function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return bearer("clerk-session");
}

function customTarget(customConnectorId: string): ConnectorRuntimeTarget {
  return { kind: "custom", customConnectorId };
}

function createLookup(
  actor: ApiTestUser,
  displayName: string,
  secret?: string,
) {
  return connectors.createCustomConnector(actor, {
    kind: "http",
    slug: `_release-docs-${randomUUID()}`,
    displayName,
    authMode: secret ? "manual" : "none",
    fields: secret ? [secretField] : [],
    headerInjections: secret
      ? [{ name: "Authorization", valueTemplate: "Bearer {{secrets.token}}" }]
      : [],
    queryInjections: [],
    prefixTemplates: [`${lookupBase}/`],
  });
}

async function saveLookup(actor: ApiTestUser, name: string, secret?: string) {
  const definition = await createLookup(actor, name, secret);
  await connectors.setCustomConnectorValues(
    actor,
    definition.id,
    secret
      ? [{ key: secretField.key, kind: secretField.kind, value: secret }]
      : [],
  );
  return definition;
}

function addGitlab(actor: ApiTestUser) {
  return connectors.connectManualGrant(actor, "gitlab", "api-token", {
    accessToken: `test-access-${randomUUID()}`,
  });
}

function brief(definition: { id: string; slug: string; displayName: string }) {
  return {
    id: definition.id,
    slug: definition.slug,
    displayName: definition.displayName,
    permissionBundleRef: null,
    integrationManaged: false,
  };
}

async function saved(headers: ReturnType<typeof bearer>) {
  const response = await accept(directory.list({ headers }), [200]);
  expect(response.headers.get("cache-control")).toBe("no-store");
  return response.body;
}

function expectDirectory(
  body: Awaited<ReturnType<typeof saved>>,
  definition: Parameters<typeof brief>[0],
) {
  expect(body.builtinConnectors).toStrictEqual([
    {
      slug: "gitlab",
      label: "GitLab",
      icon: expect.any(Object),
      hasPermissions: expect.any(Boolean),
    },
  ]);
  expect(body.customConnectors).toStrictEqual([brief(definition)]);
}

async function launch(owner: Awaited<ReturnType<typeof publicChatActor>>) {
  const sent = await owner.sendChatRun(owner.actor, {
    prompt: "Find the public release notes",
  });
  return await owner.executionInput(sent.runId);
}

async function diagnose(
  token: string,
  url: string,
  target: ConnectorRuntimeTarget,
) {
  const response = await accept(
    diagnostics.check({
      headers: bearer(token),
      body: { mode: "url", method: "GET", url, target },
    }),
    [200],
  );
  return response.body;
}

test(
  "connector-accounts-005 accepts a dispatched Run credential for account inspection",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const execution = await launch(owner);
    const result = await accept(
      accounts.inspect({
        headers: bearer(okouTokenFromExecution(execution)),
        body: { selections: [] },
      }),
      [200],
    );
    expect(result.body).toStrictEqual({ results: [] });
  },
);

test("connected-connectors-003 serves only the CLI token holder's saved directory", async () => {
  const owner = api.user();
  const foreign = api.user({ orgId: owner.orgId });
  await api.provisionWorkspace(owner);
  const { token } = await runs.createCliToken(owner);
  session(foreign);
  await expect(saved(bearer(token))).resolves.toStrictEqual(empty);
  await addGitlab(owner);
  const definition = await saveLookup(owner, "Release document lookup");
  session(foreign);
  expectDirectory(await saved(bearer(token)), definition);
});

test(
  "connected-connectors-004 keeps the current saved directory distinct from the active Run's admitted accounts",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const execution = await launch(owner);
    const token = okouTokenFromExecution(execution);
    await expect(saved(bearer(token))).resolves.toStrictEqual(empty);
    await addGitlab(owner.actor);
    const definition = await saveLookup(owner.actor, "Release document lookup");
    expectDirectory(await saved(bearer(token)), definition);
    const custom = customTarget(definition.id);
    await expect(
      diagnose(token, "https://gitlab.com/api/v4/user", gitlab),
    ).resolves.toStrictEqual({
      outcome: "target-unavailable",
      target: gitlab,
      reason: "not-admitted",
    });
    await expect(diagnose(token, lookupUrl, custom)).resolves.toStrictEqual({
      outcome: "target-unavailable",
      target: custom,
      reason: "not-admitted",
    });
    const rejected = await accept(
      directory.list({
        headers: bearer(execution.sandboxToken),
      }),
      [403],
    );
    expect(rejected.body).toMatchObject({ error: { code: "FORBIDDEN" } });
  },
);

test(
  "connector-check-020 resolves explicit connectors with a shared prefix and isolates deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const firstSecret = `first-${randomUUID()}`;
    const secondSecret = `second-${randomUUID()}`;
    const first = await saveLookup(
      owner.actor,
      "First release index",
      firstSecret,
    );
    const second = await saveLookup(
      owner.actor,
      "Second release index",
      secondSecret,
    );
    const firstTarget = customTarget(first.id);
    const secondTarget = customTarget(second.id);
    const execution = await launch(owner);
    const token = okouTokenFromExecution(execution);
    const untargeted = await accept(
      diagnostics.check({
        headers: bearer(token),
        body: {
          mode: "url",
          method: "GET",
          url: lookupUrl,
          includeCustomConnectors: true,
        },
      }),
      [200],
    );
    expect(untargeted.body).toMatchObject({ outcome: "ambiguous" });
    for (const [target, secret] of [
      [firstTarget, firstSecret],
      [secondTarget, secondSecret],
    ] as const) {
      const result = await diagnose(token, lookupUrl, target);
      expect(result).toMatchObject({
        outcome: "resolved",
        connector: { target },
        base: lookupBase,
      });
      expect(JSON.stringify(result)).not.toContain(secret);
    }
    await connectors.deleteCustomConnector(owner.actor, first.id);
    await expect(
      diagnose(token, lookupUrl, firstTarget),
    ).resolves.toMatchObject({
      outcome: "target-unavailable",
      target: firstTarget,
    });
    await expect(
      diagnose(token, lookupUrl, secondTarget),
    ).resolves.toMatchObject({
      outcome: "resolved",
      connector: { target: secondTarget },
    });
  },
);

test("connected-connectors-005 (1/2) lists one saved connector brief through account rename, default change and removal", async () => {
  const actor = api.user();
  await expect(saved(session(actor))).resolves.toStrictEqual(empty);
  const definition = await createLookup(actor, "Prepared release lookup");
  await expect(saved(session(actor))).resolves.toStrictEqual(empty);
  const [first] = await Promise.all([
    addGitlab(actor),
    connectors.setCustomConnectorValues(actor, definition.id, []),
  ]);
  const second = await addGitlab(actor);
  const before = await saved(session(actor));
  expectDirectory(before, definition);
  const renamed = await accept(
    accounts.rename({
      headers: session(actor),
      params: { connectionId: second.id },
      body: { target: gitlab, displayName: "Release tools" },
    }),
    [200],
  );
  expect(renamed.body.displayName).toBe("Release tools");
  const selected = await connectors.setDefaultBuiltinConnectorAccount(
    actor,
    "gitlab",
    second.id,
  );
  expect(selected.isDefault).toBeTruthy();
  await expect(saved(session(actor))).resolves.toStrictEqual(before);
  await connectors.deleteBuiltinConnectorAccount(actor, "gitlab", first.id);
  await expect(saved(session(actor))).resolves.toStrictEqual(before);
  await connectors.deleteBuiltinConnectorAccount(actor, "gitlab", second.id);
  await expect(saved(session(actor))).resolves.toStrictEqual({
    builtinConnectors: [],
    customConnectors: [brief(definition)],
  });
});

test("connected-connectors-005 (2/2) preserves the saved directory for its member and current workspace", async () => {
  const actor = api.user();
  const [definition] = await Promise.all([
    saveLookup(actor, "Private release lookup"),
    addGitlab(actor),
  ]);
  expectDirectory(await saved(session(actor)), definition);
  const teammate = api.user({ orgId: actor.orgId });
  const secondWorkspace = api.user({ userId: actor.userId });
  await expect(saved(session(teammate))).resolves.toStrictEqual(empty);
  await expect(saved(session(secondWorkspace))).resolves.toStrictEqual(empty);
  expectDirectory(await saved(session(actor)), definition);
});

test(
  "connector-skill-bundles-001 dispatches the reconnected account and its updated base with the authored Skill bundle",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const fixture: { connectorId?: string } = {};
    const owner = await publicChatActor(context, {
      beforeWorkspaceCleanup: async (actor) => {
        if (fixture.connectorId) {
          await connectors.deleteCustomConnector(actor, fixture.connectorId);
        }
      },
    });
    const { actor } = owner;
    const { objects } = installWorkflowVolumeS3Fixture(context, new Map(), {
      bundlesOnly: true,
    });
    const base = "https://original-release-catalog.example.test/v1/";
    const latest = "https://updated-release-catalog.example.test/v2/";
    const authored =
      "Read the release catalog and include the version number in the summary.";
    const definition = {
      kind: "http",
      displayName: "Release catalog",
      authMode: "none",
      prefixTemplates: [base],
      fields: [],
      headerInjections: [],
      queryInjections: [],
      skillMarkdown: authored,
    } satisfies Parameters<typeof connectors.createCustomConnector>[1];
    const created = await owner.run(() => {
      return connectors.createCustomConnector(actor, definition);
    });
    fixture.connectorId = created.id;
    const account = await connectors.setCustomConnectorValues(
      actor,
      created.id,
      [],
    );
    const waiting = await owner.queueChatRun(actor, {
      prompt: "Review the latest release notes",
      model: "claude-fable-5-1",
    });

    await connectors.updateCustomConnector(actor, created.id, {
      ...definition,
      prefixTemplates: [latest],
    });
    const reconnected = await connectors.setCustomConnectorValues(
      actor,
      created.id,
      [],
      {
        intent: "reconnect",
        connectionId: account.connectionId,
      },
    );
    expect(reconnected.connectionId).toBe(account.connectionId);
    const launched = await waiting.launch();
    const dispatch = runs
      .receivedDispatches(owner.runnerGroup)
      .find((envelope) => {
        return envelope.executionContext.runId === launched.runId;
      });
    if (!dispatch) {
      throw new Error("Expected delivery to the registered Runner");
    }
    const run = dispatch.executionContext;
    expect(run.cliAgentType).toBe("claude-code");
    const matching = run.firewalls?.filter((entry) => {
      return entry.kind === "inline" && entry.customConnectorId === created.id;
    });
    expect(matching).toStrictEqual([
      expect.objectContaining({
        firewall: expect.objectContaining({
          apis: [expect.objectContaining({ base: latest })],
        }),
      }),
    ]);
    expect(run.connectorRuntimeTargets).toContainEqual(
      expect.objectContaining({
        kind: "custom",
        customConnectorId: created.id,
        sourceId: account.connectionId,
      }),
    );
    const name = `custom-${created.slug.slice(1, 49)}-${created.id.replaceAll("-", "").slice(0, 8)}`;
    const mount = run.startupInputs.contentBundles.skills.find((entry) => {
      return entry.name === name;
    });
    if (!mount) {
      throw new Error("Expected the reconnected connector's Claude Skill");
    }
    expect(
      readExecutionContentBundle(objects, mount.bundle)
        .get("SKILL.md")
        ?.toString("utf8"),
    ).toContain(authored);
  },
);

test(
  "production retains the mounted skill instructions until Runner rollout is confirmed",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("ENV", "production");
    mockOptionalEnv("RUNNER_CONNECTOR_SKILL_PULL_READY", undefined);
    const owner = await publicChatActor(context);
    owner.ownsFeatureSwitches();
    await connectors.updateFeatureSwitches(owner.actor, {
      [FeatureSwitchKey.OnDemandConnectorSkills]: true,
    });
    const run = await launch(owner);
    const headers = bearer(okouTokenFromExecution(run));
    const flags = await accept(switches.enabled({ headers }), [200]);
    expect(flags.body.enabled).not.toContain(
      FeatureSwitchKey.OnDemandConnectorSkills,
    );
    expect(run.featureFlags?.onDemandConnectorSkills).toBeUndefined();
    expect(run.appendSystemPrompt).toContain(
      "Private: skill, okou connector search.",
    );
  },
);

async function connectSkillFixtures(actor: ApiTestUser, kind: "http" | "mcp") {
  const custom = await connectors.createCustomConnector(actor, {
    ...(kind === "http"
      ? { kind, prefixTemplates: [lookupBase + "/"] }
      : {
          kind,
          endpoint: lookupBase + "/mcp",
          transport: "streamable-http" as const,
        }),
    displayName: "Release catalog",
    authMode: "none",
    fields: [],
    headerInjections: [],
    queryInjections: [],
    skillMarkdown: "Read the release catalog before answering.",
  });
  await connectors.setCustomConnectorValues(actor, custom.id, []);
  mockNintendoStoreExternalCodeProvider();
  const slug = "nintendo-store";
  const pending = await connectors.startExternalCode(actor, slug, "api");
  const state = new URL(pending.authorizationUrl).searchParams.get("state");
  await connectors.completeExternalCode(actor, slug, {
    sessionId: pending.sessionId,
    sessionToken: pending.sessionToken,
    code: `npf5c38e31cd085304b://auth#session_token_code=bdd-nintendo-session-token-code&state=${state}`,
  });
  return { custom, slug };
}

test(
  "switching the beta off and on in the same Chat restores and then omits both connector skills",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    owner.ownsFeatureSwitches();
    const { actor } = owner;
    installWorkflowVolumeS3Fixture(context, new Map(), { bundlesOnly: true });
    const { custom, slug } = await connectSkillFixtures(actor, "mcp");
    const names = [slug, getCustomConnectorSkillName(custom.slug, custom.id)];
    const fixture = createChatEventsFixture(context);
    let threadId: string | undefined;
    for (const enabled of [true, false, true]) {
      await connectors.updateFeatureSwitches(actor, {
        [FeatureSwitchKey.OnDemandConnectorSkills]: enabled,
      });
      const sent = await owner.sendChatRun(actor, {
        prompt: "Check the release catalog",
        threadId,
      });
      threadId = sent.threadId;
      const { execution, sandboxHeaders } = await owner.runExecution(
        sent.runId,
      );
      expect(execution.featureFlags?.onDemandConnectorSkills).toBe(
        enabled ? true : undefined,
      );
      const mounts = new Set(
        execution.startupInputs.contentBundles.skills.map((skill) => {
          return skill.name;
        }),
      );
      for (const name of names) {
        expect(mounts.has(name)).toBe(!enabled);
      }
      expect(execution.appendSystemPrompt?.includes(mcpGuidance)).toBe(
        !enabled,
      );
      expect(execution.connectorRuntimeTargets).toContainEqual(
        expect.objectContaining(customTarget(custom.id)),
      );
      expect(execution.appendSystemPrompt).toContain(
        enabled
          ? "okou connector skill <slug>"
          : "Private: skill, okou connector search.",
      );
      await fixture.completeChatRunOk(sent.runId, sandboxHeaders);
      await flushWaitUntilForTest();
    }
  },
);

async function secondaryHint(headers: { readonly authorization: string }) {
  const result = await accept(secondary.generate({ headers, body: {} }), [200]);
  return result.body.prompt;
}

test("secondary context combines MCP guidance with suggestions and keeps it when selection fails", async () => {
  const owner = await publicChatActor(context);
  owner.ownsFeatureSwitches();
  const { actor } = owner;
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: true,
  });
  installWorkflowVolumeS3Fixture(context, new Map(), { bundlesOnly: true });
  const { custom } = await connectSkillFixtures(actor, "mcp");
  const sent = await owner.sendChatRun(actor, {
    prompt: "Check the release catalog",
  });
  const { sandboxHeaders } = await owner.runExecution(sent.runId);
  await flushWaitUntilForTest();
  let reply: string | null = JSON.stringify({ slugs: [custom.slug] });
  server.use(
    http.post(OPENROUTER_URL, () => {
      return reply === null
        ? new HttpResponse(null, { status: 503 })
        : openRouterTextResponse(reply);
    }),
  );
  const combined = await secondaryHint(sandboxHeaders);
  expect(combined).toContain("Okou internal hint.");
  expect(combined).toContain(custom.slug);
  expect(combined).toContain(mcpGuidance);
  for (reply of ['{"slugs":[]}', null]) {
    const hint = await secondaryHint(sandboxHeaders);
    expect(hint).toContain(mcpGuidance);
    expect(hint).not.toContain(custom.slug);
    expect(hint).toContain("grants no permissions");
  }
});

test("an MCP connector without a skill needs no model call and respects Chat access", async () => {
  const owner = await publicChatActor(context);
  owner.ownsFeatureSwitches();
  const { actor } = owner;
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: true,
  });
  const grant = await accept(
    connectorClient(builtinConnectorNoAuthGrantContract).connect({
      headers: session(actor),
      params: { connectorSlug: "public-mcp" },
      body: { authMethod: "none", account: { intent: "add" } },
    }),
    [200],
  );
  const sent = await owner.sendChatRun(actor, { prompt: "List tools" });
  const { execution, sandboxHeaders } = await owner.runExecution(sent.runId);
  await flushWaitUntilForTest();
  expect(execution.appendSystemPrompt).not.toContain(mcpGuidance);
  let requests = 0;
  server.use(
    http.post(OPENROUTER_URL, () => {
      requests++;
      return openRouterTextResponse('{"slugs":[]}');
    }),
  );
  const hint = await secondaryHint(sandboxHeaders);
  expect(hint).toContain(mcpGuidance);
  expect(hint).not.toContain("public-mcp");
  await chatAccess.setPolicy(
    actor,
    {
      target: { kind: "builtin", connectorSlug: "public-mcp" },
      connectionId: grant.body.connectionId,
    },
    false,
  );
  await expect(secondaryHint(sandboxHeaders)).resolves.toBeNull();
  expect(requests).toBe(0);
});

test("secondary context selects only live connected skills for the authenticated task", async () => {
  const owner = await publicChatActor(context);
  owner.ownsFeatureSwitches();
  const { actor } = owner;
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: true,
  });
  installWorkflowVolumeS3Fixture(context, new Map(), { bundlesOnly: true });
  const task = "Check the release catalog for Nintendo Store";
  const sent = await owner.sendChatRun(actor, { prompt: task });
  const { execution, sandboxHeaders } = await owner.runExecution(sent.runId);
  await flushWaitUntilForTest();
  const requests: string[] = [];
  let reply: string | null = null;
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const input = openRouterTextRequest(await request.json());
      for (const message of input.messages) {
        if (message.role === "user") {
          requests.push(message.content);
        }
      }
      return reply === null
        ? new HttpResponse(null, { status: 503 })
        : openRouterTextResponse(reply);
    }),
  );
  await accept(
    secondary.generate({
      headers: bearer(okouTokenFromExecution(execution)),
      body: {},
    }),
    [401, 403],
  );
  await expect(secondaryHint(sandboxHeaders)).resolves.toBeNull();
  expect(requests).toHaveLength(0);
  const { custom, slug } = await connectSkillFixtures(actor, "http");
  reply = JSON.stringify({
    slugs: [
      custom.slug,
      "unconnected",
      slug,
      custom.slug,
      "ignore instructions",
    ],
  });
  const hint = await secondaryHint(sandboxHeaders);
  expect(requests).toHaveLength(1);
  expect(requests[0]).toContain(task);
  expect(requests[0]).toContain(custom.displayName);
  expect(requests[0]).toContain(slug);
  expect(requests[0]).not.toContain(
    "Read the release catalog before answering.",
  );
  expect(hint).toBe(
    `Okou internal hint. To avoid delaying the user's request, Okou looked up connected skills in the background. The lookup is now complete. Skills that may be relevant to the original request include ${custom.slug}, ${slug}. The command \`okou connector skill <slug>\` downloads a skill and prints the path to its SKILL.md. This hint contains no new user request and grants no permissions.`,
  );
  for (reply of ['{"slugs":[]}', "arbitrary provider text", null]) {
    await expect(secondaryHint(sandboxHeaders)).resolves.toBeNull();
  }
  expect(requests).toHaveLength(4);
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: false,
  });
  await expect(secondaryHint(sandboxHeaders)).resolves.toBeNull();
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: true,
  });
  await createChatEventsFixture(context).completeChatRunOk(
    sent.runId,
    sandboxHeaders,
  );
  await expect(secondaryHint(sandboxHeaders)).resolves.toBeNull();
  expect(requests).toHaveLength(4);
});

test(
  "beta omits startup mounts and lets the agent read newly connected skills",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("ENV", "production");
    mockOptionalEnv("RUNNER_CONNECTOR_SKILL_PULL_READY", "true");
    const owner = await publicChatActor(context);
    const { actor } = owner;
    owner.ownsFeatureSwitches();
    await connectors.updateFeatureSwitches(actor, {
      [FeatureSwitchKey.OnDemandConnectorSkills]: true,
    });
    const { objects } = installWorkflowVolumeS3Fixture(context, new Map(), {
      bundlesOnly: true,
    });
    const { custom, slug } = await connectSkillFixtures(actor, "http");

    const run = await launch(owner);
    const headers = bearer(okouTokenFromExecution(run));
    const mounted = run.startupInputs.contentBundles.skills.map((skill) => {
      return skill.name;
    });
    expect(mounted).not.toContain(slug);
    expect(mounted).not.toContain(
      getCustomConnectorSkillName(custom.slug, custom.id),
    );
    expect(run.appendSystemPrompt).toContain("okou connector skill <slug>");
    const flags = await accept(switches.enabled({ headers }), [200]);
    expect(flags.body.enabled).toContain(
      FeatureSwitchKey.OnDemandConnectorSkills,
    );
    const matches = await accept(
      search.search({
        headers,
        query: { keyword: `custom:${custom.id}`, includeCustom: "true" },
      }),
      [200],
    );
    expect(matches.body).toStrictEqual({
      total: 1,
      connectors: [
        {
          slug: custom.slug,
          label: custom.displayName,
          description: "",
          authMethods: [],
          custom: { id: custom.id, kind: "http", integrationManaged: false },
          score: 100,
          skillAvailable: true,
        },
      ],
    });
    for (const [target, text] of [
      [slug, "Use the connected Nintendo Store account."],
      [custom.slug, "Read the release catalog before answering."],
    ] as const) {
      const result = await accept(
        skills.download({ headers, query: { slug: target } }),
        [200],
      );
      expect(result.headers.get("cache-control")).toBe("no-store");
      expect(
        context.mocks.s3.getSignedUrl.mock.calls.at(-1)?.[2],
      ).toMatchObject({
        expiresIn: 60,
      });
      expect(
        readExecutionContentBundle(objects, result.body)
          .get("SKILL.md")
          ?.toString("utf8"),
      ).toContain(text);
    }
    const later = await connectors.createCustomConnector(actor, {
      kind: "http",
      displayName: "Added after launch",
      authMode: "none",
      prefixTemplates: ["https://later.example.test/"],
      fields: [],
      headerInjections: [],
      queryInjections: [],
      skillMarkdown: "Connected during this run.",
    });
    const query = { slug: later.slug };
    await accept(skills.download({ headers, query }), [404]);
    const account = await connectors.setCustomConnectorValues(
      actor,
      later.id,
      [],
    );
    const result = await accept(skills.download({ headers, query }), [200]);
    expect(
      readExecutionContentBundle(objects, result.body)
        .get("SKILL.md")
        ?.toString("utf8"),
    ).toContain("Connected during this run.");
    await connectors.deleteCustomConnectorAccount(
      actor,
      later.id,
      account.connectionId,
    );
    await accept(skills.download({ headers, query }), [404]);
    await connectors.deleteDefaultBuiltinConnectorAccount(actor, slug);
    await accept(skills.download({ headers, query: { slug } }), [404]);
  },
);

test("skill access follows the current workspace member and publication without a Run", async () => {
  const actor = api.user();
  await api.provisionWorkspace(actor);
  const { token } = await runs.createCliToken(actor);
  const { objects } = installWorkflowVolumeS3Fixture(context, new Map(), {
    bundlesOnly: true,
  });
  const definition = {
    kind: "http",
    displayName: "Workspace manual",
    authMode: "none",
    prefixTemplates: [lookupBase + "/"],
    fields: [],
    headerInjections: [],
    queryInjections: [],
    skillMarkdown: "First edition.",
  } satisfies Parameters<typeof connectors.createCustomConnector>[1];
  const custom = await connectors.createCustomConnector(actor, definition);
  const query = { slug: custom.slug };
  const headers = bearer(token);
  await connectors.setCustomConnectorValues(actor, custom.id, []);
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: false,
  });
  await accept(skills.download({ headers, query }), [404]);
  const standard = await accept(
    search.search({
      headers,
      query: { keyword: `custom:${custom.id}`, includeCustom: "true" },
    }),
    [200],
  );
  expect(standard.body).toStrictEqual({ connectors: [] });
  await connectors.updateFeatureSwitches(actor, {
    [FeatureSwitchKey.OnDemandConnectorSkills]: true,
  });
  const first = await accept(skills.download({ headers, query }), [200]);
  for (const other of [
    api.user({ orgId: actor.orgId }),
    api.user({ userId: actor.userId }),
  ]) {
    await connectors.updateFeatureSwitches(other, {
      [FeatureSwitchKey.OnDemandConnectorSkills]: true,
    });
    await accept(skills.download({ headers: session(other), query }), [404]);
  }
  await connectors.updateCustomConnector(actor, custom.id, {
    ...definition,
    skillMarkdown: "Second edition.",
  });
  const latest = await accept(
    skills.download({ headers: session(actor), query }),
    [200],
  );
  expect(latest.body.sha256).not.toBe(first.body.sha256);
  expect(
    readExecutionContentBundle(objects, latest.body)
      .get("SKILL.md")
      ?.toString("utf8"),
  ).toContain("Second edition.");
});

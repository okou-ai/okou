import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import {
  createServer,
  type IncomingMessage,
  type ServerResponse,
} from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test, type TestContext } from "node:test";
import { fileURLToPath } from "node:url";

import {
  bootstrapRunnerAccounts,
  RUNNER_BOOTSTRAP_ROLES,
  type RunnerBootstrapRole,
  type RunnerBootstrapTarget,
} from "./runner-bootstrap";

interface RecordedRequest {
  readonly role: RunnerBootstrapRole;
  readonly method: string;
  readonly path: string;
  readonly requestId: string;
  readonly bypassSecret: string | undefined;
  readonly body: unknown;
}

interface MockProviderEntry {
  type: string;
  isActive: boolean;
  needsReconnect: boolean;
  accountEmail: string | null;
  planType: string | null;
}

interface ExtraModelEntry {
  readonly model: string;
  readonly modelProviderId: string | null;
  readonly memberEffective: {
    readonly providerType: string;
    readonly credentialScope: string;
  };
}

interface RoleState {
  providers: MockProviderEntry[];
  extraModels: readonly ExtraModelEntry[];
  selectedModel: string | null | undefined;
  realAgentInPreview: boolean | undefined;
  includeDefaultModel?: boolean;
  invalidAuto?: boolean;
}

type RoleStateOverride = Omit<Partial<RoleState>, "providers"> & {
  readonly providers?: readonly MockProviderEntry[];
};

const ROLE_TOKENS: Record<RunnerBootstrapRole, string> = {
  "runner-mock-claude": "private_token_mock_claude",
  "runner-real-codex": "private_token_real_codex",
  "runner-real-codex-built-in": "private_token_real_codex_built_in",
};

const TOKEN_TO_ROLE = new Map<string, RunnerBootstrapRole>(
  Object.entries(ROLE_TOKENS).map(([role, token]) => [
    `Bearer ${token}`,
    role as RunnerBootstrapRole,
  ]),
);

function createRoleState(overrides: RoleStateOverride = {}): RoleState {
  const { providers, ...rest } = overrides;
  return {
    providers: providers ? [...providers] : [],
    extraModels: [],
    selectedModel: undefined,
    realAgentInPreview: undefined,
    ...rest,
  };
}

function claudeProvider(
  overrides: Partial<MockProviderEntry> = {},
): MockProviderEntry {
  return {
    type: "claude-code-oauth-token",
    isActive: true,
    needsReconnect: false,
    accountEmail: null,
    planType: null,
    ...overrides,
  };
}

function codexProvider(
  overrides: Partial<MockProviderEntry> = {},
): MockProviderEntry {
  return {
    type: "codex-oauth-token",
    isActive: true,
    needsReconnect: false,
    accountEmail: "mock-codex@vm0-e2e.ai",
    planType: "plus",
    ...overrides,
  };
}

function modelsForRole(state: RoleState) {
  const models: unknown[] = [
    {
      model: state.invalidAuto ? "retired-model" : "auto",
      modelProviderId: null,
      memberEffective: { providerType: "built-in", credentialScope: "org" },
    },
  ];
  for (const provider of state.providers) {
    if (provider.type === "claude-code-oauth-token") {
      models.push(
        {
          model: "claude-sonnet-5-5",
          modelProviderId: "prov_claude",
          memberEffective: {
            providerType: "claude-code-oauth-token",
            credentialScope: "member",
          },
        },
        {
          model: "claude-opus-5-5",
          modelProviderId: "prov_claude",
          memberEffective: {
            providerType: "claude-code-oauth-token",
            credentialScope: "member",
          },
        },
      );
    } else if (provider.type === "codex-oauth-token") {
      models.push(
        {
          model: "gpt-6-astra",
          modelProviderId: "prov_codex",
          memberEffective: {
            providerType: "codex-oauth-token",
            credentialScope: "member",
          },
        },
        {
          model: "gpt-5-6",
          modelProviderId: "prov_codex",
          memberEffective: {
            providerType: "codex-oauth-token",
            credentialScope: "member",
          },
        },
      );
    }
  }
  models.push(...state.extraModels);
  return {
    ...(state.includeDefaultModel ? { defaultModel: "auto" } : {}),
    models,
  };
}

async function readJsonBody(request: IncomingMessage): Promise<unknown> {
  const chunks: Buffer[] = [];
  for await (const chunk of request) {
    chunks.push(Buffer.from(chunk));
  }
  if (chunks.length === 0) {
    return null;
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function sendJson(response: ServerResponse, body: unknown, status = 200): void {
  response.statusCode = status;
  response.setHeader("content-type", "application/json");
  response.end(JSON.stringify(body));
}

async function withMockPreviewApi<T>(
  options: {
    readonly states?: Partial<Record<RunnerBootstrapRole, RoleStateOverride>>;
    readonly intercept?: (
      recorded: RecordedRequest,
      response: ServerResponse,
    ) => boolean;
  },
  run: (
    apiUrl: string,
    targets: readonly RunnerBootstrapTarget[],
    requests: readonly RecordedRequest[],
    states: Record<RunnerBootstrapRole, RoleState>,
  ) => Promise<T>,
): Promise<T> {
  const states: Record<RunnerBootstrapRole, RoleState> = {
    "runner-mock-claude": createRoleState(
      options.states?.["runner-mock-claude"],
    ),
    "runner-real-codex": createRoleState(options.states?.["runner-real-codex"]),
    "runner-real-codex-built-in": createRoleState(
      options.states?.["runner-real-codex-built-in"],
    ),
  };
  const requests: RecordedRequest[] = [];
  const server = createServer(async (request, response) => {
    const auth = request.headers.authorization;
    const role = auth ? TOKEN_TO_ROLE.get(auth) : undefined;
    if (!role) {
      sendJson(response, { error: "PRIVATE_UNAUTHORIZED" }, 401);
      return;
    }
    const method = request.method ?? "GET";
    const path = request.url ?? "/";
    const requestId = String(request.headers["x-client-request-id"] ?? "");
    const bypassSecret =
      typeof request.headers["x-vercel-protection-bypass"] === "string"
        ? request.headers["x-vercel-protection-bypass"]
        : undefined;
    const body = await readJsonBody(request);
    const recorded: RecordedRequest = {
      role,
      method,
      path,
      requestId,
      bypassSecret,
      body,
    };
    requests.push(recorded);

    if (options.intercept?.(recorded, response)) {
      return;
    }

    const state = states[role];
    if (method === "GET" && path === "/api/me/model-providers") {
      sendJson(response, { modelProviders: state.providers });
      return;
    }
    if (method === "GET" && path === "/api/run-models") {
      sendJson(response, modelsForRole(state));
      return;
    }
    if (method === "PUT" && path === "/api/user-model-preference") {
      const payload = body as { selectedModel: string | null };
      state.selectedModel = payload.selectedModel;
      sendJson(response, payload);
      return;
    }
    if (method === "POST" && path === "/api/feature-switches") {
      const payload = body as { switches: { _realAgentInPreview: boolean } };
      state.realAgentInPreview = payload.switches._realAgentInPreview;
      sendJson(response, { effectiveSwitches: payload.switches });
      return;
    }
    if (method === "POST" && path === "/api/me/model-providers") {
      const payload = body as {
        type: string;
        secret?: string;
        authMethod?: string;
        secrets?: { CODEX_AUTH_JSON?: string };
      };
      if (payload.type === "claude-code-oauth-token") {
        state.providers.push(claudeProvider());
      } else if (payload.type === "codex-oauth-token") {
        const authJson = JSON.parse(payload.secrets?.CODEX_AUTH_JSON ?? "{}");
        const idClaims = JSON.parse(
          Buffer.from(
            String(authJson.tokens?.id_token ?? "").split(".")[1] ?? "",
            "base64url",
          ).toString("utf8"),
        );
        state.providers.push(
          codexProvider({
            accountEmail: idClaims.email ?? null,
            planType:
              idClaims["https://api.openai.com/auth"]?.chatgpt_plan_type ??
              null,
          }),
        );
      }
      sendJson(response, { provider: { type: payload.type } }, 201);
      return;
    }
    sendJson(response, { error: "PRIVATE_NOT_FOUND" }, 404);
  });

  await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  const apiUrl = `http://127.0.0.1:${address.port}`;
  const targets: RunnerBootstrapTarget[] = RUNNER_BOOTSTRAP_ROLES.map(
    (config) => ({
      ...config,
      credential: { token: ROLE_TOKENS[config.role], apiUrl },
    }),
  );
  try {
    return await run(apiUrl, targets, requests, states);
  } finally {
    await new Promise<void>((resolve, reject) =>
      server.close((error) => (error ? reject(error) : resolve())),
    );
  }
}

function requestsFor(
  requests: readonly RecordedRequest[],
  role: RunnerBootstrapRole,
) {
  return requests.filter((request) => request.role === role);
}

test("fresh bootstrap verifies Auto defaults, pins mock runtime before synthetic subscriptions, and configures all three roles", async () => {
  await withMockPreviewApi({}, async (_apiUrl, targets, requests, states) => {
    await bootstrapRunnerAccounts(targets, {
      vercelAutomationBypassSecret: "private_preview_bypass",
    });

    for (const request of requests) {
      assert.equal(request.bypassSecret, "private_preview_bypass");
      assert.match(request.requestId, /^[0-9a-f-]{36}$/);
    }

    const mockRequests = requestsFor(requests, "runner-mock-claude");
    assert.deepEqual(
      mockRequests.map(({ method, path }) => `${method} ${path}`),
      [
        "GET /api/me/model-providers",
        "GET /api/run-models",
        "PUT /api/user-model-preference",
        "POST /api/feature-switches",
        "POST /api/me/model-providers",
        "POST /api/me/model-providers",
        "GET /api/run-models",
      ],
    );
    assert.deepEqual(mockRequests[2].body, {
      selectedModel: null,
      serviceTier: null,
    });
    assert.deepEqual(mockRequests[3].body, {
      switches: { _realAgentInPreview: false },
    });
    assert.deepEqual(mockRequests[4].body, {
      type: "claude-code-oauth-token",
      secret: "mock-oauth-token-for-e2e",
    });
    const codexBody = mockRequests[5].body as {
      type: string;
      authMethod: string;
      secrets: { CODEX_AUTH_JSON: string };
    };
    assert.equal(codexBody.type, "codex-oauth-token");
    assert.equal(codexBody.authMethod, "auth_json");
    const authJson = JSON.parse(codexBody.secrets.CODEX_AUTH_JSON);
    assert.equal(authJson.OPENAI_API_KEY, null);
    assert.equal(authJson.tokens.account_id, "e2e-mock-codex");
    const idClaims = JSON.parse(
      Buffer.from(authJson.tokens.id_token.split(".")[1], "base64url").toString(
        "utf8",
      ),
    );
    assert.equal(idClaims.email, "mock-codex@vm0-e2e.ai");
    assert.equal(
      idClaims["https://api.openai.com/auth"].chatgpt_account_id,
      "e2e-mock-codex",
    );
    assert.equal(
      idClaims["https://api.openai.com/auth"].chatgpt_plan_type,
      "plus",
    );

    for (const role of [
      "runner-real-codex",
      "runner-real-codex-built-in",
    ] as const) {
      const roleRequests = requestsFor(requests, role);
      assert.deepEqual(
        roleRequests.map(({ method, path, body }) => ({ method, path, body })),
        [
          { method: "GET", path: "/api/run-models", body: null },
          {
            method: "PUT",
            path: "/api/user-model-preference",
            body: { selectedModel: null, serviceTier: null },
          },
          {
            method: "POST",
            path: "/api/feature-switches",
            body: { switches: { _realAgentInPreview: true } },
          },
        ],
      );
    }

    assert.equal(states["runner-mock-claude"].realAgentInPreview, false);
    assert.equal(states["runner-mock-claude"].providers.length, 2);
    assert.equal(states["runner-real-codex"].realAgentInPreview, true);
    assert.equal(states["runner-real-codex-built-in"].realAgentInPreview, true);
  });
});

test("rerun after late failure reaches remaining accounts without duplicating mock providers", async () => {
  await withMockPreviewApi(
    {
      states: {
        "runner-mock-claude": {
          providers: [claudeProvider(), codexProvider()],
          selectedModel: null,
          realAgentInPreview: false,
        },
        "runner-real-codex": {
          selectedModel: null,
          realAgentInPreview: true,
        },
      },
    },
    async (_apiUrl, targets, requests, states) => {
      await bootstrapRunnerAccounts(targets);

      const mockRequests = requestsFor(requests, "runner-mock-claude");
      assert.deepEqual(
        mockRequests.map(({ method, path }) => `${method} ${path}`),
        [
          "GET /api/me/model-providers",
          "GET /api/run-models",
          "PUT /api/user-model-preference",
          "POST /api/feature-switches",
        ],
      );
      assert.equal(states["runner-mock-claude"].providers.length, 2);
      assert.equal(states["runner-real-codex-built-in"].selectedModel, null);
      assert.equal(
        states["runner-real-codex-built-in"].realAgentInPreview,
        true,
      );
    },
  );
});

for (const [label, initialProvider, missingType] of [
  ["Claude-only partial setup", claudeProvider(), "codex-oauth-token"],
  ["Codex-only partial setup", codexProvider(), "claude-code-oauth-token"],
] as const) {
  test(`rerun after ${label} provisions only the missing provider`, async () => {
    await withMockPreviewApi(
      {
        states: {
          "runner-mock-claude": {
            providers: [initialProvider],
          },
        },
      },
      async (_apiUrl, targets, requests, states) => {
        await bootstrapRunnerAccounts(targets);

        const providerWrites = requestsFor(
          requests,
          "runner-mock-claude",
        ).filter(
          (request) =>
            request.method === "POST" &&
            request.path === "/api/me/model-providers",
        );
        assert.equal(providerWrites.length, 1);
        assert.equal(
          (providerWrites[0].body as { type: string }).type,
          missingType,
        );
        assert.equal(states["runner-mock-claude"].providers.length, 2);
      },
    );
  });
}

for (const [label, statesOverride, expectedError] of [
  [
    "noncanonical Auto entry",
    { "runner-real-codex": { invalidAuto: true } },
    /runner-real-codex: GET \/api\/run-models did not return a canonical Auto entry/,
  ],
  [
    "legacy defaultModel field",
    { "runner-real-codex-built-in": { includeDefaultModel: true } },
    /runner-real-codex-built-in: GET \/api\/run-models did not return a canonical Auto entry/,
  ],
  [
    "unexpected extra model on fresh mock account",
    {
      "runner-mock-claude": {
        extraModels: [
          {
            model: "claude-sonnet-5-5",
            modelProviderId: "prov_unexpected",
            memberEffective: {
              providerType: "claude-code-oauth-token",
              credentialScope: "member",
            },
          },
        ],
      },
    },
    /runner-mock-claude: GET \/api\/run-models returned unexpected models for a fresh account/,
  ],
  [
    "unexpected extra model on real Auto account",
    {
      "runner-real-codex": {
        providers: [claudeProvider()],
      },
    },
    /runner-real-codex: GET \/api\/run-models returned unexpected models for a fresh account/,
  ],
  [
    "model outside connected provider set on partial rerun",
    {
      "runner-mock-claude": {
        providers: [claudeProvider()],
        extraModels: [
          {
            model: "gpt-6-astra",
            modelProviderId: "prov_unconnected",
            memberEffective: {
              providerType: "codex-oauth-token",
              credentialScope: "member",
            },
          },
        ],
      },
    },
    /runner-mock-claude: GET \/api\/run-models returned a model outside the connected personal providers/,
  ],
  [
    "duplicate mock providers",
    {
      "runner-mock-claude": {
        providers: [claudeProvider(), claudeProvider()],
      },
    },
    /runner-mock-claude: GET \/api\/me\/model-providers returned duplicate claude-code-oauth-token providers/,
  ],
  [
    "unexpected provider type",
    {
      "runner-mock-claude": {
        providers: [claudeProvider({ type: "antigravity" })],
      },
    },
    /runner-mock-claude: GET \/api\/me\/model-providers returned an unexpected provider type/,
  ],
  [
    "unhealthy existing provider",
    {
      "runner-mock-claude": {
        providers: [claudeProvider({ needsReconnect: true })],
      },
    },
    /runner-mock-claude: GET \/api\/me\/model-providers returned an unhealthy claude-code-oauth-token provider/,
  ],
  [
    "unexpected Codex identity",
    {
      "runner-mock-claude": {
        providers: [codexProvider({ accountEmail: "other@example.com" })],
      },
    },
    /runner-mock-claude: GET \/api\/me\/model-providers returned an unexpected Codex mock identity/,
  ],
] as const) {
  test(`rejects ${label} before mutating that account`, async () => {
    await withMockPreviewApi(
      { states: statesOverride },
      async (_apiUrl, targets, requests) => {
        const failedRole = Object.keys(statesOverride)[0] as RunnerBootstrapRole;
        await assert.rejects(
          bootstrapRunnerAccounts(targets),
          expectedError,
        );
        const writes = requestsFor(requests, failedRole).filter(
          (request) => request.method !== "GET",
        );
        assert.deepEqual(writes, []);
      },
    );
  });
}

test("retries transient preview-gateway non-JSON 404 on PUT /api/user-model-preference with the same request ID", async () => {
  let missedRequestId: string | undefined;
  let observedRetryId: string | undefined;
  await withMockPreviewApi(
    {
      intercept(recorded, response) {
        if (
          recorded.role === "runner-real-codex-built-in" &&
          recorded.method === "PUT" &&
          recorded.path === "/api/user-model-preference"
        ) {
          if (!missedRequestId) {
            missedRequestId = recorded.requestId;
            response.statusCode = 404;
            response.setHeader("x-vm0-preview-gateway", "1");
            response.setHeader("content-type", "text/plain");
            response.end("PRIVATE_EDGE_ERROR");
            return true;
          }
          observedRetryId = recorded.requestId;
        }
        return false;
      },
    },
    async (_apiUrl, targets, requests, states) => {
      await bootstrapRunnerAccounts(targets);
      assert.ok(missedRequestId);
      assert.equal(observedRetryId, missedRequestId);
      const preferenceWrites = requestsFor(
        requests,
        "runner-real-codex-built-in",
      ).filter(
        (request) =>
          request.method === "PUT" &&
          request.path === "/api/user-model-preference",
      );
      assert.equal(preferenceWrites.length, 2);
      assert.equal(
        states["runner-real-codex-built-in"].realAgentInPreview,
        true,
      );
    },
  );
});

for (const [label, responseHeaders, body, expectedAttempts, expectedDetail] of [
  [
    "API JSON 404",
    { "x-vm0-preview-gateway": "1", "content-type": "application/json" },
    JSON.stringify({ error: "PRIVATE_API_BODY" }),
    1,
    "preview_gateway=true, json=true",
  ],
  [
    "unmarked 404",
    { "content-type": "text/plain" },
    "PRIVATE_HOST_BODY",
    1,
    "preview_gateway=false, json=false",
  ],
  [
    "gateway 404 with Retry-After",
    {
      "x-vm0-preview-gateway": "1",
      "content-type": "text/plain",
      "retry-after": "5",
    },
    "PRIVATE_RATE_LIMIT_BODY",
    1,
    "preview_gateway=true, json=false",
  ],
  [
    "persistent gateway 404",
    { "x-vm0-preview-gateway": "1", "content-type": "text/plain" },
    "PRIVATE_PERSISTENT_EDGE_BODY",
    4,
    "preview_gateway=true, json=false",
  ],
] as const) {
  test(`${label} fails after ${expectedAttempts} attempt(s) with safe role, path, and status diagnostics`, async () => {
    let attempts = 0;
    await withMockPreviewApi(
      {
        intercept(recorded, response) {
          if (
            recorded.role === "runner-real-codex-built-in" &&
            recorded.method === "PUT" &&
            recorded.path === "/api/user-model-preference"
          ) {
            attempts += 1;
            response.statusCode = 404;
            for (const [name, value] of Object.entries(responseHeaders)) {
              response.setHeader(name, value);
            }
            response.end(body);
            return true;
          }
          return false;
        },
      },
      async (_apiUrl, targets) => {
        let caught: unknown;
        try {
          await bootstrapRunnerAccounts(targets, {
            vercelAutomationBypassSecret: "private_bypass_secret",
          });
        } catch (error) {
          caught = error;
        }
        assert.ok(caught instanceof Error);
        assert.equal(attempts, expectedAttempts);
        assert.ok(
          caught.message.includes(
            `runner-real-codex-built-in: PUT /api/user-model-preference failed with HTTP 404 (${expectedDetail})`,
          ),
          caught.message,
        );
        assert.match(caught.message, /request_id=[0-9a-f-]{36}/);
        assert.doesNotMatch(caught.message, /PRIVATE_|private_/);
      },
    );
  });
}

async function runBootstrapCli(
  context: TestContext,
  files: Partial<Record<RunnerBootstrapRole, unknown>>,
) {
  const directory = await mkdtemp(join(tmpdir(), "runner-bootstrap-cli-"));
  context.after(() => rm(directory, { recursive: true, force: true }));
  for (const [role, payload] of Object.entries(files)) {
    await writeFile(
      join(directory, `e2e-api-credentials-${role}.json`),
      typeof payload === "string" ? payload : JSON.stringify(payload),
    );
  }
  return await new Promise<{
    code: string | number;
    stdout: string;
    stderr: string;
  }>((resolve) => {
    execFile(
      process.execPath,
      ["--import", "tsx", "playwright/runner-bootstrap.ts", directory],
      {
        cwd: fileURLToPath(new URL("../../", import.meta.url)),
        timeout: 15_000,
        env: {
          PATH: process.env.PATH,
          VERCEL_AUTOMATION_BYPASS_SECRET: "private_cli_bypass",
        },
      },
      (error, stdout, stderr) =>
        resolve({ code: error ? (error.code ?? -1) : 0, stdout, stderr }),
    );
  });
}

test("CLI bootstraps all three credential files and redacts tokens from output", async (context) => {
  await withMockPreviewApi({}, async (apiUrl) => {
    const result = await runBootstrapCli(context, {
      "runner-mock-claude": {
        token: ROLE_TOKENS["runner-mock-claude"],
        apiUrl,
      },
      "runner-real-codex": {
        token: ROLE_TOKENS["runner-real-codex"],
        apiUrl,
      },
      "runner-real-codex-built-in": {
        token: ROLE_TOKENS["runner-real-codex-built-in"],
        apiUrl,
      },
    });
    assert.equal(result.code, 0, result.stderr);
    assert.doesNotMatch(result.stdout + result.stderr, /private_/i);
  });
});

test("CLI rejects duplicate tokens and mismatched origins before any network request", async (context) => {
  await withMockPreviewApi({}, async (apiUrl, _targets, requests) => {
    const duplicateTokens = await runBootstrapCli(context, {
      "runner-mock-claude": { token: "private_shared_token", apiUrl },
      "runner-real-codex": { token: "private_shared_token", apiUrl },
      "runner-real-codex-built-in": { token: "private_unique_token", apiUrl },
    });
    assert.equal(duplicateTokens.code, 1);
    assert.match(duplicateTokens.stderr, /distinct runner credentials/);
    assert.doesNotMatch(duplicateTokens.stderr, /private_/i);

    const mismatchedOrigin = await runBootstrapCli(context, {
      "runner-mock-claude": {
        token: ROLE_TOKENS["runner-mock-claude"],
        apiUrl,
      },
      "runner-real-codex": {
        token: ROLE_TOKENS["runner-real-codex"],
        apiUrl: "https://other-preview.example",
      },
      "runner-real-codex-built-in": {
        token: ROLE_TOKENS["runner-real-codex-built-in"],
        apiUrl,
      },
    });
    assert.equal(mismatchedOrigin.code, 1);
    assert.match(mismatchedOrigin.stderr, /same preview API origin/);
    assert.deepEqual(requests, []);
  });
});

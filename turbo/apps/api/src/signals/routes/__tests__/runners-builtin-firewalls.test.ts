import {
  BUILTIN_FIREWALL_CATALOG_MAX_BYTES,
  runnersBuiltinFirewallsResolveContract,
  type RunnerBuiltinFirewallsResolveResponse,
} from "@okouai/api-contracts/contracts/runners";
import { MODEL_PROVIDER_FIREWALL_CONFIGS } from "@okouai/api-contracts/contracts/model-provider-firewalls";
import {
  createRunnerRuntimeFirewallCatalog,
  projectRunnerConnectorFirewall,
  projectRunnerRuntimeFirewall,
} from "@okouai/connectors/firewall-metadata/runner-runtime-catalog";
import { describe, expect, it } from "vitest";

import { createAppWithRoutes } from "../../../app-factory-core";
import { setupAppWithRoutes } from "../../../__tests__/test-app";
import { accept, testContext } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { API_TEST_CONNECTOR_CATALOG } from "../../../test-fixtures/connector-catalog";
import { runnersRoutes } from "../runners";

const context = testContext();
const OFFICIAL_RUNNER_AUTHORIZATION =
  "Bearer vm0_official_abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
const CLAUDE_CODE_OAUTH_TOKEN_AUTH_HEADER = [
  "Bearer $",
  "{{ secrets.CLAUDE_CODE_OAUTH_TOKEN }}",
].join("");
const CHATGPT_ACCESS_TOKEN_AUTH_HEADER = [
  "Bearer $",
  "{{ secrets.CHATGPT_ACCESS_TOKEN }}",
].join("");
const CHATGPT_ACCOUNT_ID_AUTH_HEADER = [
  "$",
  "{{ secrets.CHATGPT_ACCOUNT_ID }}",
].join("");
const EXPECTED_RUNNER_FIREWALL_CATALOG = createRunnerRuntimeFirewallCatalog([
  ...API_TEST_CONNECTOR_CATALOG.connectors.flatMap((connector) => {
    const firewall = projectRunnerConnectorFirewall(connector);
    return firewall === null ? [] : [firewall];
  }),
  ...Object.values(MODEL_PROVIDER_FIREWALL_CONFIGS).map((firewall) => {
    return projectRunnerRuntimeFirewall(firewall);
  }),
]);

function compareStrings(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

function client() {
  return setupAppWithRoutes({ context, routes: runnersRoutes })(
    runnersBuiltinFirewallsResolveContract,
  );
}

function rawApp() {
  return createAppWithRoutes({ signal: context.signal, routes: runnersRoutes });
}

describe("runner builtin firewall resolver", () => {
  it("validates a full catalog against both the active generation and the serving build", async () => {
    mockEnv("GIT_COMMIT_SHA", "a".repeat(40));
    const headers = { authorization: OFFICIAL_RUNNER_AUTHORIZATION };
    const full = await accept(client().get({ headers }), [200]);
    const validator = full.headers.get("etag");
    if (validator === null) {
      throw new Error("expected full-catalog validator");
    }
    const conditionalHeaders = {
      ...headers,
      "if-none-match": validator,
    };

    await accept(client().get({ headers: conditionalHeaders }), [304]);
    await accept(
      client().get({
        headers: {
          ...headers,
          "if-none-match": `"other,tag", ${validator.slice(2)}`,
        },
      }),
      [304],
    );
    const selected = await accept(
      client().resolve({
        headers,
        body: { names: ["github"] },
      }),
      [200],
    );
    expect(Object.keys(selected.body.firewalls)).toStrictEqual(["github"]);
    expect(selected.body.catalogDigest).toBe(full.body.catalogDigest);

    // An API deploy can change the projection without changing the DB pointer.
    mockEnv("GIT_COMMIT_SHA", "b".repeat(40));
    const deployed = await accept(
      client().get({ headers: conditionalHeaders }),
      [200],
    );
    expect(deployed.body).toStrictEqual(full.body);
    const deployedValidator = deployed.headers.get("etag");
    expect(deployedValidator).toMatch(/^W\/"[a-f0-9]{64}"$/u);
    expect(deployedValidator).not.toBe(validator);
  });

  it("publishes source-specific placeholders for authenticated MCP firewalls", async () => {
    const response = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: {
          names: [
            "automatic-mcp-oauth",
            "automatic-mcp-query",
            "manual-mcp",
            "public-mcp",
          ],
        },
      }),
      [200],
    );

    const { firewalls } = response.body;
    expect(firewalls["automatic-mcp-oauth"]?.placeholders).toStrictEqual({
      MCP_ACCESS_TOKEN: "OkouConnectorfcb2a95b37ac1d878635",
    });
    expect(firewalls["automatic-mcp-query"]?.placeholders).toStrictEqual({
      MCP_ACCESS_TOKEN: "OkouConnector216093f2b5437666c3e0",
    });
    expect(firewalls["manual-mcp"]?.placeholders).toStrictEqual({
      MCP_API_KEY: "OkouConnector82e9b080a665d4a56d3e",
    });
    expect(firewalls["public-mcp"]).not.toHaveProperty("placeholders");
  });

  it("requires runner authentication", async () => {
    const get = await accept(
      client().get({ headers: { "if-none-match": "*" } }),
      [401],
    );
    expect(get.body.error.code).toBe("UNAUTHORIZED");

    const resolve = await accept(
      client().resolve({
        headers: {},
        body: { names: ["github"] },
      }),
      [401],
    );

    expect(resolve.body.error.code).toBe("UNAUTHORIZED");
  });

  it("rejects unknown builtin firewall names and preserves subsequent valid resolution", async () => {
    const response = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: { names: ["github", "not-a-builtin-firewall"] },
      }),
      [400],
    );

    expect(response.body.error.message).toBe(
      "Unknown builtin firewall: not-a-builtin-firewall",
    );

    const resolved = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: { names: ["github"] },
      }),
      [200],
    );
    expect(resolved.body).toStrictEqual({
      catalogDigest: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
      catalogVersion: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
      firewalls: { github: EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls.github },
    });
  });

  it("resolves connector and model-provider builtin firewalls", async () => {
    const response = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: {
          names: [
            "github",
            "gitlab",
            "gitlab",
            "model-provider:claude-code-oauth-token",
          ],
        },
      }),
      [200],
    );
    const body: RunnerBuiltinFirewallsResolveResponse = response.body;

    expect(body.catalogDigest).toBe(
      EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
    );
    expect(body.catalogVersion).toBe(
      EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
    );
    expect(Object.keys(body.firewalls).sort()).toStrictEqual([
      "github",
      "gitlab",
      "model-provider:claude-code-oauth-token",
    ]);
    expect(body.firewalls.github?.name).toBe("github");
    expect(body.firewalls.github).not.toHaveProperty("placeholders");
    expect(body.firewalls.gitlab?.placeholders).toStrictEqual({
      GITLAB_TOKEN: "fixture-gitlab-token",
    });
    expect(
      body.firewalls["model-provider:claude-code-oauth-token"]?.placeholders,
    ).toStrictEqual(
      MODEL_PROVIDER_FIREWALL_CONFIGS["claude-code-oauth-token"].placeholders,
    );
    expect(
      body.firewalls["model-provider:claude-code-oauth-token"]?.apis[0],
    ).toStrictEqual({
      base: "https://api.anthropic.com/v1/messages",
      auth: {
        headers: {
          Authorization: CLAUDE_CODE_OAUTH_TOKEN_AUTH_HEADER,
        },
      },
      permissions: [],
    });
  });

  it("publishes the Codex OAuth backend API firewall to Runner", async () => {
    const name = "model-provider:codex-oauth-token";
    const response = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: { names: [name] },
      }),
      [200],
    );

    expect(response.body.firewalls[name]?.apis).toStrictEqual([
      {
        base: "https://chatgpt.com/backend-api",
        auth: {
          headers: {
            Authorization: CHATGPT_ACCESS_TOKEN_AUTH_HEADER,
            "ChatGPT-Account-ID": CHATGPT_ACCOUNT_ID_AUTH_HEADER,
          },
        },
        permissions: [
          {
            name: "codex:api",
            rules: ["GET /{path*}", "POST /{path*}"],
          },
        ],
      },
      {
        base: "https://auth.openai.com",
        auth: { headers: {} },
        permissions: [],
      },
    ]);
  });

  it("handles concurrent full generated builtin firewall catalog resolves", async () => {
    const responses = await Promise.all(
      Array.from({ length: 3 }, () => {
        return accept(
          client().resolve({
            headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
            body: {},
          }),
          [200],
        );
      }),
    );

    for (const response of responses) {
      const body: RunnerBuiltinFirewallsResolveResponse = response.body;
      expect(body.catalogDigest).toBe(
        EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
      );
      expect(body.catalogVersion).toBe(
        EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
      );
      expect(Object.keys(body.firewalls).sort(compareStrings)).toStrictEqual([
        ...EXPECTED_RUNNER_FIREWALL_CATALOG.names,
      ]);
    }
  });

  it("isolates concurrent full and selected firewall responses with one catalog identity", async () => {
    const providerName = "model-provider:codex-oauth-token";
    const requests = [
      { body: {}, firewalls: EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls },
      {
        body: { names: ["github", "github", providerName] },
        firewalls: {
          github: EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls.github,
          [providerName]:
            EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls[providerName],
        },
      },
      {
        body: { names: [providerName] },
        firewalls: {
          [providerName]:
            EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls[providerName],
        },
      },
    ];
    await Promise.all(
      requests.map(async ({ body, firewalls }) => {
        const response = await accept(
          client().resolve({
            headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
            body,
          }),
          [200],
        );
        expect(response.body).toStrictEqual({
          catalogDigest: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
          catalogVersion: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
          firewalls,
        });
      }),
    );
    const subsequent = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: {},
      }),
      [200],
    );
    expect(subsequent.body).toStrictEqual({
      catalogDigest: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
      catalogVersion: EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
      firewalls: EXPECTED_RUNNER_FIREWALL_CATALOG.firewalls,
    });
  });

  it("keeps the complete serialized builtin firewall catalog within the Runner byte budget", async () => {
    const response = await rawApp().request(
      runnersBuiltinFirewallsResolveContract.get.path,
      {
        headers: {
          authorization: OFFICIAL_RUNNER_AUTHORIZATION,
        },
      },
    );

    expect(response.status).toBe(200);
    const bodyBytes = Buffer.from(await response.arrayBuffer());
    const body =
      runnersBuiltinFirewallsResolveContract.get.responses[200].parse(
        JSON.parse(bodyBytes.toString("utf8")),
      );
    expect(body.firewalls.github?.name).toBe("github");
    expect(body.firewalls["model-provider:claude-code-oauth-token"]?.name).toBe(
      "model-provider:claude-code-oauth-token",
    );
    expect(bodyBytes.byteLength).toBeLessThanOrEqual(
      BUILTIN_FIREWALL_CATALOG_MAX_BYTES,
    );
  });

  it("resolves the full generated builtin firewall catalog when names are omitted", async () => {
    const response = await accept(
      client().resolve({
        headers: { authorization: OFFICIAL_RUNNER_AUTHORIZATION },
        body: {},
      }),
      [200],
    );
    const body: RunnerBuiltinFirewallsResolveResponse = response.body;

    expect(body.catalogDigest).toBe(
      EXPECTED_RUNNER_FIREWALL_CATALOG.catalogDigest,
    );
    expect(body.catalogVersion).toBe(
      EXPECTED_RUNNER_FIREWALL_CATALOG.catalogVersion,
    );
    expect(
      runnersBuiltinFirewallsResolveContract.resolve.responses[200].safeParse(
        body,
      ).success,
    ).toBeTruthy();
    expect(Object.keys(body.firewalls).sort(compareStrings)).toStrictEqual([
      ...EXPECTED_RUNNER_FIREWALL_CATALOG.names,
    ]);
    expect(body.firewalls.github?.name).toBe("github");
    expect(
      body.firewalls["model-provider:claude-code-oauth-token"]?.apis[0],
    ).toStrictEqual({
      base: "https://api.anthropic.com/v1/messages",
      auth: {
        headers: {
          Authorization: CLAUDE_CODE_OAUTH_TOKEN_AUTH_HEADER,
        },
      },
      permissions: [],
    });
  });
});

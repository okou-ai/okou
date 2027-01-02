import {
  issuedActions,
  actionPath,
  stubChatActions,
} from "../../../test/fixtures/chat-actions";
import { http, HttpResponse } from "msw";
import { beforeEach, describe, expect, it, vi, onTestFinished } from "vitest";
import { testContext } from "../../../test/cli-context";
import {
  account,
  admitted,
  base,
  catalog,
  connector,
  diagnose,
  endpoint,
  environment,
  inventory,
  inventoryUrl,
  origin,
  route,
  target,
  thread,
  variable,
} from "./diagnostic-service";

const cli = testContext();
const byName = ["--env-name", variable];
const url = base + "/history";
const byUrl = ["--url", url];
const named = [...byName, "--check-permission", "chat:write"];
const sensitive = "private-value-for-test";
const privateUrl = url + "?token=" + sensitive + "#" + sensitive;
const check = (...args: string[]) => {
  return cli.runCli(["connector", "check", ...args]);
};
async function text(...args: string[]) {
  const res = await check(...args);
  expect(res.code, res.stderr).toBe(0);
  expect(res.stderr).toBe("");
  return res.stdout;
}
async function json(...args: string[]) {
  const output = await text(...args, "--json");
  return JSON.parse(output) as unknown;
}
async function rejected(...args: string[]) {
  const parser: string[] = [];
  using _capture = vi
    .spyOn(process.stderr, "write")
    .mockImplementation((chunk) => {
      parser.push(String(chunk));
      return true;
    });
  const res = await check(...args);
  expect(res.code).toBe(1);
  expect(res.stdout).toBe("");
  return res.stderr + parser.join("");
}
beforeEach(() => {
  vi.stubEnv(variable, undefined);
  const unexpected: string[] = [];
  cli.use(
    http.all("*", ({ request }) => {
      unexpected.push(request.method + " " + new URL(request.url).pathname);
      return HttpResponse.error();
    }),
  );
  onTestFinished(() => {
    expect(unexpected).toEqual([]);
  });
});

it.each([
  [
    "gmail",
    "Gmail",
    "https://gmail.googleapis.com/gmail/v1",
    "/users/me/messages",
    "GMAIL_TOKEN",
    "messages.read",
    "google-gmail-mcp",
    "OKOU_WORKSPACE_MCP_ONLY",
  ],
  [
    "google-drive",
    "Drive",
    "https://slides.googleapis.com",
    "/v1/presentations/abc",
    "GOOGLE_DRIVE_TOKEN",
    "presentations.read",
    "google-workspace-slides-mcp",
    "OKOU_GOOGLE_SLIDES_MCP_ONLY",
  ],
] as const)(
  "directs %s (%s) diagnostics and grant requests for %s to the matching service",
  async (slug, label, base, path, token, permission, official, flag) => {
    vi.stubEnv(flag, "1");
    await admitted(cli, { slug });
    const url = base + path;
    diagnose(cli, {
      ...route,
      connector: {
        ...connector,
        target: { kind: "builtin", connectorSlug: slug },
        label,
      },
      base,
      relativePath: path,
      run: { status: "configured", bases: [base] },
      environmentNames: [token],
      permission: {
        kind: "matched",
        permissions: [
          {
            name: permission,
            policy: { outcome: "ask", basis: "ask-list" },
          },
        ],
      },
    });
    const search = `okou connector search ${official} --json`;
    expect(await text("--url", url)).toContain(search);
    expect(await json("--url", url)).toMatchObject({
      actions: [{ kind: "guidance" }, { kind: "command", command: search }],
    });
    const grant = await cli.runCli([
      "connector",
      "permission-request",
      slug,
      "--permission",
      permission,
      "--url",
      url,
    ]);
    expect(grant.code).toBe(1);
    expect(grant.stderr).toContain(search);
  },
);

it("routes an unavailable Slides URL on a legacy Drive account to Slides", async () => {
  vi.stubEnv("OKOU_GOOGLE_SLIDES_MCP_ONLY", "1");
  diagnose(cli, {
    outcome: "target-unavailable",
    target: { kind: "builtin", connectorSlug: "google-drive" },
    reason: "not-admitted",
  });
  const url = "https://slides.googleapis.com/v1/presentations/abc";
  const result = await check("--url", url, "--json");
  expect(result.code).toBe(1);
  expect(JSON.parse(result.stdout)).toMatchObject({
    actions: [
      { kind: "guidance" },
      {
        kind: "command",
        command: "okou connector search google-workspace-slides-mcp --json",
      },
    ],
  });
});

stubChatActions();
describe("current member", () => {
  it.each([
    { name: "no accounts", accounts: [], message: "not connected" },
    {
      name: "no default",
      accounts: [account(null, false)],
      message: "default account required",
    },
    {
      name: "unknown scopes",
      accounts: [{ ...account(), scopeMismatch: undefined }],
      message: "account review required",
    },
  ])(
    "explains $name without promising active access",
    async ({ accounts, message }) => {
      diagnose(cli, environment);
      const requests = inventory(cli, ...accounts);
      const out = await text(...byName);
      expect(out).toContain("Current account status: " + message);
      expect(out).not.toContain("connected and active");
      expect(requests[0]?.searchParams.get("includeScopeMismatch")).toBe(
        "true",
      );
    },
  );
  it("distinguishes a missing inventory service from no accounts", async () => {
    diagnose(cli, environment);
    cli.use(
      http.get(inventoryUrl, () => {
        return failure(404);
      }),
    );
    const out = await text(...byName);
    expect(out).toContain("account status unavailable");
  });
  it("identifies the healthy default rather than the first entry", async () => {
    const current = account();
    diagnose(cli, environment);
    inventory(cli, account("credential_expired", false), current);
    const out = await text(...byName);
    expect(out).toContain(current.id);
    expect(out).toContain("connected and active");
  });
  it("reports inventory failure without inventing a disconnected account", async () => {
    diagnose(cli, environment);
    cli.use(
      http.get(inventoryUrl, () => {
        return failure(500);
      }),
    );
    const res = await check(...byName);
    expect(res.code).toBe(1);
    expect(res.stderr).toContain("Inventory offline");
  });
  it("does not print another connector's default as the selected account", async () => {
    const foreign = {
      ...account(),
      target: { kind: "builtin", connectorSlug: "github" },
    };
    inventory(cli, foreign);
    diagnose(cli, environment);
    const err = await rejected(...byName, "--json");
    expect(err).toContain("target identity mismatch");
    expect(err).not.toContain(foreign.id);
  });
  it("reports canonical environment identity and member status in JSON", async () => {
    const current = account("configuration_invalid");
    const sibling = account(null, false);
    const cursors: (string | null)[] = [];
    cli.use(
      http.get(inventoryUrl, ({ request }) => {
        const cursor = new URL(request.url).searchParams.get("cursor");
        cursors.push(cursor);
        return HttpResponse.json({
          connections: cursor ? [current] : [sibling],
          defaultConnection: current,
          nextCursor: cursor ? null : "page-two",
        });
      }),
    );
    const diagnostic = {
      ...environment,
      run: { status: "not-scoped" },
      permission: { outcome: "unavailable", basis: "not-run-scoped" },
    };
    diagnose(cli, diagnostic);
    vi.stubEnv(variable, sensitive);
    const body = await json(
      "--env-name",
      "ALIAS",
      "--check-permission",
      "chat:write",
    );
    expect(cursors).toEqual([null, "page-two"]);
    expect(body).toMatchObject({
      diagnostic,
      context: "current",
      memberStatus: "reconnect-required",
      managedStatus: null,
      account: null,
      allowedInChat: null,
      accountSummary: {
        accountCount: 2,
        attentionCount: 1,
        defaultConnection: current,
      },
      environment: [{ name: variable, present: true }],
      actions: expect.arrayContaining([
        expect.objectContaining({
          url: "https://app.okou.ai" + actionPath,
        }),
      ]),
    });
    expect(JSON.stringify(body)).not.toContain(sensitive);
  });
  it("reconnects the unhealthy default even if a secondary account works", async () => {
    const current = account("credential_expired");
    const secondary = account(null, false);
    inventory(cli, secondary, current);
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain("https://app.okou.ai" + actionPath);
    expect(out).not.toContain(secondary.id);
  });
});

function failure(status: number) {
  return HttpResponse.json(
    {
      error: {
        code: status === 401 ? "UNAUTHORIZED" : "INTERNAL_SERVER_ERROR",
        message: "Inventory offline",
      },
    },
    { status },
  );
}

describe("Run identity and Chat allowance", () => {
  it("reports the matching Run account and Chat access in one request in JSON", async () => {
    const { selected, selectedAccount, inventories, inspections } =
      await admitted(cli, { reason: "credential_expired" });
    const includes: (string | null)[] = [];
    cli.use(
      http.post(endpoint, ({ request }) => {
        includes.push(
          new URL(request.url).searchParams.get("includeRunAccount"),
        );
        return HttpResponse.json({
          ...environment,
          allowedChatAccount: selectedAccount,
        });
      }),
    );
    const out = await json(...byName);
    expect(out).toMatchObject({
      allowedInChat: true,
      account: {
        state: "available",
        connectionId: selected,
        metadata: selectedAccount,
      },
    });
    expect(out).toHaveProperty("diagnostic", environment);
    expect(includes).toEqual(["true"]);
    expect(inventories).toEqual([]);
    expect(inspections).toEqual([]);
  });

  it("inspects the admitted account after a Chat switch and uses the live allowance", async () => {
    const { selected, other, selectedAccount, inventories, inspections } =
      await admitted(cli);
    diagnose(cli, {
      ...route,
      allowedChatAccount: {
        ...selectedAccount,
        connectionId: other,
        displayName: "Switched",
      },
    });
    expect(await json(...byUrl)).toMatchObject({
      allowedInChat: true,
      account: {
        state: "available",
        connectionId: selected,
        metadata: selectedAccount,
      },
    });
    expect(inventories).toEqual([]);
    expect(inspections).toEqual([
      { selections: [{ target, connectionId: selected }] },
    ]);
  });

  it("diagnoses a case-insensitive builtin slug without catalog or account reads", async () => {
    const { selectedAccount, inventories, inspections } = await admitted(cli);
    const calls = diagnose(cli, {
      ...route,
      allowedChatAccount: selectedAccount,
    });
    expect(await json(...byUrl, "--connector", "builtin:SLACK")).toMatchObject({
      allowedInChat: true,
      diagnostic: route,
    });
    expect(calls).toEqual([{ mode: "url", method: "GET", url, target }]);
    expect(inventories).toEqual([]);
    expect(inspections).toEqual([]);
  });

  it("resolves a label colliding with a static catalog route by name", async () => {
    cli.use(
      http.get(origin + "/api/connector-catalog", () => {
        return HttpResponse.json({
          connectors: [{ slug: "slack", label: "discovery" }],
        });
      }),
    );
    const calls = diagnose(cli, { outcome: "no-match", scope: "catalog" });
    await rejected(...byUrl, "--connector", "builtin:discovery");
    expect(calls).toEqual([{ mode: "url", method: "GET", url, target }]);
  });

  it("retries a slug-shaped label only for its actual catalog target", async () => {
    catalog(cli, "slack");
    cli.use(
      http.get(origin + "/api/connector-catalog", () => {
        return HttpResponse.json({
          connectors: [{ slug: "slack", label: "messaging" }],
        });
      }),
    );
    const calls = diagnose(cli, { outcome: "no-match", scope: "catalog" });
    await rejected(...byUrl, "--connector", "builtin:messaging");
    expect(calls).toEqual([
      {
        mode: "url",
        method: "GET",
        url,
        target: { kind: "builtin", connectorSlug: "messaging" },
      },
      { mode: "url", method: "GET", url, target },
    ]);
  });

  it("propagates a failed detail read when the diagnostic cannot confirm visibility", async () => {
    const calls = diagnose(cli, {
      ...route,
      connector: { ...connector, visibility: "unavailable" },
    });
    cli.use(
      http.get(origin + "/api/connector-catalog/slack", () => {
        return HttpResponse.json(
          {
            error: { code: "FORBIDDEN", message: "Access denied" },
          },
          { status: 403 },
        );
      }),
    );
    expect(await rejected(...byUrl, "--connector", "slack")).toContain(
      "403: Access denied",
    );
    expect(calls).toEqual([{ mode: "url", method: "GET", url, target }]);
  });

  it("separates the selected ID from another allowed account in text", async () => {
    const { selected, other, inspections } = await admitted(cli);
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain(selected);
    expect(out).toContain("allowed account in this Chat");
    expect(out).not.toContain(other);
    expect(inspections).toEqual([
      { selections: [{ target, connectionId: selected }] },
    ]);
  });
  it("withholds account claims for a connector unavailable to this caller", async () => {
    await admitted(cli);
    diagnose(cli, {
      ...environment,
      connector: { ...connector, visibility: "unavailable" },
    });
    const out = await text(...byName);
    expect(out).toContain("not available for this account");
    expect(out).not.toContain("Connection ID:");
  });
  it("distinguishes an allowed Chat from a Run with no admission", async () => {
    await admitted(cli, { state: "absent" });
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain("No Slack account was admitted");
    expect(out).toContain("has an allowed account");
  });
  it("reports disabled Chat access independently of a working Run", async () => {
    await admitted(cli, { enabled: false });
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain("connected and active");
    expect(out).toContain("has no allowed account");
    expect(out).toContain("account list slack");
  });
  it("uses the Run reconnect target even with a healthy member default", async () => {
    const { selected } = await admitted(cli, {
      reason: "authorization_expired_or_revoked",
    });
    const requests = inventory(cli, account());
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain(actionPath);
    expect(issuedActions.at(-1)?.request.arguments).toMatchObject({
      connectionId: selected,
    });
    expect(requests).toEqual([]);
  });
  it("keeps configuration_incomplete tied to the selected ID in both formats", async () => {
    const reason = "configuration_incomplete";
    const { selected } = await admitted(cli, { reason });
    const requests = inventory(cli, account());
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain("Reconnect reason: " + reason);
    expect(out).toContain(actionPath);
    expect(issuedActions.at(-1)?.request.arguments).toMatchObject({
      connectionId: selected,
    });
    expect(out).toContain("Missing required configuration: workspace");
    expect(await json(...byName)).toMatchObject({
      account: {
        connectionId: selected,
        metadata: {
          reconnectReason: reason,
          missingRequiredFields: ["workspace"],
        },
      },
    });
    expect(requests).toEqual([]);
  });
  it("does not inherit a disconnected default in a healthy Run", async () => {
    const { selected } = await admitted(cli);
    const requests = inventory(cli, account("credential_expired"));
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain(selected);
    expect(out).toContain("connected and active");
    expect(requests).toEqual([]);
  });
  it.each([
    { state: "absent", message: "No Slack account was admitted" },
    { state: "deleted", message: "unavailable or deleted" },
    { state: "legacy", message: "without connector account context" },
  ] as const)(
    "does not substitute a default when selection is $state",
    async ({ state, message }) => {
      const { selected, inspections } = await admitted(cli, {
        state,
        enabled: false,
      });
      const requests = inventory(cli, account());
      diagnose(cli, environment);
      const out = await text(...byName);
      expect(out).toContain(message);
      if (state === "deleted") expect(out).toContain(selected);
      else expect(inspections).toEqual([]);
      expect(out).not.toContain("connected and active");
      expect(requests).toEqual([]);
    },
  );
  it.each([
    ["api.okou.ai", "app.okou.ai"],
    ["okou-api-preview-pr-42.vm0.workers.dev", "pr-42-app.omby.ai"],
    ["localhost:4311", "localhost:4311"],
  ])("sends reconnect links from %s to %s", async (from, to) => {
    const scheme = from.startsWith("localhost") ? "http://" : "https://";
    const api = scheme + from;
    vi.stubEnv("OKOU_API_BACKEND_URL", api);
    await admitted(cli, {
      api,
      reason: "credential_expired",
    });
    diagnose(cli, environment, api);
    expect(await text(...byName)).toContain(scheme + to + actionPath);
  });
  it("requires a next step to generate the run account reconnect link", async () => {
    vi.stubEnv("OKOU_CHAT_THREAD_ID", thread);
    const { selected } = await admitted(cli, { reason: "credential_expired" });
    diagnose(cli, environment);
    const out = await text(...byName);
    expect(out).toContain(selected);
    expect(out).toContain(
      "okou connector search slack --limit 1 --callback-prompt",
    );
  });
});

const ask = { outcome: "ask", basis: "ask-list" };
const allow = { outcome: "allow", basis: "allow-list" };
const deny = { outcome: "deny", basis: "deny-list" };
const fallback = {
  kind: "unknown-endpoint",
  policy: { outcome: "deny", basis: "unknown-policy" },
};
const awsTarget = { kind: "builtin", connectorSlug: "aws" };
const service = "https://sts.us-west-2.amazonaws.com/";
const awsArgs = [
  "--url",
  service + "?token=" + sensitive,
  "--method",
  "POST",
  "--connector",
  "aws",
];
const action = ["--aws-service", "sts", "--aws-action", "GetCallerIdentity"];
const aws = {
  ...route,
  base: service,
  relativePath: "/",
  method: "POST",
  connector: { ...connector, target: awsTarget, label: "AWS" },
  run: { status: "configured", bases: [service] },
};
const matches = {
  kind: "matched",
  permissions: [
    { name: "chat:read", policy: allow },
    { name: "chat:write", policy: ask },
    { name: "chat:admin", policy: deny },
  ],
};

describe("diagnosis and recovery", () => {
  it("sends only the sanitized route with explicit method, target and environment", async () => {
    const owner = { kind: "builtin", connectorSlug: "server-only" };
    await admitted(cli, { slug: owner.connectorSlug });
    const requests = diagnose(cli, {
      ...route,
      method: "POST",
      connector: { ...connector, target: owner, label: "Calendar" },
      permission: {
        kind: "matched",
        permissions: [{ name: "chat:write", policy: ask }],
      },
    });
    const out = await text(
      "--url",
      privateUrl,
      "--connector",
      "server-only",
      ...byName,
      "--method",
      "post",
    );
    expect(requests).toEqual([
      {
        mode: "url",
        url,
        method: "POST",
        environmentName: variable,
        target: owner,
      },
    ]);
    expect(out).not.toContain(sensitive);
    expect(out).toContain(
      "permission-request 'server-only' --permission 'chat:write' --url '" +
        url +
        "' --method 'POST'",
    );
    expect(out).toContain(
      "check --url '" +
        url +
        "' --connector 'server-only' --env-name '" +
        variable +
        "' --method 'POST'",
    );
  });
  it("keeps identity, allowance and actionable URL permissions distinct in JSON", async () => {
    const { selected } = await admitted(cli, {
      enabled: false,
      reason: "credential_expired",
    });
    vi.stubEnv("OKOU_CHAT_THREAD_ID", thread);
    vi.stubEnv(variable, sensitive);
    vi.stubEnv("OKOU_APP_URL", "https://app.example.test");
    const diagnostic = { ...route, permission: matches };
    const calls = diagnose(cli, diagnostic);
    const body = await json("--url", privateUrl);
    const request = {
      mode: "url",
      method: "GET",
      includeCustomConnectors: true,
      url,
    };
    expect(calls).toEqual([request]);
    expect(body).toMatchObject({
      request,
      diagnostic,
      allowedInChat: false,
      environment: [{ name: variable, present: true }],
      account: {
        connectionId: selected,
        metadata: { connectionStatus: "reconnect-required" },
      },
      actions: expect.arrayContaining([
        expect.objectContaining({
          kind: "command",
          command: expect.stringContaining(
            "okou connector search slack --limit 1 --callback-prompt",
          ),
        }),
        expect.objectContaining({
          command: expect.stringContaining("--permission 'chat:write'"),
          callbackCommand: expect.stringContaining("--callback-prompt"),
        }),
        expect.objectContaining({
          command: expect.stringContaining("--permission 'chat:admin'"),
        }),
      ]),
    });
    expect(JSON.stringify(body)).not.toContain(sensitive);
    expect(JSON.stringify(body)).not.toContain("--permission 'chat:read'");
  });
  it("preserves the canonical variable in explicit permission output", async () => {
    await admitted(cli);
    vi.stubEnv(variable, sensitive);
    const requests = diagnose(cli, { ...environment, permission: deny });
    const out = await text(
      "--env-name",
      "ALIAS",
      "--check-permission",
      "chat:write",
    );
    expect(requests).toEqual([
      {
        mode: "environment",
        environmentName: "ALIAS",
        permission: "chat:write",
      },
    ]);
    expect(out).toContain(variable + " is managed by the Slack connector");
    expect(out).toContain("process.env." + variable + ": present");
    expect(out).toContain("chat:write");
    expect(out).toContain("deny list");
    expect(out).not.toContain(sensitive);
  });
  it("requires a concrete URL before offering a permission callback", async () => {
    await admitted(cli);
    vi.stubEnv("OKOU_CHAT_THREAD_ID", thread);
    diagnose(cli, { ...environment, permission: ask });
    const out = await text(...named);
    expect(out).toContain(
      "connector check --url <FAILED_URL> --method <METHOD>",
    );
    expect(out).not.toMatch(/permission-request|--callback-prompt/);
  });
  it("keeps AWS operation selectors on diagnosis and retry", async () => {
    await admitted(cli, { slug: "aws" });
    catalog(cli, "aws");
    const calls = diagnose(cli, {
      ...aws,
      permission: {
        kind: "matched",
        permissions: [{ name: "sts:read", policy: deny }],
      },
    });
    const body = await json(...awsArgs, ...action);
    expect(JSON.stringify(body)).not.toContain(sensitive);
    expect(JSON.stringify(body)).toContain(
      "no SigV4 signature was validated and no AWS request was sent",
    );
    expect(calls).toEqual([
      {
        mode: "url",
        target: awsTarget,
        url: service,
        method: "POST",
        aws: { sigv4Service: "sts", action: "GetCallerIdentity" },
      },
    ]);
    const selectors = "--aws-service 'sts' --aws-action 'GetCallerIdentity'";
    expect(body).toMatchObject({
      actions: expect.arrayContaining([
        expect.objectContaining({
          command: expect.stringContaining(
            "permission-request 'aws' --permission 'sts:read' --url '" +
              service +
              "' --method 'POST' " +
              selectors,
          ),
        }),
        expect.objectContaining({
          command: expect.stringContaining(selectors + " --json"),
        }),
      ]),
    });
  });
  it("suppresses a broad AWS grant on incomplete context in JSON", async () => {
    await admitted(cli, { slug: "aws" });
    catalog(cli, "aws");
    diagnose(cli, { ...aws, permission: fallback }, origin, true);
    const output = await text(...awsArgs, ...action, "--json");
    expect(JSON.parse(output)).toMatchObject({
      diagnostic: { permission: fallback },
    });
    expect(output).toContain("AWS operation context is insufficient");
    expect(output).not.toContain("permission-request");
  });
  it.each(["JSON", "permission"])(
    "explains Computer Use locally in %s",
    async (format) => {
      await admitted(cli);
      const args =
        format === "permission"
          ? [
              "--env-name",
              "COMPUTER_USE_HOST",
              "--check-permission",
              "computer-use:write",
            ]
          : ["--url", "https://device.example.test/computer-use/screen"];
      if (format === "JSON") {
        expect(await json(...args)).toMatchObject({
          diagnostic: {
            outcome: "not-a-connector",
            capability: "computer-use:write",
          },
          guidance: expect.arrayContaining([
            expect.stringContaining("standalone"),
          ]),
          actions: [{ kind: "command", command: "okou whoami" }],
        });
      } else {
        const out = await text(...args);
        expect(out).toContain(
          "Computer Use access is not managed as a connector permission",
        );
        expect(out).toContain("okou whoami");
        expect(out).toContain("okou remote list --json");
        expect(out).toContain("okou remote request-access");
        expect(out).not.toContain("permission-request");
      }
    },
  );
  it("does not infer a variable or lose unknown endpoint policy in JSON", async () => {
    await admitted(cli);
    diagnose(cli, { ...route, environmentNames: null, permission: fallback });
    const body = await json(...byUrl);
    expect(body).toMatchObject({
      environment: null,
      diagnostic: { permission: fallback },
      actions: expect.arrayContaining([
        expect.objectContaining({
          command: expect.stringContaining("--permission '__unknown__'"),
        }),
      ]),
    });
  });
});

describe("local request validation", () => {
  const signing = [...byUrl, "--aws-service", "sts"];
  it.each([
    {
      name: "embedded credentials",
      args: ["--url", "https://user:" + sensitive + "@example.test/"],
      hint: "absolute",
    },
    { name: "missing mode", args: [], hint: "--env-name" },
    {
      name: "permission with URL",
      args: [...byUrl, "--check-permission", "chat:write"],
      hint: "--check-permission",
    },
    {
      name: "signed query",
      args: [...signing, "--aws-query-param", "X-Amz-Signature=" + sensitive],
      hint: "authentication query",
    },
  ])("blocks $name without transport", async ({ args, hint }) => {
    const err = await rejected(...args);
    expect(err).toContain(hint);
    expect(err).not.toContain(sensitive);
  });
});

describe("authoritative route metadata", () => {
  it("uses a server-only slug for routing, inspection and allowance", async () => {
    const slug = "mail-preview";
    const { selected, inspections } = await admitted(cli, { slug });
    const owner = { kind: "builtin", connectorSlug: slug };
    diagnose(cli, {
      ...environment,
      connector: { ...connector, label: "Mail Preview", target: owner },
    });
    const out = await text(...byName);
    expect(out).toContain("Mail Preview connector (slug: " + slug + ")");
    expect(out).toContain(selected);
    expect(out).toContain("has an allowed account");
    expect(inspections).toEqual([
      { selections: [{ connectionId: selected, target: owner }] },
    ]);
  });
  it("uses the returned binding even when only a different local name exists", async () => {
    await admitted(cli);
    vi.stubEnv("SLACK_TOKEN", sensitive);
    diagnose(cli, environment);
    const out = await text("--env-name", "SLACK_TOKEN");
    expect(out).toContain("process.env." + variable + ": not present");
    expect(out).not.toContain("process.env.SLACK_TOKEN");
    expect(out).not.toContain(sensitive);
  });
  it("explains unavailable metadata without guessing", async () => {
    await admitted(cli);
    diagnose(cli, { ...route, environmentNames: null });
    const out = await text(...byUrl);
    expect(out).toContain("no environment name was guessed");
    expect(out).not.toContain("Checking process.env");
  });
  it("renders not-configured independently from account health", async () => {
    await admitted(cli);
    diagnose(cli, { ...environment, run: { status: "not-configured" } });
    const out = await text(...byName);
    expect(out).toContain("This Run has no routing");
    expect(out).not.toContain("Credentials are resolved");
  });
  it("lists known bases without promising credential injection on a public route", async () => {
    await admitted(cli);
    diagnose(cli, {
      ...environment,
      connector: { ...connector, credentialResolution: "none" },
    });
    const out = await text(...byName);
    expect(out).toContain(base);
    expect(out).not.toContain(
      "Credentials are resolved at the network boundary",
    );
  });
  it("does not substitute a local base for an unresolved server route", async () => {
    vi.stubEnv("REAP_BASE_URL", "https://" + sensitive + ".test");
    catalog(cli, "reap");
    diagnose(cli, {
      outcome: "unresolved-dynamic-base",
      connector: {
        ...connector,
        target: { ...target, connectorSlug: "reap" },
        label: "Reap",
      },
    });
    const err = await rejected(...byUrl, "--connector", "reap");
    expect(err).toContain("No authoritative Reap base URL");
    expect(err).not.toContain(sensitive);
  });
});

describe("server policy", () => {
  it.each([
    ["allow", "allow-list", "in the allow list"],
    ["ask", "ask-list", "in the ask list"],
    ["unavailable", "policies-unavailable", "Network policies are unavailable"],
  ])(
    "explains %s via %s for the named operation",
    async (outcome, basis, explanation) => {
      await admitted(cli);
      diagnose(cli, { ...environment, permission: { outcome, basis } });
      const out = await text(...named);
      expect(out).toContain(explanation);
      expect(out).toContain("chat:write");
      expect(out.includes("Diagnose the failed request")).toBe(
        outcome === "deny" || outcome === "ask",
      );
      expect(out).not.toMatch(
        /permission-request|Allow list:|Deny list:|Ask list:/,
      );
    },
  );
  it("offers actions only for blocked matches in both text and JSON", async () => {
    await admitted(cli);
    vi.stubEnv("OKOU_CHAT_THREAD_ID", thread);
    diagnose(cli, { ...route, permission: matches });
    const out = await text(...byUrl);
    expect(out).toContain(
      "Matched permissions: [chat:read, chat:write, chat:admin]",
    );
    expect(out).toContain('chat:read" is in the allow list');
    expect(out).toContain("--permission 'chat:write'");
    expect(out).toContain("--permission 'chat:admin'");
    expect(out).not.toContain("--permission 'chat:read'");
    const guidanceLines = out.split("\n").filter((line) => {
      return line.includes("Generating an approval link does not grant access");
    });
    expect(guidanceLines).toHaveLength(1);
    expect(out).toContain("instead of asking whether to request permission");
    const body = await json(...byUrl);
    const commands = out.split("\n").filter((line) => {
      return line.includes("okou connector permission-request");
    });
    expect(commands).toHaveLength(2);
    for (const command of commands) {
      expect(command).toContain("--callback-prompt");
    }
    expect(body).toMatchObject({
      diagnostic: { permission: matches },
      actions: expect.arrayContaining([
        expect.objectContaining({
          command: expect.stringContaining("--callback-prompt"),
          callbackCommand: expect.stringContaining("--callback-prompt"),
        }),
      ]),
    });
    vi.stubEnv("OKOU_CHAT_THREAD_ID", "invalid-chat");
    for (const flags of [[], ["--json"]]) {
      const standalone = await text(...byUrl, ...flags);
      expect(standalone).toContain("permission-request");
      expect(standalone).not.toContain("--callback-prompt");
    }
  });
  it.each([
    ["allow", "no-policy", "No policy entry exists"],
    ["ask", "unknown-policy", "policy requires approval"],
  ])(
    "handles unknown endpoints with %s via %s",
    async (outcome, basis, explanation) => {
      await admitted(cli);
      diagnose(cli, {
        ...route,
        permission: { kind: "unknown-endpoint", policy: { outcome, basis } },
      });
      const out = await text(...byUrl);
      expect(out).toContain(explanation);
      expect(out.includes("--permission '__unknown__'")).toBe(
        outcome === "deny" || outcome === "ask",
      );
      expect(
        out.includes("Generating an approval link does not grant access"),
      ).toBe(outcome === "deny" || outcome === "ask");
    },
  );
});

describe("unresolved routing", () => {
  it("returns no-match and recovery in one failing JSON response", async () => {
    const diagnostic = { outcome: "no-match", scope: "run" };
    diagnose(cli, diagnostic);
    const response = await check(...byUrl, "--json");
    expect(response.code).toBe(1);
    expect(response.stderr).toBe("");
    expect(JSON.parse(response.stdout)).toMatchObject({
      diagnostic,
      message: expect.any(String),
      actions: expect.arrayContaining([
        expect.objectContaining({
          command: "okou connector check --url '" + url + "' --json",
        }),
      ]),
    });
  });
  const selected = [...byUrl, "--connector", "slack"];
  const binding = [...byUrl, ...byName];
  it.each([
    {
      name: "unsafe path",
      diagnostic: { outcome: "unsafe-input", reason: "unsafe-path" },
      args: ["--url", base + "/../history"],
      hint: "unsafe URL paths",
    },
    {
      name: "unknown connector",
      diagnostic: { outcome: "unknown-connector" },
      args: [...byUrl, "--connector", "builtin:slack"],
      hint: "okou connector search 'slack'",
    },
    {
      name: "wrong target",
      diagnostic: {
        outcome: "connector-mismatch",
        connector: {
          ...connector,
          target: { ...target, connectorSlug: "github" },
        },
      },
      args: selected,
      hint: "--connector 'github'",
    },
    {
      name: "unused binding",
      diagnostic: {
        outcome: "environment-not-used",
        connector,
        environmentNames: ["TEAM_KEY"],
      },
      args: binding,
      hint: "Expected one of: TEAM_KEY",
    },
  ])(
    "stops on $name before account resolution",
    async ({ diagnostic, args, hint }) => {
      if (args.includes("--connector")) catalog(cli, "github", "slack");
      const requests = diagnose(cli, diagnostic);
      expect(await rejected(...args)).toContain(hint);
      expect(requests).toHaveLength(1);
    },
  );
  it("offers sanitized, sorted alternatives for an ambiguous POST", async () => {
    const candidates = ["slack", "github"].map((slug) => {
      return {
        label: slug,
        target: { ...target, connectorSlug: slug },
      };
    });
    diagnose(cli, { outcome: "ambiguous", candidates });
    const err = await rejected("--url", privateUrl, "--method", "post");
    expect(err).not.toContain(sensitive);
    const commands = err
      .split("\n")
      .map((s) => {
        return s.trim();
      })
      .filter((s) => {
        return s.startsWith("okou connector check");
      });
    expect(commands).toEqual(
      ["github", "slack"].map((slug) => {
        return (
          "okou connector check --url '" +
          url +
          "' --connector '" +
          slug +
          "' --method 'POST'"
        );
      }),
    );
  });
});

describe("diagnostic service failures", () => {
  it.each([
    { status: 401, expected: "invalid or expired" },
    { status: 500, expected: "500" },
  ])("stops on HTTP $status without retrying", async ({ status, expected }) => {
    let requests = 0;
    cli.use(
      http.post(endpoint, () => {
        requests++;
        return failure(status);
      }),
    );
    expect(await rejected(...byName)).toContain(expected);
    expect(requests).toBe(1);
  });
  it("uses stderr on JSON transport failure without fabricating a diagnosis", async () => {
    cli.use(
      http.post(endpoint, () => {
        return failure(500);
      }),
    );
    expect(await rejected(...byName, "--json")).toContain("500");
  });
  it("reports network failure without guessing a local binding", async () => {
    cli.use(
      http.post(endpoint, () => {
        return HttpResponse.error();
      }),
    );
    expect(await rejected(...byName)).toMatch(/fetch|network/i);
  });
  it("rejects invalid successful responses before account lookup", async () => {
    diagnose(cli, { ...environment, run: { status: "invented" } });
    expect(await rejected(...byName)).toMatch(/validation|invalid|response/i);
  });
});

it("starts a fresh plain environment check after a failed JSON URL check", async () => {
  const original = process.exitCode;
  const first = diagnose(cli, { outcome: "no-match", scope: "run" });
  const failed = await check(...byUrl, "--method", "POST", "--json");
  expect(failed.code).toBe(1);
  expect(first).toHaveLength(1);
  expect(process.exitCode).toBe(original);
  inventory(cli, account());
  const second = diagnose(cli, environment);
  const out = await text(...byName);
  expect(second).toEqual([{ mode: "environment", environmentName: variable }]);
  expect(out).toContain("Current account status: connected");
  expect(out).not.toContain(url);
  expect(process.exitCode).toBe(original);
});

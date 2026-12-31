import { readFile, readdir, stat } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { isJSONRPCRequest } from "@modelcontextprotocol/client";
import { prepareContentBundle } from "@okouai/core/content-bundle";
import { http, HttpResponse } from "msw";
import { expect, it, vi } from "vitest";
import { testContext } from "../../../test/cli-context";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import {
  runMcpConnector,
  stubRunMcpConnectors,
} from "../../__tests__/helpers/custom-connectors";

const cli = testContext();
const endpoint = "https://api.okou.ai/api/connectors/skill";
const downloadUrl = "https://packages.example.test/skill.tar.gz";

it("prints a private SKILL.md path and preserves the complete executable bundle", async () => {
  const root = await cli.directory();
  vi.stubEnv("TMPDIR", root);
  const { archive, descriptor } = await prepareContentBundle([
    { path: "SKILL.md", content: Buffer.from("Read scripts/check.sh") },
    {
      path: "scripts/check.sh",
      content: Buffer.from("echo ready"),
      mode: 0o755,
    },
  ]);
  const requests: unknown[] = [];
  cli.use(
    http.get(endpoint, ({ request }) => {
      requests.push({
        auth: request.headers.get("authorization"),
        query: Object.fromEntries(new URL(request.url).searchParams),
      });
      return HttpResponse.json({ ...descriptor, downloadUrl });
    }),
    http.get(downloadUrl, ({ request }) => {
      requests.push({ auth: request.headers.get("authorization") });
      return new HttpResponse(Buffer.from(archive));
    }),
  );
  const result = await cli.runCli(["connector", "skill", "_acme-search"]);
  expect(result.code).toBe(0);
  expect(requests).toEqual([
    { auth: "Bearer cli-fixture", query: { slug: "_acme-search" } },
    { auth: null },
  ]);
  const path = result.stdout.trim();
  expect(basename(path)).toBe("SKILL.md");
  expect(dirname(dirname(path))).toBe(root);
  expect((await stat(dirname(path))).mode & 0o077).toBe(0);
  expect(await readFile(path, "utf8")).toBe("Read scripts/check.sh");
  const script = join(dirname(path), "scripts/check.sh");
  expect(await readFile(script, "utf8")).toBe("echo ready");
  expect((await stat(script)).mode & 0o100).toBe(0o100);
});

it("rejects tampered bytes before writing any files", async () => {
  const root = await cli.directory();
  vi.stubEnv("TMPDIR", root);
  const { archive, descriptor } = await prepareContentBundle([
    { path: "SKILL.md", content: Buffer.from("Instructions") },
  ]);
  cli.use(
    http.get(endpoint, () => {
      return HttpResponse.json({
        ...descriptor,
        sha256: "0".repeat(64),
        downloadUrl,
      });
    }),
    http.get(downloadUrl, () => {
      return new HttpResponse(Buffer.from(archive));
    }),
  );
  const result = await cli.runCli(["connector", "skill", "github"]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("integrity mismatch");
  expect(await readdir(root)).toEqual([]);
});

function missingSkill() {
  return http.get(endpoint, () => {
    return HttpResponse.json(
      { error: { code: "NOT_FOUND", message: "Skill unavailable" } },
      { status: 404 },
    );
  });
}

it.each([
  ["gmail", "google-gmail-mcp", "OKOU_WORKSPACE_MCP_ONLY"],
  ["google-drive", "google-workspace-drive-mcp", "OKOU_GOOGLE_DRIVE_MCP_ONLY"],
  ["google-docs", "google-workspace-docs-mcp", "OKOU_GOOGLE_DOCS_MCP_ONLY"],
  [
    "google-sheets",
    "google-workspace-sheets-mcp",
    "OKOU_GOOGLE_SHEETS_MCP_ONLY",
  ],
  [
    "google-calendar",
    "google-workspace-calendar-mcp",
    "OKOU_GOOGLE_CALENDAR_MCP_ONLY",
  ],
  [
    "google-contacts",
    "google-workspace-people-mcp",
    "OKOU_GOOGLE_CONTACTS_MCP_ONLY",
  ],
])(
  "redirects an ordinary %s skill request to official discovery in an MCP-only Run",
  async (slug, official, flag) => {
    vi.stubEnv("OKOU_TOKEN", capturedRunToken());
    vi.stubEnv(flag, "1");
    if (slug === "google-drive") vi.stubEnv("OKOU_GOOGLE_SLIDES_MCP_ONLY", "1");
    const result = await cli.runCli(["connector", "skill", slug]);
    expect(result.code).toBe(1);
    expect(result.stderr).toContain(`okou connector search ${official} --json`);
  },
);

it.each([
  "OKOU_WORKSPACE_MCP_ONLY",
  "OKOU_GOOGLE_DRIVE_MCP_ONLY",
  "OKOU_GOOGLE_SLIDES_MCP_ONLY",
])("retains the shared legacy skill with only %s enabled", async (flag) => {
  vi.stubEnv(flag, "1");
  vi.stubEnv("TMPDIR", await cli.directory());
  const { archive, descriptor } = await prepareContentBundle([
    { path: "SKILL.md", content: Buffer.from("Legacy files") },
  ]);
  cli.use(
    http.get(endpoint, () => {
      return HttpResponse.json({ ...descriptor, downloadUrl });
    }),
    http.get(downloadUrl, () => {
      return new HttpResponse(Buffer.from(archive));
    }),
  );
  const result = await cli.runCli(["connector", "skill", "google-drive"]);
  expect(result.code).toBe(0);
  expect(await readFile(result.stdout.trim(), "utf8")).toBe("Legacy files");
});

it("writes a private MCP guide with CLI usage and permitted tool summaries without calling a tool", async () => {
  vi.stubEnv("OKOU_WORKSPACE_MCP_ONLY", "1");
  vi.stubEnv("TMPDIR", await cli.directory());
  vi.stubEnv("OKOU_TOKEN", capturedRunToken());
  const slug = "google-gmail-mcp";
  const connector = runMcpConnector({
    slug,
    target: { kind: "builtin", connectorSlug: slug },
    server: "mail",
    endpoint: "https://gmailmcp.googleapis.com/mcp/v1",
    toolPermissions: {
      allowed: ["list_messages", "forward"],
      presets: ["forward"],
    },
  });
  const methods: string[] = [];
  cli.use(
    missingSkill(),
    stubRunMcpConnectors([connector], "https://api.okou.ai"),
    http.post(connector.endpoint, async ({ request }) => {
      const rpc: unknown = await request.json();
      if (!isJSONRPCRequest(rpc)) return HttpResponse.error();
      methods.push(rpc.method);
      const result =
        rpc.method === "server/discover"
          ? { supportedVersions: ["2026-07-28"], capabilities: { tools: {} } }
          : {
              resultType: "complete",
              ttlMs: 0,
              cacheScope: "private",
              tools: [
                {
                  name: "list_messages",
                  description: "List\nmessages",
                  inputSchema: { type: "object" },
                },
                { name: "get_message", inputSchema: { type: "object" } },
                { name: "forward", inputSchema: { type: "object" } },
                { name: "send_message", inputSchema: { type: "object" } },
              ],
            };
      return HttpResponse.json({ jsonrpc: "2.0", id: rpc.id, result });
    }),
  );

  const result = await cli.runCli(["connector", "skill", slug]);
  expect(result.code, result.stderr).toBe(0);
  const path = result.stdout.trim();
  expect(basename(path)).toBe("SKILL.md");
  expect((await stat(path)).mode & 0o077).toBe(0);
  const text = await readFile(path, "utf8");
  expect(text).toContain("okou mcp list-tools google-gmail-mcp --json");
  expect(text).toContain("okou mcp call google-gmail-mcp TOOL --input");
  expect(text).toContain("list_messages");
  expect(text).toContain("List messages");
  expect(text).toContain("--server mail");
  expect(text).toContain("get_message");
  expect(text).toContain('"forward" [allowed]');
  expect(text).toContain("original attachments");
  expect(text).toContain("--elicitation-id alone");
  expect(text).toContain("requestable");
  expect(text).not.toContain("send_message");
  expect(text).not.toContain("inputSchema");
  expect(methods).toEqual(["server/discover", "tools/list"]);
});

it("preserves the missing skill error when only an MCP display name matches", async () => {
  vi.stubEnv("OKOU_TOKEN", capturedRunToken());
  cli.use(
    missingSkill(),
    stubRunMcpConnectors(
      [runMcpConnector({ displayName: "github" })],
      "https://api.okou.ai",
    ),
  );
  const result = await cli.runCli(["connector", "skill", "github"]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain("404: Skill unavailable");
});

it.each([
  [
    "slides",
    ["read_presentation", "update_presentation"],
    "writeControl.requiredRevisionId",
    "create_file",
  ],
  [
    "drive",
    ["search_files", "create_file"],
    "application/vnd.google-apps.presentation",
    "update_presentation",
  ],
  ["slides", ["read_presentation"], "slides.objectId", "update_presentation"],
  [
    "docs",
    ["read_doc", "update_doc"],
    "writeControl.requiredRevisionId",
    "get_spreadsheet",
  ],
  ["docs", ["read_doc"], "tab IDs", "update_doc"],
  [
    "sheets",
    ["get_spreadsheet", "update_formulas"],
    "two-dimensional formulas",
    "update_values",
  ],
  [
    "sheets",
    ["get_values", "update_values"],
    "two-dimensional values",
    "update_formulas",
  ],
  ["sheets", ["get_spreadsheet"], "includeGridData", "append_values"],
  ["sheets", ["insert_dimension"], "exclusive endIndex", "batch_clear_values"],
  [
    "calendar",
    ["suggest_time", "create_event"],
    "omittedAttendees",
    "update_event",
  ],
  ["calendar", ["search_events"], "primary calendar", "suggest_time"],
  ["people", ["search_contacts"], "even for a single match", "create_contact"],
  [
    "people",
    ["search_directory_people"],
    "explicit user confirmation",
    "search_contacts",
  ],
] as const)(
  "guides %s tasks using only its listed tools %j",
  async (server, names, included, excluded) => {
    vi.stubEnv("TMPDIR", await cli.directory());
    vi.stubEnv("OKOU_TOKEN", capturedRunToken());
    const slug = "google-workspace-" + server + "-mcp";
    const connector = runMcpConnector({
      slug,
      target: { kind: "builtin", connectorSlug: slug },
      server,
      endpoint:
        server === "people"
          ? "https://people.googleapis.com/mcp/v1"
          : "https://" + server + "mcp.googleapis.com/mcp/v1",
      toolPermissions: { allowed: [names[0]], presets: [] },
    });
    cli.use(
      missingSkill(),
      stubRunMcpConnectors([connector], "https://api.okou.ai"),
      http.post(connector.endpoint, async ({ request }) => {
        const rpc: unknown = await request.json();
        if (!isJSONRPCRequest(rpc)) return HttpResponse.error();
        const result =
          rpc.method === "server/discover"
            ? { supportedVersions: ["2026-07-28"], capabilities: { tools: {} } }
            : {
                resultType: "complete",
                ttlMs: 0,
                cacheScope: "private",
                tools: [
                  ...names,
                  ...(server === "people" ? ["create_contact"] : []),
                ].map((name) => {
                  return { name, inputSchema: { type: "object" } };
                }),
              };
        return HttpResponse.json({ jsonrpc: "2.0", id: rpc.id, result });
      }),
    );
    const result = await cli.runCli(["connector", "skill", slug]);
    expect(result.code, result.stderr).toBe(0);
    const text = await readFile(result.stdout.trim(), "utf8");
    expect(text).toContain(included);
    expect(text).not.toContain(excluded);
    expect(text).toContain("--elicitation-id");
    if (names[1]) expect(text).toContain('"' + names[1] + '" [requestable]');
  },
);

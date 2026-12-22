import { describe, it, expect, vi, afterEach } from "vitest";
import { Command, Help } from "commander";
import { buildHelpText, registerCommands } from "../okou";
import { createGenerateCommand } from "../commands/generate";
import { createEmailCommand } from "../commands/email";
import { decodeSandboxTokenPayload } from "../lib/api/sandbox-token";

const generateCommand = createGenerateCommand();

function buildOkouToken(payload: Record<string, unknown>): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const body = Buffer.from(JSON.stringify(payload)).toString("base64url");
  return `vm0_sandbox_${header}.${body}.test-signature`;
}

function buildCommands(): Command[] {
  return [
    new Command("org"),
    new Command("model"),
    new Command("connector"),
    new Command("mcp"),
    new Command("run"),
    new Command("notify"),
    new Command("credit"),
    new Command("upgrade"),
    new Command("chat"),
    new Command("resource"),
    new Command("schedule"),
    new Command("github"),
    new Command("slack"),
    new Command("feishu"),
    new Command("teams"),
    new Command("telegram"),
    new Command("phone"),
    new Command("whoami"),
    new Command("browser"),
    new Command("generate"),
    new Command("web"),
    new Command("host"),
    new Command("data"),
    new Command("banking"),
    new Command("wallet"),
  ];
}

function buildProgram(): Command {
  const prog = new Command();
  registerCommands(prog, buildCommands());
  return prog;
}

function visibleCommandNames(prog: Command): string[] {
  return new Help()
    .visibleCommands(prog)
    .map((cmd) => {
      return cmd.name();
    })
    .filter((name) => {
      return name !== "help";
    });
}

function hiddenCommandNames(prog: Command): string[] {
  const visible = new Set(visibleCommandNames(prog));
  return prog.commands
    .map((cmd) => {
      return cmd.name();
    })
    .filter((name) => {
      return !visible.has(name);
    });
}

function registeredCommandNames(prog: Command): string[] {
  return prog.commands.map((command) => {
    return command.name();
  });
}

describe("decodeSandboxTokenPayload", () => {
  it("should decode payload from a valid okou-scoped token", () => {
    const token = buildOkouToken({
      userId: "user-1",
      runId: "run-1",
      orgId: "org-1",
      scope: "okou",
      capabilities: ["data-search:read", "sandbox-node:publish"],
      iat: 1000,
      exp: 2000,
    });
    const payload = decodeSandboxTokenPayload(token);
    expect(payload).toEqual({
      userId: "user-1",
      runId: "run-1",
      orgId: "org-1",
      scope: "okou",
      capabilities: ["data-search:read", "sandbox-node:publish"],
      iat: 1000,
      exp: 2000,
    });
  });

  it("decodes a Run with no conditional grants", () => {
    const token = buildOkouToken({
      userId: "user-okou",
      runId: "run-okou",
      orgId: "org-okou",
      scope: "okou",
      capabilities: [],
      iat: 1000,
      exp: 2000,
    });

    expect(decodeSandboxTokenPayload(token)).toMatchObject({
      userId: "user-okou",
      scope: "okou",
      capabilities: [],
    });
  });

  it("should return undefined for token without vm0_sandbox_ prefix", () => {
    expect(decodeSandboxTokenPayload("some-other-token")).toBeUndefined();
  });

  it("should return undefined for malformed JWT (not 3 parts)", () => {
    expect(
      decodeSandboxTokenPayload("vm0_sandbox_only-one-part"),
    ).toBeUndefined();
  });

  it("should return undefined for a non-okou scope", () => {
    const token = buildOkouToken({
      scope: "sandbox",
      capabilities: [],
    });
    expect(decodeSandboxTokenPayload(token)).toBeUndefined();
  });

  it("should return undefined when capabilities is not an array", () => {
    const token = buildOkouToken({
      scope: "okou",
      capabilities: "not-an-array",
    });
    expect(decodeSandboxTokenPayload(token)).toBeUndefined();
  });

  it("should return undefined for invalid base64 payload", () => {
    expect(
      decodeSandboxTokenPayload("vm0_sandbox_a.!!!invalid.c"),
    ).toBeUndefined();
  });
});

describe("registerCommands", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
  });

  it("should register globally enabled commands when OKOU_TOKEN is absent", () => {
    vi.stubEnv("OKOU_TOKEN", undefined);

    const prog = buildProgram();
    expect(hiddenCommandNames(prog)).toEqual(["mcp", "run"]);
    expect(registeredCommandNames(prog)).toContain("upgrade");
    expect(visibleCommandNames(prog)).toContain("browser");
  });

  it("should show presentation screenshots to external workspaces", () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken({
        userId: "user-external",
        orgId: "org-external",
        scope: "okou",
        capabilities: [],
      }),
    );
    const prog = new Command();

    registerCommands(prog, [new Command("presentation")]);

    expect(visibleCommandNames(prog)).toContain("presentation");
  });

  it("keeps unknown commands and conditional tools hidden for a Run", () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken({ scope: "okou", capabilities: [] }),
    );
    expect(hiddenCommandNames(buildProgram())).toEqual([
      "org",
      "schedule",
      "data",
      "banking",
    ]);
  });

  it("should hide run-only commands and keep global commands visible with malformed token", () => {
    vi.stubEnv("OKOU_TOKEN", "not-a-valid-token");

    const prog = buildProgram();

    expect(hiddenCommandNames(prog)).toEqual(["mcp", "run"]);
    expect(registeredCommandNames(prog)).toContain("upgrade");
    expect(visibleCommandNames(prog)).toContain("browser");
  });

  it("should hide run-only commands and keep global commands visible outside the Okou run scope", () => {
    const token = buildOkouToken({
      scope: "sandbox",
      capabilities: [],
    });
    vi.stubEnv("OKOU_TOKEN", token);

    const prog = buildProgram();

    expect(hiddenCommandNames(prog)).toEqual(["mcp", "run"]);
    expect(registeredCommandNames(prog)).toContain("upgrade");
    expect(visibleCommandNames(prog)).toContain("browser");
  });

  it("shows the Run group in root help for a Run token with no capabilities", async () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken({
        scope: "okou",
        capabilities: [],
        userId: "user-run",
        orgId: "org-run",
        runId: "a0000000-0000-4000-8000-000000000001",
      }),
    );
    let helpOutput = "";
    const prog = new Command("okou").exitOverride().configureOutput({
      writeOut: (text: string) => {
        helpOutput += text;
      },
    });
    registerCommands(prog);

    await expect(
      prog.parseAsync(["--help"], { from: "user" }),
    ).rejects.toMatchObject({ code: "commander.helpDisplayed" });
    expect(helpOutput).toMatch(/^\s+run\s/m);
  });

  it("shows ordinary Run tools without additional grants", () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken({ scope: "okou", capabilities: [] }),
    );
    const program = new Command();
    registerCommands(program);
    expect(visibleCommandNames(program)).toEqual(
      expect.arrayContaining([
        "template",
        "presentation-template",
        "user-template",
        "connector",
        "mcp",
        "chat",
        "remote",
        "credit",
        "upgrade",
        "feed",
        "proactive",
        "instructions",
        "slack",
        "github",
        "feishu",
        "telegram",
        "teams",
        "phone",
        "whatsapp",
        "notify",
        "browser",
        "generate",
        "host",
        "artifact",
        "wallet",
        "workflow",
      ]),
    );
    expect(hiddenCommandNames(program)).toEqual(
      expect.arrayContaining([
        "transcribe",
        "banking",
        "data",
        "lark",
        "wechat",
        "usage",
      ]),
    );
    const help = buildHelpText();
    for (const example of [
      "okou credit",
      "okou credit 20000",
      "okou upgrade pro",
      "okou host ./dist",
      "okou host clone",
      "okou generate website",
      "okou artifact --help",
      "okou wallet",
      "okou proactive --help",
    ]) {
      expect(help).toContain(example);
    }
    expect(help).not.toContain("okou banking accounts");
    expect(help).not.toContain("okou data tools");
  });

  it.each([
    ["data-search:read", "data", "okou data tools"],
    ["banking:read", "banking", "okou banking accounts"],
    ["subscription-usage:read", "usage", "okou usage --range"],
    ["lark:write", "lark", "okou lark message send"],
  ])(
    "advertises %s only for its corresponding command",
    (grant, command, example) => {
      vi.stubEnv(
        "OKOU_TOKEN",
        buildOkouToken({ scope: "okou", capabilities: [grant] }),
      );
      const program = new Command();
      registerCommands(program);
      const visible = visibleCommandNames(program);
      expect(
        visible.filter((name) => {
          return ["data", "banking", "usage", "lark", "wechat"].includes(name);
        }),
      ).toEqual([command]);
      expect(buildHelpText()).toContain(example);
    },
  );

  it("should show fixed Auto and personal model help in sandbox help", () => {
    const token = buildOkouToken({
      scope: "okou",
      capabilities: [],
    });

    expect(buildHelpText(decodeSandboxTokenPayload(token))).toContain(
      "List models?",
    );
    expect(buildHelpText(decodeSandboxTokenPayload(token))).not.toContain(
      "Personal models?",
    );
  });
});

describe("okou generate command visibility", () => {
  it("should show website generation", () => {
    expect(visibleCommandNames(generateCommand)).toContain("website");
  });

  it("should show source-backed artifact generation", () => {
    expect(visibleCommandNames(generateCommand)).toEqual(
      expect.arrayContaining([
        "report",
        "docs-design",
        "poster",
        "dashboard-design",
        "mobile-app-design",
      ]),
    );
  });
});

describe("Email upload command visibility", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
  });
  it("shows Email tools in a Run without additional grants", () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken({ scope: "okou", capabilities: [] }),
    );
    const program = new Command();
    registerCommands(program, [createEmailCommand()]);
    expect(visibleCommandNames(program)).toContain("email");
    expect(buildHelpText()).toContain("okou email upload-file");
  });
});

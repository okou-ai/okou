import { commandHelp } from "../commands/__tests__/helpers/command-help";
import { Command } from "commander";
import { afterEach, describe, expect, it, vi } from "vitest";

import {
  buildHelpText,
  program,
  registerCommands,
  registerRequestedCommand,
} from "../okou";

function buildOkouToken(capabilities: readonly string[]): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const body = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${body}.test-signature`;
}

describe("Okou CLI program", () => {
  registerCommands(program);
  const commandNames = program.commands.map((cmd) => {
    return cmd.name();
  });
  const canonicalCommandNames = commandNames.filter((name) => {
    return !name.startsWith("__");
  });

  afterEach(() => {
    vi.unstubAllEnvs();
  });

  it("should use the canonical Okou product identity", () => {
    expect(program.name()).toBe("okou");
    expect(program.description()).toBe(
      "Okou CLI — interact with Okou from inside the sandbox",
    );
  });

  it("should use Okou branding for the generate entry-point description", () => {
    const generateCommand = program.commands.find((command) => {
      return command.name() === "generate";
    });

    expect(generateCommand?.description()).toBe(
      "Generate assets via Okou's built-in pipelines or get connector skill-invocation guidance",
    );
  });

  it("should register all expected Okou commands", () => {
    const expectedCommands = [
      "feed",
      "proactive",
      "model",
      "connector",
      "mcp",
      "run",
      "mail",
      "notify",
      "credit",
      "upgrade",
      "doctor",
      "search",
      "chat",
      "resource",
      "workflow",
      "slack",
      "wechat",
      "whatsapp",
      "feishu",
      "lark",
      "teams",
      "telegram",
      "github",
      "phone",
      "imessage",
      "sms",
      "whoami",
      "intro",
      "browser",
      "generate",
      "web",
      "video",
      "host",
      "artifact",
      "presentation",
      "presentation-template",
      "user-template",
      "data",
      "banking",
      "wallet",
    ];
    for (const name of expectedCommands) {
      expect(canonicalCommandNames).toContain(name);
    }
  });

  it("advertises the canonical data namespace in root help", () => {
    expect(program.helpInformation()).toContain("data");
  });
});

describe("Pi-only CLI visibility", () => {
  afterEach(() => {
    return vi.unstubAllEnvs();
  });

  it.each(["parent", "child", ""])(
    "shows subagent for Pi sessions (%s)",
    (role) => {
      vi.stubEnv("OKOU_PI_SESSION_ROLE", role);
      vi.stubEnv("OKOU_RUN_ID", "test-run");
      const cli = new Command("okou");
      registerCommands(cli);
      expect(cli.helpInformation().includes("subagent")).toBe(
        role === "parent" || role === "child",
      );
      expect(buildHelpText().includes("okou subagent --help")).toBe(
        role === "parent" || role === "child",
      );
      expect(cli.helpInformation()).not.toContain("__agent-loop");
      expect(cli.helpInformation()).not.toContain("__subagent_loop__");
    },
  );
});

describe("Okou CLI lazy command loading", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
  });

  it.each([
    ["subscription-usage:read", true],
    ["subscription:read", false],
    ["subscription:switch", false],
    ["run-usage:read", false],
  ] as const)(
    "advertises personal usage according to %s",
    (capability, visible) => {
      vi.stubEnv("OKOU_TOKEN", buildOkouToken([capability]));
      const cli = new Command("okou");
      registerCommands(cli);
      expect(/^\s+usage\s/m.test(cli.helpInformation())).toBe(visible);
      expect(buildHelpText().includes("okou usage --range 7d")).toBe(visible);
    },
  );

  it.each([[], ["suggestion:read"], ["suggestion:write"]])(
    "advertises Feed and Proactive only with an authorized suggestion capability: %j",
    (...capabilities) => {
      vi.stubEnv("OKOU_TOKEN", buildOkouToken(capabilities));
      const cli = new Command("okou");
      registerCommands(cli);
      expect(cli.helpInformation().includes("feed")).toBe(
        capabilities.length > 0,
      );
      expect(cli.helpInformation().includes("proactive")).toBe(
        capabilities.length > 0,
      );
      expect(buildHelpText().includes("okou proactive --help")).toBe(
        capabilities.length > 0,
      );
    },
  );

  it.each([
    [],
    ["file:write"],
    ["file:read"],
    ["artifact:read"],
    ["artifact:write"],
  ])(
    "shows artifacts with a visibility or download capability: %j",
    (...capabilities: string[]) => {
      vi.stubEnv("OKOU_TOKEN", buildOkouToken(capabilities));
      const cli = new Command("okou");
      registerCommands(cli);
      expect(cli.helpInformation().includes("artifact")).toBe(
        capabilities.some((capability) => {
          return (
            capability.startsWith("artifact:") || capability === "file:read"
          );
        }),
      );
      expect(buildHelpText().includes("okou artifact --help")).toBe(
        capabilities.some((capability) => {
          return (
            capability.startsWith("artifact:") || capability === "file:read"
          );
        }),
      );
    },
  );

  it.each([[], ["phone:write"], ["whatsapp:write"]])(
    "shows WhatsApp only with its own capability: %j",
    (...capabilities: string[]) => {
      vi.stubEnv("OKOU_TOKEN", buildOkouToken(capabilities));
      const cli = new Command("okou");
      registerCommands(cli);
      expect(cli.helpInformation().includes("whatsapp")).toBe(
        capabilities.includes("whatsapp:write"),
      );
    },
  );

  it.each([[], ["feishu:write"], ["lark:write"]])(
    "shows Lark only with its own capability: %j",
    (...capabilities: string[]) => {
      vi.stubEnv("OKOU_TOKEN", buildOkouToken(capabilities));
      const cli = new Command("okou");
      registerCommands(cli);
      expect(cli.helpInformation().includes("lark")).toBe(
        capabilities.includes("lark:write"),
      );
      expect(buildHelpText().includes("okou lark message send --help")).toBe(
        capabilities.includes("lark:write"),
      );
    },
  );

  it.each([
    {
      label: "feed help invocation",
      argv: ["node", "okou", "feed", "--help"],
      expectedName: "feed",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "proactive help invocation",
      argv: ["node", "okou", "proactive", "enable", "--help"],
      expectedName: "proactive",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "artifact sharing help invocation",
      argv: ["node", "okou", "artifact", "--help"],
      expectedName: "artifact",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "Lark help invocation",
      argv: ["node", "okou", "lark", "--help"],
      expectedName: "lark",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "data tool discovery help invocation",
      argv: ["node", "okou", "data", "tools", "--help"],
      expectedName: "data",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "direct canonical invocation",
      argv: ["node", "okou", "data", "call", "--help"],
      expectedName: "data",
      expectedHelpCode: "commander.helpDisplayed",
    },
    {
      label: "canonical help invocation",
      argv: ["node", "okou", "help", "data"],
      expectedName: "data",
      expectedHelpCode: "commander.help",
    },
  ])(
    "should lazy-load $label",
    async ({ argv, expectedName, expectedHelpCode }) => {
      vi.stubEnv(
        "OKOU_TOKEN",
        buildOkouToken([
          expectedName === "feed" || expectedName === "proactive"
            ? "suggestion:read"
            : expectedName === "lark"
              ? "lark:write"
              : expectedName === "artifact"
                ? "artifact:read"
                : "data-search:read",
        ]),
      );
      let helpOutput = "";
      const prog = new Command()
        .name("okou")
        .exitOverride()
        .configureOutput({
          writeOut: (text: string) => {
            helpOutput += text;
          },
        });

      await registerRequestedCommand(prog, argv);

      expect(prog.commands).toHaveLength(1);
      const loadedCommand = prog.commands[0];
      expect(loadedCommand?.name()).toBe(expectedName);
      function captureHelp(command: Command) {
        command.exitOverride().configureOutput({
          writeOut: (text: string) => {
            helpOutput += text;
          },
        });
        command.commands.forEach(captureHelp);
      }
      if (loadedCommand) captureHelp(loadedCommand);
      await expect(prog.parseAsync(argv)).rejects.toMatchObject({
        code: expectedHelpCode,
      });
      expect(helpOutput).toContain(`Usage: okou ${expectedName}`);
    },
  );

  it.each([
    ["slack", "message history"],
    ["imessage", "group list"],
    ["feishu", "message send"],
    ["lark", "chat list"],
    ["teams", "message send"],
    ["telegram", "message send"],
    ["phone", "message"],
    ["discord", "message history"],
    ["whatsapp", "message send"],
    ["wechat", "channel list"],
  ])("routes %s help to an available action", async (channel, action) => {
    vi.stubEnv(
      "OKOU_TOKEN",
      buildOkouToken([
        `${channel}:write`,
        "phone:write",
        "lark:read",
        "wechat:read",
        "discord:read",
        "slack:read",
      ]),
    );
    const root = new Command("okou");
    await registerRequestedCommand(root, ["node", "okou", channel, "--help"]);
    expect(commandHelp(root, channel)).toContain(
      `okou ${channel} ${action} --help`,
    );
    expect(commandHelp(root, channel, ...action.split(" "))).toContain(
      `Usage: okou ${channel} ${action}`,
    );
  });

  it("should reject help for an unknown command", async () => {
    const argv = ["node", "okou", "help", "not-a-command"];
    vi.stubEnv("OKOU_TOKEN", buildOkouToken(["data-search:read"]));
    let errorOutput = "";
    const prog = new Command()
      .name("okou")
      .exitOverride()
      .configureOutput({
        writeErr: (text: string) => {
          errorOutput += text;
        },
      });

    await registerRequestedCommand(prog, argv);

    await expect(prog.parseAsync(argv)).rejects.toMatchObject({
      code: "commander.unknownCommand",
    });
    expect(errorOutput).toContain("unknown command 'not-a-command'");
  });
});

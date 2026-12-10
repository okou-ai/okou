// Okou CLI entry point - standalone binary for Okou platform commands
// (no-op CLI release marker refreshed for production delivery at 2026-11-06T21:06:45+08:00)
// Sentry must be initialized before any other imports
import "./instrument.js";
import { Command } from "commander";
import { instrumentCommand } from "./sentry-command.js";
import { configureGlobalProxyFromEnv } from "./lib/network/proxy.js";
import {
  decodeSandboxTokenPayload,
  type SandboxTokenPayload,
} from "./lib/api/sandbox-token.js";
import { getOkouToken } from "./lib/okou-env.js";
import { artifactCommand } from "./commands/artifact/index.js";
import { isPaidToolEnabled } from "./lib/command/paid-tools.js";
import {
  observePiCliEntryImports,
  startPiCliObservation,
} from "./lib/pi-startup-timing.js";

import { withErrorHandler } from "./lib/command/with-error-handler.js";

import { isPiSession } from "./lib/pi-session-env.js";

observePiCliEntryImports();

interface CommandDefinition {
  name: string;
  description: string;
  load: (argv: string[]) => Promise<Command>;
}

/**
 * Map of command names to the capability required to see them.
 * Commands not in this map are hidden when OKOU_TOKEN is active.
 * Use an array when a top-level command has subcommands with different
 * capability gates and any one of them should make the command visible.
 * Use `null` for commands that should always be visible in sandbox.
 */
const COMMAND_CAPABILITY_MAP: Record<
  string,
  string | readonly string[] | null
> = {
  "__agent-loop": null,
  "__browser-proxy": null,
  __subagent_loop__: null,
  subagent: null,
  instructions: ["instructions:read", "instructions:write"],
  workflow: null,
  connector: ["connector:read", "connector:write"],
  remote: [
    "connector:read",
    "computer-use:shell:write",
    "ssh:write",
    "ssh:read",
  ],
  "remote-control": ["connector:read", "connector:write"],
  mcp: "connector:read",
  ssh: ["ssh:read", "ssh:write", "connector:read", "connector:write"],
  vnc: ["vnc:read", "vnc:write", "connector:read", "connector:write"],
  run: null,
  mail: "connector:read",
  email: "email:write",
  notify: "notify:write",
  doctor: null,
  credit: ["billing:read", "billing:write"],
  upgrade: null,
  model: null,
  subscription: ["subscription:read", "subscription:switch"],
  search: null,
  project: ["project:read", "project:write"],
  chat: [
    "chat-event:read",
    "chat-event:write",
    "chat-thread:read",
    "chat-thread:write",
  ],
  resource: null,
  github: ["github:read", "github:write"],
  slack: ["slack:read", "slack:write"],
  discord: ["discord:read", "discord:write"],
  wechat: ["wechat:read", "wechat:write"],
  feishu: "feishu:write",
  lark: "lark:write",
  teams: "teams:write",
  telegram: ["telegram:read", "telegram:write"],
  phone: ["phone:read", "phone:write"],
  imessage: ["phone:read", "phone:write"],
  sms: "phone:write",
  whatsapp: "whatsapp:write",
  whoami: null,
  "phone-use": "phone-use:read",
  "computer-use": "computer-use:write",
  pipe: "computer-use:shell:write",
  browser: ["browser:read", "browser:write"],
  intro: null,
  generate: null,
  web: null,
  video: null,
  host: ["host:read", "host:write"],
  artifact: ["artifact:read", "artifact:write", "file:read"],
  presentation: null,
  "presentation-template": "user-template:write",
  "user-template": "user-template:write",
  data: "data-search:read",
  banking: "banking:read",
  feed: ["suggestion:read", "suggestion:write"],
  proactive: ["suggestion:read", "suggestion:write"],
  wallet: ["wallet:read", "wallet:write"],
};

const RUN_ONLY_COMMANDS = new Set(["mcp", "run", "feed", "proactive"]);

const COMMAND_DEFINITIONS: readonly CommandDefinition[] = [
  {
    name: "proactive",
    description: "Read, enable or disable your Proactive settings",
    load: async () => {
      return (
        await import("./commands/proactive/index")
      ).createProactiveCommand();
    },
  },
  {
    name: "whatsapp",
    description: "Send messages and files to your connected WhatsApp account",
    load: async () => {
      return (await import("./commands/whatsapp/index")).whatsappCommand;
    },
  },
  {
    name: "feed",
    description: "Manage typed feed items from Okou",
    load: async () => {
      return (await import("./commands/feed/index")).feedCommand;
    },
  },
  {
    name: "notify",
    description: "Send notifications to yourself through Okou",
    load: async () => {
      return (await import("./commands/notify")).notifyCommand;
    },
  },
  {
    name: "artifact",
    description:
      "Read or set an owned artifact's visibility and return its URL",
    load: async () => {
      return artifactCommand;
    },
  },
  {
    name: "remote",
    description:
      "Run commands, transfer files, forward ports, and manage access on Remote Devices",
    load: async () => {
      return (await import("./commands/remote")).remoteCommand;
    },
  },
  {
    name: "ssh",
    description: "List authorized SSH hosts and execute remote commands",
    load: async () => {
      return (await import("./commands/ssh")).sshCommand;
    },
  },
  {
    name: "vnc",
    description: "Access authorized VNC hosts, capture desktops and send input",
    load: async () => {
      return (await import("./commands/vnc")).vncCommand;
    },
  },
  {
    name: "run",
    description: "Inspect observed usage for the current assigned Run",
    load: async () => {
      return (await import("./commands/run")).runCommand;
    },
  },
  {
    name: "__subagent_loop__",
    description: "Internal child Pi loop",
    load: async () => {
      return (await import("./commands/__subagent_loop__")).subagentLoopCommand;
    },
  },
  {
    name: "subagent",
    description: "Manage background Pi subagents in the current Run",
    load: async () => {
      return (await import("./commands/subagent/index")).subagentCommand;
    },
  },
  {
    name: "__agent-loop",
    description: "Internal sandbox agent loop",
    load: async () => {
      return (await import("./commands/__agent-loop")).agentLoopCommand;
    },
  },
  {
    name: "__browser-proxy",
    description: "Internal scoped Browser CDP proxy",
    load: async () => {
      return (await import("./commands/__browser-proxy")).browserProxyCommand;
    },
  },
  {
    name: "model",
    description: "List and select Okou or personal subscription models",
    load: async () => {
      return (await import("./commands/model")).modelCommand;
    },
  },
  {
    name: "subscription",
    description:
      "Inspect and switch personal subscriptions; create user-confirmed reset links",
    load: async () => {
      return (await import("./commands/subscription")).subscriptionCommand;
    },
  },
  {
    name: "instructions",
    description: "Read or replace your personal Instructions",
    load: async () => {
      return (
        await import("./commands/instructions")
      ).createInstructionsCommand();
    },
  },
  {
    name: "connector",
    description: "Check third-party service connections (GitHub, Slack, etc.)",
    load: async () => {
      return (await import("./commands/connector")).connectorCommand;
    },
  },
  {
    name: "remote-control",
    description:
      "Manage Cloudflare Access and Tailscale private-network configurations",
    load: async () => {
      return (await import("./commands/remote-control")).remoteControlCommand;
    },
  },
  {
    name: "mcp",
    description: "Use this Chat's current MCP connector accounts",
    load: async () => {
      return (await import("./commands/mcp")).mcpCommand;
    },
  },
  {
    name: "mail",
    description: "Review and send mail through Gmail or Outlook Mail",
    load: async () => {
      return (await import("./commands/mail")).mailCommand;
    },
  },
  {
    name: "email",
    description: "Manage the Email workspace binding and attach files",
    load: async () => {
      return (await import("./commands/email")).createEmailCommand();
    },
  },
  {
    name: "transcribe",
    description:
      "Transcribe ordered private audio clips with a multimodal model",
    load: async () => {
      return (await import("./commands/transcribe")).transcribeCommand;
    },
  },
  {
    name: "credit",
    description: "View or buy credits",
    load: async () => {
      return (await import("./commands/credit")).creditCommand;
    },
  },
  {
    name: "upgrade",
    description: "Create a workspace plan upgrade link",
    load: async () => {
      return (await import("./commands/upgrade")).upgradeCommand;
    },
  },
  {
    name: "doctor",
    description:
      "Diagnose runtime issues (connector health, permission denials)",
    load: async () => {
      return (await import("./commands/doctor")).doctorCommand;
    },
  },
  {
    name: "github",
    description: "Upload and download GitHub files",
    load: async () => {
      return (await import("./commands/github")).githubCommand;
    },
  },
  {
    name: "slack",
    description:
      "List channels, read history, send messages, and transfer files as the Slack bot",
    load: async () => {
      return (await import("./commands/slack")).slackCommand;
    },
  },
  {
    name: "wechat",
    description: "Connect WeChat, read recorded history and send messages",
    load: async () => {
      return (await import("./commands/wechat")).wechatCommand;
    },
  },
  {
    name: "discord",
    description:
      "List channels, read history, and send messages as the Discord bot",
    load: async () => {
      return (await import("./commands/discord")).discordCommand;
    },
  },
  {
    name: "lark",
    description: "Send messages and transfer files through Lark",
    load: async () => {
      return (await import("./commands/feishu")).createFeishuCommand("lark");
    },
  },
  {
    name: "feishu",
    description: "Send messages to Feishu as an organization bot",
    load: async () => {
      return (await import("./commands/feishu")).feishuCommand;
    },
  },
  {
    name: "teams",
    description:
      "Send Microsoft Teams messages, upload files, and download files",
    load: async () => {
      return (await import("./commands/teams")).teamsCommand;
    },
  },
  {
    name: "telegram",
    description:
      "Send messages and files through the official Okou Telegram bot",
    load: async () => {
      return (await import("./commands/telegram")).telegramCommand;
    },
  },
  {
    name: "phone",
    description:
      "Send phone messages, react to iMessages, share files, and download media",
    load: async () => {
      return (await import("./commands/phone")).phoneCommand;
    },
  },
  {
    name: "imessage",
    description: "Send messages, add reactions, and read group history",
    load: async () => {
      return (await import("./commands/imessage")).imessageCommand;
    },
  },
  {
    name: "sms",
    description: "Send text messages",
    load: async () => {
      return (await import("./commands/sms")).smsCommand;
    },
  },
  {
    name: "search",
    description: "Search chat or locate sources for direct analysis",
    load: async () => {
      return (await import("./commands/search")).searchCommand;
    },
  },
  {
    name: "project",
    description: "Manage your private Projects",
    load: async () => {
      return (await import("./commands/project")).projectCommand;
    },
  },
  {
    name: "chat",
    description: "Manage the current web chat thread",
    load: async () => {
      return (await import("./commands/chat")).chatCommand;
    },
  },
  {
    name: "resource",
    description: "Pull registry resources from private R2-backed archives",
    load: async () => {
      return (await import("./commands/resource")).resourceCommand;
    },
  },
  {
    name: "whoami",
    description: "Show user, workspace, Run ID, and capabilities",
    load: async () => {
      return (await import("./commands/whoami")).whoamiCommand;
    },
  },
  {
    name: "intro",
    description: "Print Okou's self-introduction and capability guide",
    load: async () => {
      return (await import("./commands/intro")).introCommand;
    },
  },
  {
    name: "workflow",
    description: "Manage workflows",
    load: async () => {
      return (await import("./commands/workflow")).workflowCommand;
    },
  },
  {
    name: "phone-use",
    description: "Internal iPhone automation",
    load: async () => {
      return (await import("./commands/phone-use")).phoneUseCommand;
    },
  },
  {
    name: "computer-use",
    description: "Desktop app computer use through Okou CLI",
    load: async (argv) => {
      const desktop = await import("./commands/computer-use");
      const [command, subcommand, operation] = getNonOptionArgs(argv);
      const optionTerminator = argv.indexOf("--", 2);
      const options = argv.slice(
        2,
        optionTerminator < 0 ? undefined : optionTerminator,
      );
      const helpRequested =
        command === "help" ||
        subcommand === "help" ||
        subcommand === undefined ||
        (subcommand === "shell" &&
          (operation === undefined || operation === "help")) ||
        options.some((arg) => {
          return arg === "--help" || arg === "-h";
        });
      return helpRequested
        ? desktop.computerUseCommandForHelp()
        : desktop.computerUseCommand;
    },
  },
  {
    name: "pipe",
    description:
      "Stream files and ports between the sandbox and a Desktop computer",
    load: async () => {
      return (await import("./commands/pipe")).pipeCommand;
    },
  },
  {
    name: "browser",
    description: "Managed remote browser sessions for agent-browser",
    load: async () => {
      return (await import("./commands/browser")).browserCommand;
    },
  },
  {
    name: "generate",
    description:
      "Generate assets via Okou's built-in pipelines or get connector skill-invocation guidance",
    load: async () => {
      return (await import("./commands/generate")).createGenerateCommand();
    },
  },
  {
    name: "web",
    description: "Upload and download files via the web chat endpoint",
    load: async () => {
      return (await import("./commands/web")).webCommand;
    },
  },
  {
    name: "video",
    description: "Video processing utilities",
    load: async () => {
      return (await import("./commands/video")).videoCommand;
    },
  },
  {
    name: "host",
    description: "Publish static sites and clone owned hosted site files",
    load: async () => {
      return (await import("./commands/host")).hostCommand;
    },
  },
  {
    name: "presentation",
    description: "Render presentations to page images and editable decks",
    load: async () => {
      return (await import("./commands/presentation")).presentationCommand;
    },
  },
  {
    name: "presentation-template",
    description: "Publish presentation templates extracted from a deck",
    load: async () => {
      return (await import("./commands/presentation-template"))
        .presentationTemplateCommand;
    },
  },
  {
    name: "user-template",
    description: "Publish custom templates compiled from a file you uploaded",
    load: async () => {
      return (await import("./commands/user-template")).userTemplateCommand;
    },
  },
  {
    name: "data",
    description: "Search and retrieve managed research data",
    load: async () => {
      return (await import("./commands/data")).createDataCommand();
    },
  },
  {
    name: "wallet",
    description: "Connect Link and request purchase approval",
    load: async () => {
      return (await import("./commands/wallet")).walletCommand;
    },
  },
  {
    name: "banking",
    description: "Use managed Okou banking services",
    load: async () => {
      return (await import("./commands/banking")).bankingCommand;
    },
  },
];

const COMMAND_DEFINITION_BY_NAME = new Map(
  COMMAND_DEFINITIONS.map((definition) => {
    return [definition.name, definition];
  }),
);

function createCommandStub(definition: CommandDefinition): Command {
  return new Command(definition.name).description(definition.description);
}

function buildDefaultCommands(): Command[] {
  return COMMAND_DEFINITIONS.map(createCommandStub);
}

function shouldHideCommand(
  name: string,
  payload: SandboxTokenPayload | undefined,
): boolean {
  if (name.startsWith("__")) return true;
  if (name === "subagent") return !isPiSession();
  if (!payload) return RUN_ONLY_COMMANDS.has(name);
  const requiredCap = COMMAND_CAPABILITY_MAP[name];
  if (requiredCap === undefined) return true;
  if (requiredCap === null) return false;
  if (typeof requiredCap !== "string") {
    return !requiredCap.some((capability) => {
      return payload.capabilities.includes(capability);
    });
  }
  return !payload.capabilities.includes(requiredCap);
}

function addCommandWithVisibility(
  prog: Command,
  cmd: Command,
  payload: SandboxTokenPayload | undefined,
): void {
  const hidden = shouldHideCommand(cmd.name(), payload);
  prog.addCommand(cmd, hidden ? { hidden: true } : {});
}

function getNonOptionArgs(argv: string[]): string[] {
  const args: string[] = [];

  for (const arg of argv.slice(2)) {
    if (arg === "--") {
      break;
    }
    if (arg.startsWith("-")) {
      continue;
    }
    args.push(arg);
  }

  return args;
}

function getRequestedCommandName(argv = process.argv): string | undefined {
  const [firstArg, secondArg] = getNonOptionArgs(argv);

  if (!firstArg) {
    return undefined;
  }

  if (firstArg === "help") {
    return secondArg;
  }

  return firstArg;
}

async function loadRequestedCommand(
  name: string | undefined,
  argv: string[],
): Promise<Command | undefined> {
  if (!name) {
    return undefined;
  }

  return COMMAND_DEFINITION_BY_NAME.get(name)?.load(argv);
}

export async function registerRequestedCommand(
  prog: Command,
  argv: string[] = process.argv,
): Promise<void> {
  const requestedCommandName = getRequestedCommandName(argv);
  const finishImport = startPiCliObservation("cli_command_import");
  let importOutcome: "success" | "error" = "error";
  let requestedCommand: Command | undefined;
  try {
    requestedCommand = await loadRequestedCommand(requestedCommandName, argv);
    importOutcome = "success";
  } finally {
    finishImport(importOutcome);
  }
  registerCommands(prog, requestedCommand ? [requestedCommand] : undefined);
  prog.addHelpText("after", () => {
    return buildHelpText(decodeSandboxTokenPayload());
  });

  if (
    getNonOptionArgs(argv)[0] === "help" &&
    requestedCommandName !== undefined &&
    requestedCommand === undefined
  ) {
    prog
      .command("help <command>", { hidden: true })
      .action((commandName: string) => {
        prog.error(`error: unknown command '${commandName}'`, {
          code: "commander.unknownCommand",
        });
      });
  }
}

function commandExampleIfVisible(
  name: string,
  example: string,
  payload: SandboxTokenPayload | undefined,
): string[] {
  return shouldHideCommand(name, payload) ? [] : [example];
}

export function buildHelpText(
  payload: SandboxTokenPayload | undefined = decodeSandboxTokenPayload(),
): string {
  const canReadHost = !payload || payload.capabilities.includes("host:read");
  const canWriteHost = !payload || payload.capabilities.includes("host:write");
  const examples = [
    "  Check a connector?     okou connector check --env-name <ENV_NAME>",
    ...(payload && !payload.capabilities.includes("billing:read")
      ? []
      : ["  Check credits?         okou credit"]),
    ...(payload && !payload.capabilities.includes("billing:write")
      ? []
      : ["  Buy credits?           okou credit 20000"]),
    ...commandExampleIfVisible(
      "upgrade",
      "  Upgrade plan?         okou upgrade pro",
      payload,
    ),
    "  Send a Slack message?  okou slack message send --help",
    ...commandExampleIfVisible(
      "discord",
      "  Use Discord?          okou discord --help",
      payload,
    ),
    ...commandExampleIfVisible(
      "feishu",
      "  Send Feishu?          okou feishu message send --help",
      payload,
    ),
    ...commandExampleIfVisible(
      "lark",
      "  Send Lark?            okou lark message send --help",
      payload,
    ),
    ...commandExampleIfVisible(
      "mail",
      "  Link Gmail draft?     okou mail link --help",
      payload,
    ),
    "  Send Teams?           okou teams message send --help",
    "  Upload Teams?         okou teams upload-file --help",
    "  Download Teams?       okou teams download-file --help",
    "  Upload GitHub?        okou github upload-file --help",
    "  Download GitHub?      okou github download-file --help",
    "  Send Telegram?         okou telegram message send --help",
    "  Upload Telegram?       okou telegram upload-file --help",
    "  Download Telegram?     okou telegram download-file --help",
    "  Find iMessage groups? okou imessage group list --help",
    "  Read group history?   okou imessage group history --help",
    "  Send iMessage?        okou imessage message send --help",
    "  Send SMS?             okou sms message send --help",
    "  Upload phone file?    okou phone upload-file --help",
    ...commandExampleIfVisible(
      "email",
      "  Upload email file?    okou email upload-file --help",
      payload,
    ),
    "  Download phone file?  okou phone download-file --help",
    "  List models?          okou model ls",
    "  Subscriptions?        okou subscription list",
    ...commandExampleIfVisible(
      "instructions",
      "  Personal Instructions? okou instructions view",
      payload,
    ),
    "  Manage workflows?     okou workflow --help",
    ...commandExampleIfVisible(
      "proactive",
      "  Proactive settings?    okou proactive --help",
      payload,
    ),
    ...commandExampleIfVisible(
      "chat",
      '  Rename this chat?     okou chat rename "New title"',
      payload,
    ),
    ...commandExampleIfVisible(
      "run",
      "  Inspect Run usage?    okou run usage --json",
      payload,
    ),
    ...commandExampleIfVisible(
      "subagent",
      "  Delegate Pi work?     okou subagent --help",
      payload,
    ),
    "  Introduce Okou?       okou intro",
    "  List generators?       okou generate --help",
    ...(isPaidToolEnabled("image-generation")
      ? [
          '  Generate final image?  okou generate image --raw-prompt "..." --wait',
          "  Image tasks: retrieve and deliver the final artifact before marking complete; a job receipt is not the final image. Query an existing job with okou generate get <id> --refresh; never regenerate to check progress.",
        ]
      : []),
    '  Generate website?      okou generate website --prompt "..."',
    ...(canWriteHost
      ? [
          '  Host a static site?    okou host ./dist --site my-site --title "My site" --spa',
        ]
      : []),
    ...(canReadHost
      ? ["  Clone hosted site?     okou host clone <public-slug>"]
      : []),
    ...commandExampleIfVisible(
      "artifact",
      "  Artifact visibility?   okou artifact --help",
      payload,
    ),
    ...commandExampleIfVisible(
      "data",
      "  Discover research tools? okou data tools",
      payload,
    ),
    ...commandExampleIfVisible(
      "banking",
      "  Read bank data?       okou banking accounts --json",
      payload,
    ),
    ...commandExampleIfVisible(
      "wallet",
      "  Link purchase consent? okou wallet guide",
      payload,
    ),
    "  Check your identity?   okou whoami",
  ];

  return `\nExamples:\n${examples.join("\n")}`;
}

/**
 * Apply OKOU_TOKEN visibility to top-level commands.
 * Commands not granted by the token are registered as hidden via
 * Commander's public `addCommand(cmd, { hidden: true })` API.
 * Without OKOU_TOKEN, globally available commands stay visible while
 * run-only commands remain hidden.
 *
 * @param commands - override default commands (used in tests)
 */
export function registerCommands(prog: Command, commands?: Command[]): void {
  instrumentCommand(prog);
  const token = getOkouToken();
  const payload = token ? decodeSandboxTokenPayload(token) : undefined;

  for (const cmd of commands ?? buildDefaultCommands()) {
    addCommandWithVisibility(prog, cmd, payload);
  }
}

const program = new Command();

declare const __CLI_VERSION__: string;

program
  .name("okou")
  .description("Okou CLI — interact with Okou from inside the sandbox")
  .version(__CLI_VERSION__);

export { program };

if (
  process.argv[1]?.endsWith("okou.js") ||
  process.argv[1]?.endsWith("okou.ts") ||
  process.argv[1]?.endsWith("okou")
) {
  const finishProxy = startPiCliObservation("cli_proxy");
  let proxyOutcome: "success" | "error" = "error";
  try {
    await configureGlobalProxyFromEnv();
    proxyOutcome = "success";
  } finally {
    finishProxy(proxyOutcome);
  }
  await withErrorHandler(async () => {
    await registerRequestedCommand(program);
    await program.parseAsync();
  })();
}

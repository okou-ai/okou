import process from "node:process";
import assert from "node:assert/strict";
import { encode } from "gpt-tokenizer/encoding/o200k_base";
import {
  CODEX_WEB_IMAGE_GENERATION_UPLOAD_PROMPT,
  renderRunPrompts,
  surfaceInstructions,
} from "../src/signals/services/run-prompt-and-skills.ts";
import { agentInstructions } from "../src/signals/services/thread-run-prompt/agent.ts";
import { runtimeInstructions } from "../src/signals/services/thread-run-prompt/runtime.ts";
import { userIdentity } from "../src/signals/services/thread-run-prompt/user.ts";
import { renderThreadWorkspaceContext } from "../src/signals/services/thread-run-prompt/thread-workspace.ts";
import { MCP_INSTRUCTION } from "../src/signals/services/connectors-context.service.ts";
import { COMPUTER_USE_INSTRUCTION } from "../src/signals/services/thread-run-prompt/computer-use.ts";
import { PHONE_USE_INSTRUCTION } from "../src/signals/services/thread-run-prompt/phone-use.ts";

const workspace = renderThreadWorkspaceContext({
  computerName: "MacBook Pro",
  path: "/Users/alex/Projects/demo",
  connectionId: "a6da56f5-2d65-43c1-aeb1-82fa2372e679",
  deviceId: "e4300865-13b0-4a96-87d6-97e4eadaa782",
});
const surfaces = [
  "web",
  "agent_run",
  "slack",
  "teams",
  "telegram",
  "discord",
  "feishu",
  "lark",
  "wechat",
  "email",
  "sms",
  "mms",
  "imessage",
  "whatsapp",
  "automation",
  "proactive",
];
const frameworks = ["claude-code", "codex", "pi", "antigravity"];
function measure(surface, framework, limited, phone, folder) {
  const channel = ["imessage", "whatsapp", "sms", "mms"].includes(surface)
    ? "agentphone"
    : surface === "lark"
      ? "feishu"
      : surface;
  const interactive = channel !== "automation" && channel !== "proactive";
  // These switches only add text. Use the maximal enabled set on every path.
  const variables = {
    ...agentInstructions(
      {
        disabledPaidTools: [],
        dataRouterEnabled: channel !== "proactive",
        bankingEnabled: true,
        larkEnabled: true,
        larkOfficialEnabled: true,
        wechatEnabled: true,
        artifactThreePointTimingEnabled: true,
        markdownHtmlPreviewEnabled: true,
      },
      limited,
      channel,
    ),
    userIdentity: userIdentity(
      "Alex Chen",
      "alex@example.org",
      "Asia/Shanghai",
    ),
    computerUseContext: interactive ? COMPUTER_USE_INSTRUCTION : "",
    phoneUseContext: phone ? PHONE_USE_INSTRUCTION : "",
    threadWorkspaceContext: interactive && folder ? workspace : "",
    connectors: MCP_INSTRUCTION,
    codexImageUpload:
      (framework === "codex" || framework === "pi") &&
      (channel === "web" || channel === "agent_run")
        ? CODEX_WEB_IMAGE_GENERATION_UPLOAD_PROMPT
        : "",
    ...runtimeInstructions(framework, true),
  };
  function render(turn) {
    return renderRunPrompts(
      {
        systemPromptVariables: {
          ...variables,
          platform: surface,
          integrationContext: "routing " + turn,
          channelUserIdentity: "sender " + turn,
        },
        userPromptVariables: {
          message: "message " + turn,
          channelHistory: "history " + turn,
        },
      },
      channel,
    );
  }
  const initial = render(1);
  assert.ok(
    initial.systemPrompt.includes(
      "Consult /home/user/.agents/memory/notes/user-profile.md",
    ),
  );
  const resumed = render(2);
  assert.equal(
    initial.systemPrompt,
    resumed.systemPrompt,
    "Turn data invalidates the system prefix",
  );
  assert.match(resumed.userPrompt, /history 2/);
  assert.match(resumed.runContext, /routing 2/);
  assert.doesNotMatch(resumed.runContext, /history 2/);
  const total = encode(initial.systemPrompt).length;
  return {
    total,
    surface,
    framework,
    limited,
    phone,
    folder,
    variables: {
      ...variables,
      surfaceInstructions: surfaceInstructions(channel, surface),
    },
  };
}
function deviceCases(surface, framework, limited) {
  const cases = [];
  for (const phone of [false, true]) {
    for (const folder of [false, true]) {
      cases.push(measure(surface, framework, limited, phone, folder));
    }
  }
  return cases;
}

const results = [];
for (const surface of surfaces) {
  const cases = [];
  for (const framework of frameworks) {
    for (const limited of [false, true]) {
      cases.push(...deviceCases(surface, framework, limited));
    }
  }
  results.push(...cases);
  process.stdout.write(
    `${surface}: ${Math.max(
      ...cases.map((item) => {
        return item.total;
      }),
    )}\n`,
  );
}
const [{ variables, ...worst }] = results.sort((a, b) => {
  return b.total - a.total;
});
if (worst.total > 900) {
  const parts = Object.fromEntries(
    Object.entries(variables).map(([key, value]) => {
      return [key, encode(value).length];
    }),
  );
  process.stdout.write(
    `::${worst.total > 1000 ? "error" : "warning"}::Appended system prompt ${JSON.stringify(worst)} tokens by section ${JSON.stringify(parts)}\n`,
  );
}
if (worst.total > 1000) {
  process.exitCode = 1;
}
process.stdout.write(
  `Checked ${results.length} appended system prompts (o200k_base)\n`,
);

import {
  stubChatActions,
  issuedActions,
  actionPath,
} from "../../../test/fixtures/chat-actions";
import { Command } from "commander";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { server } from "../../../mocks/server";
import { registerRequestedCommand } from "../../../okou";
stubChatActions();

const threadId = "059b308b-2876-4319-b48c-5835dc82551f";
const prompt = "Please resume my daily updates. Keep the schedule & format.";

async function run(...args: string[]) {
  const argv = ["node", "okou", "integration", "connect", ...args];
  const program = new Command();
  await registerRequestedCommand(program, argv);
  await program.parseAsync(argv);
}

beforeEach(() => {
  vi.stubEnv("OKOU_TOKEN", "test-token");
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_APP_URL", "https://app.okou.ai");
  vi.stubEnv("OKOU_CURRENT_INTEGRATION", "web");
  vi.stubEnv("OKOU_CHAT_THREAD_ID", threadId);
  vi.spyOn(console, "log").mockImplementation(() => {});
  vi.spyOn(console, "error").mockImplementation(() => {});
  vi.spyOn(process, "exit").mockImplementation(() => {
    throw new Error("command exited");
  });
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllEnvs();
});

it.each([
  "sms",
  "phone",
  "imessage",
  "agentphone",
  "discord",
  "slack",
  "teams",
  "email",
  "github",
  "telegram",
  "whatsapp",
])(
  "returns a direct %s card without creating a connection",
  async (channel) => {
    await run(channel, "--callback-prompt", prompt, "--json");
    const target = ["sms", "phone", "imessage"].includes(channel)
      ? "agentphone"
      : channel;
    expect(console.log).toHaveBeenCalledOnce();
    expect(
      JSON.parse(String(vi.mocked(console.log).mock.calls[0]?.[0])),
    ).toEqual({
      channel: target,
      flow: "connect",
      url: "https://app.okou.ai" + actionPath,
    });
    expect(issuedActions).toEqual([
      {
        schemaVersion: 1,
        resumePrompt: prompt,
        request: {
          actionType: "channel.connect",
          arguments: { channel: target },
        },
      },
    ]);
  },
);

it.each([
  ["wechat", FeatureSwitchKey.WechatIntegration],
  ["feishu", FeatureSwitchKey.FeishuIntegration],
  ["lark", FeatureSwitchKey.LarkIntegration],
] as const)("uses the workspace switch for %s", async (channel, key) => {
  const enabled: string[] = [];
  server.use(
    http.get("*/api/feature-switches/enabled", () => {
      return HttpResponse.json({ enabled });
    }),
  );
  await expect(run(channel, "--callback-prompt", prompt)).rejects.toThrow(
    "command exited",
  );
  expect(console.log).not.toHaveBeenCalled();
  enabled.push(key);
  await run(channel, "--callback-prompt", prompt);
  expect(console.log).toHaveBeenCalledWith(expect.stringContaining(actionPath));
  expect(console.log).toHaveBeenCalledWith(
    expect.stringContaining("on its own line"),
  );
});

it("omits chat claims on external channels, even when the run has an internal thread", async () => {
  vi.stubEnv("OKOU_CURRENT_INTEGRATION", "slack");
  await run("sms");
  expect(console.log).toHaveBeenCalledWith("https://app.okou.ai" + actionPath);
  await expect(run("sms", "--callback-prompt", prompt)).rejects.toThrow(
    "command exited",
  );
});

it.each([
  ["sms"],
  ["sms", "--callback-prompt", " "],
  ["sms", "--callback-prompt", "x".repeat(201)],
  ["invalid", "--callback-prompt", prompt],
])("rejects invalid arguments for %s", async (...args) => {
  await expect(run(...args)).rejects.toThrow("command exited");
  expect(console.log).not.toHaveBeenCalled();
});

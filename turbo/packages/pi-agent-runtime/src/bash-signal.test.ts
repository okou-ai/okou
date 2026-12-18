import { withInstantFinish } from "./instant-bash";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import {
  createFauxCore,
  fauxAssistantMessage,
  fauxToolCall,
} from "@earendil-works/pi-ai";
import {
  createAgentSession,
  createBashTool,
  DefaultResourceLoader,
  ModelRuntime,
  SessionManager,
  SettingsManager,
} from "@earendil-works/pi-coding-agent";
import { describe, expect, it, onTestFinished } from "vitest";

it("reports the shell's exit when background output reaches the Bash timeout", async () => {
  const root = await mkdtemp(join(tmpdir(), "pi-bash-background-timeout-"));
  onTestFinished(async () => {
    await rm(root, { recursive: true, force: true });
  });
  const tool = createBashTool(root, { shellPath: "/bin/bash" });

  await expect(
    tool.execute("background-timeout", {
      command:
        "node -e 'setInterval(() => process.stdout.write(\"background-output\\n\"), 10)' & exit 7",
      timeout: 0.5,
    }),
  ).rejects.toThrow(
    /The shell exited with code 7 after [\d.]+ seconds, but background processes it started kept writing output until the timeout/u,
  );
});

describe.each(["prompt", "pending-tools"] as const)(
  "Pi Bash signal recovery through %s",
  (entry) => {
    it.each(["SIGKILL", "SIGTERM"])(
      "reports %s as a tool failure and continues the same session",
      async (signal) => {
        const root = await mkdtemp(join(tmpdir(), "pi-bash-signal-"));
        onTestFinished(async () => {
          await rm(root, { recursive: true, force: true });
        });
        const killedCall = fauxAssistantMessage(
          fauxToolCall(
            "bash",
            {
              command: `printf 'output-before-signal\\n'; kill -${signal} $$`,
              timeout: 3,
            },
            { id: "killed-tool" },
          ),
          { stopReason: "toolUse" },
        );
        const faux = createFauxCore({
          api: "bash-signal-test",
          provider: "bash-signal-test",
        });
        faux.setResponses([
          ...(entry === "prompt" ? [killedCall] : []),
          fauxAssistantMessage(
            fauxToolCall(
              "bash",
              { command: "printf 'recovery-succeeded\\n'", timeout: 3 },
              { id: "recovery-tool" },
            ),
            { stopReason: "toolUse" },
          ),
          fauxAssistantMessage("Recovered from the interrupted tool."),
        ]);
        const modelRuntime = await ModelRuntime.create({
          allowModelNetwork: false,
          modelsPath: null,
          refreshOnCreate: false,
        });
        modelRuntime.registerProvider(faux.provider, {
          name: faux.provider,
          api: faux.api,
          baseUrl: faux.getModel().baseUrl,
          apiKey: "synthetic-key",
          streamSimple: faux.streamSimple,
          models: faux.models,
        });
        const sessionManager = SessionManager.create(root, root);
        if (entry === "pending-tools") {
          sessionManager.appendMessage({
            role: "user",
            content: "Continue after the tool is interrupted.",
            timestamp: 1,
          });
          sessionManager.appendMessage(killedCall);
        }
        const settingsManager = SettingsManager.inMemory({
          compaction: { enabled: false },
          retry: { enabled: false },
        });
        const agentDir = join(root, "agent");
        const resourceLoader = new DefaultResourceLoader({
          cwd: root,
          agentDir,
          settingsManager,
          noExtensions: true,
          noSkills: true,
          noPromptTemplates: true,
          noThemes: true,
        });
        await resourceLoader.reload();
        const { session } = await createAgentSession({
          cwd: root,
          agentDir,
          model: faux.getModel(),
          modelRuntime,
          sessionManager,
          settingsManager,
          resourceLoader,
          tools: ["bash"],
          customTools: [
            createBashTool(root, {
              shellPath: "/bin/bash",
              exposeSessionEnvironment: false,
            }),
          ],
        });
        try {
          if (entry === "prompt") {
            await session.prompt("Continue after the tool is interrupted.");
          } else {
            await session.continuePendingTools();
          }
        } finally {
          session.dispose();
        }

        const file = sessionManager.getSessionFile();
        if (!file) throw new Error("Expected a persisted Pi session");
        const messages =
          SessionManager.open(file).buildSessionContext().messages;
        const results = messages.filter((message) => {
          return message.role === "toolResult";
        });
        expect(results).toMatchObject([
          {
            toolCallId: "killed-tool",
            isError: true,
            content: [
              {
                type: "text",
                text: expect.stringContaining("output-before-signal"),
              },
            ],
          },
          {
            toolCallId: "recovery-tool",
            isError: false,
            content: [{ type: "text", text: "recovery-succeeded\n" }],
          },
        ]);
        expect(results[0]?.content).toEqual([
          {
            type: "text",
            text: expect.stringContaining(
              `Command exited with code ${signal === "SIGKILL" ? 137 : 143}`,
            ),
          },
        ]);
        expect(messages.at(-1)).toMatchObject({
          role: "assistant",
          content: [
            { type: "text", text: "Recovered from the interrupted tool." },
          ],
          stopReason: "stop",
        });
      },
    );
  },
);

it.each(["wait", "finish"])(
  "okou %s only ends the agent loop on acceptance",
  async (action) => {
    const root = await mkdtemp(join(tmpdir(), "pi-instant-"));
    onTestFinished(async () => {
      await rm(root, { recursive: true, force: true });
    });
    const faux = createFauxCore({
      api: "instant-test",
      provider: "instant-test",
    });
    faux.setResponses([
      fauxAssistantMessage(
        fauxToolCall(
          "bash",
          { command: "okou " + action },
          { id: "instant-tool" },
        ),
        { stopReason: "toolUse" },
      ),
      fauxAssistantMessage("Continued after waiting."),
    ]);
    const modelRuntime = await ModelRuntime.create({
      allowModelNetwork: false,
      modelsPath: null,
      refreshOnCreate: false,
    });
    modelRuntime.registerProvider(faux.provider, {
      name: faux.provider,
      api: faux.api,
      baseUrl: faux.getModel().baseUrl,
      apiKey: "synthetic-key",
      streamSimple: faux.streamSimple,
      models: faux.models,
    });
    const sessionManager = SessionManager.create(root, root);
    const settingsManager = SettingsManager.inMemory({
      compaction: { enabled: false },
      retry: { enabled: false },
    });
    const agentDir = join(root, "agent");
    const resourceLoader = new DefaultResourceLoader({
      cwd: root,
      agentDir,
      settingsManager,
      noExtensions: true,
      noSkills: true,
      noPromptTemplates: true,
      noThemes: true,
    });
    await resourceLoader.reload();
    const { session } = await createAgentSession({
      cwd: root,
      agentDir,
      model: faux.getModel(),
      modelRuntime,
      sessionManager,
      settingsManager,
      resourceLoader,
      tools: ["bash"],
      customTools: [
        withInstantFinish(
          createBashTool(root, {
            spawnHook: (context) => {
              return {
                ...context,
                command:
                  "okou() { printf 'Instant accepted.\\nComplete answer\\n'; }\n" +
                  context.command,
              };
            },
            shellPath: "/bin/bash",
            exposeSessionEnvironment: false,
          }),
        ),
      ],
    });

    try {
      await session.prompt("Answer the question");
      expect(session.agent.state.messages.at(-1)).toMatchObject(
        action === "finish"
          ? { role: "toolResult", isError: false, toolCallId: "instant-tool" }
          : {
              role: "assistant",
              content: [{ type: "text", text: "Continued after waiting." }],
            },
      );
    } finally {
      session.dispose();
    }
  },
);

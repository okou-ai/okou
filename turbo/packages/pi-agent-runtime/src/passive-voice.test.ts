import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  createFauxCore,
  fauxAssistantMessage,
  fauxToolCall,
} from "@earendil-works/pi-ai";
import {
  createAgentSession,
  ModelRuntime,
  SessionManager,
} from "@earendil-works/pi-coding-agent";
import { expect, it, onTestFinished } from "vitest";
import { attachPassiveVoice } from "./passive-voice";

it.each(["ready", "late", "tool"])(
  "only samples passive context on natural Pi requests (%s)",
  async (mode) => {
    const cwd = await mkdtemp(join(tmpdir(), "pi-passive-"));
    const socket = join(cwd, "voice");
    const hint = "Okou Inner Voice. Use GitHub.";
    let pending = mode === "ready" ? hint : "";
    const server = createServer((stream) => {
      stream.end(pending);
      pending = "";
    });
    onTestFinished(async () => {
      server.close();
      await rm(cwd, { recursive: true, force: true });
    });
    await new Promise<void>((resolve, reject) => {
      server.once("error", reject);
      server.listen(socket, resolve);
    });

    const faux = createFauxCore({ api: "voice-test", provider: "voice-test" });
    const observed: boolean[] = [];
    const file = join(cwd, "notes.txt");
    await writeFile(file, "test");
    faux.setResponses([
      (context) => {
        observed.push(JSON.stringify(context.messages).includes(hint));
        if (mode !== "ready") {
          pending = hint;
        }
        return mode === "tool"
          ? fauxAssistantMessage(fauxToolCall("read", { path: file }))
          : fauxAssistantMessage("Hi");
      },
      (context) => {
        observed.push(JSON.stringify(context.messages).includes(hint));
        return fauxAssistantMessage("Done");
      },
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
      apiKey: "test-api-key",
      streamSimple: faux.streamSimple,
      models: faux.models,
    });
    const { session } = await createAgentSession({
      cwd,
      agentDir: join(cwd, "agent"),
      model: faux.getModel(),
      modelRuntime,
      sessionManager: SessionManager.inMemory(cwd),
      tools: ["read"],
    });
    onTestFinished(() => {
      session.dispose();
    });
    attachPassiveVoice(session, socket);
    await session.prompt("hi");
    expect(observed).toEqual(
      mode === "tool" ? [false, true] : [mode === "ready"],
    );
    expect(JSON.stringify(session.messages)).not.toContain(hint);
    expect(faux.state.callCount).toBe(observed.length);
  },
);

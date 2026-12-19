import { createConnection } from "node:net";
import type { AgentSession } from "@earendil-works/pi-coding-agent";

// The Guest answers immediately, including an empty response while discovery
// is pending. The deadline only bounds local IPC if the Guest disappears.
async function takeHint(path: string): Promise<string | undefined> {
  const socket = createConnection({ path, signal: AbortSignal.timeout(100) });
  try {
    socket.setEncoding("utf8");
    let prompt = "";
    for await (const chunk of socket) {
      if (typeof chunk !== "string" || prompt.length + chunk.length > 1024) {
        return undefined;
      }
      prompt += chunk;
    }
    return prompt;
  } catch {
    // This optional context must never fail a model request.
    return undefined;
  } finally {
    socket.destroy();
  }
}

export function attachPassiveVoice(session: AgentSession, path: string): void {
  const { agent } = session;
  const transform = agent.transformContext;
  let delivered = false;
  agent.transformContext = async (messages, signal) => {
    const context = transform ? await transform(messages, signal) : messages;
    if (delivered || signal?.aborted) {
      return context;
    }
    const prompt = await takeHint(path);
    if (!prompt) {
      return context;
    }
    delivered = true;
    // Only alter the provider projection. Never enqueue a user turn, publish
    // a message event, or persist the hint in the resumed Pi session.
    return [
      ...context,
      { role: "user", content: prompt, timestamp: Date.now() },
    ];
  };
}

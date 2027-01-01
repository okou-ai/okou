import { expect, it } from "vitest";
import { agentChannel } from "../agent";

function incoming(...frames: unknown[]) {
  return agentChannel({
    readable: new ReadableStream<Uint8Array>({
      start(controller) {
        for (const frame of frames) {
          const data = new TextEncoder().encode(JSON.stringify(frame));
          const prefix = new Uint8Array(4);
          new DataView(prefix.buffer).setUint32(0, data.length);
          controller.enqueue(prefix);
          controller.enqueue(data);
        }
        controller.close();
      },
    }),
    writable: new WritableStream(),
    reset() {},
  });
}

const session = {
  name: "live",
  agent: "codex",
  cwd: "/Users/dev/项目/remote-agent",
  state: "idle",
  resumable: true,
};

it("delivers one complete catalog across frames and preserves the next event", async () => {
  const history = Array.from({ length: 600 }, (_, index) => {
    return { ...session, name: "build-" + index, state: "ended" };
  });
  const status = { type: "agentStatus", name: "live", state: "blocked" };
  const channel = incoming(
    { type: "agentSessions", sessions: history.slice(0, 250) },
    { type: "agentSessions", sessions: history.slice(250, 500) },
    {
      type: "agents",
      agents: ["codex"],
      sessions: [...history.slice(500), session],
    },
    status,
    { type: "agents", agents: ["codex"], sessions: [] },
  );
  await expect(channel.receive()).resolves.toStrictEqual({
    type: "agents",
    agents: ["codex"],
    sessions: [...history, session],
  });
  await expect(channel.receive()).resolves.toStrictEqual(status);
  await expect(channel.receive()).resolves.toMatchObject({ sessions: [] });
});

it("does not publish an interrupted catalog", async () => {
  const channel = incoming(
    { type: "agentSessions", sessions: [session] },
    { type: "detached" },
  );
  await expect(channel.receive()).rejects.toThrow("Incomplete agent catalog");
});

it("bounds the total bytes even when each catalog frame fits the tunnel", async () => {
  const page = {
    type: "agentSessions",
    sessions: [{ ...session, cwd: "a".repeat(64_000) }],
  };
  const channel = incoming(
    ...Array.from({ length: 132 }, () => {
      return page;
    }),
    {
      type: "agents",
      agents: ["codex"],
      sessions: [],
    },
  );
  await expect(channel.receive()).rejects.toThrow("Oversized agent catalog");
});

it("preserves known unavailable reasons and ignores omitted or unknown ones", async () => {
  const channel = incoming(
    { type: "unavailable", reason: "alreadyExists" },
    { type: "unavailable" },
    { type: "unavailable", reason: "futureReason" },
  );
  await expect(channel.receive()).resolves.toStrictEqual({
    type: "unavailable",
    reason: "alreadyExists",
  });
  await expect(channel.receive()).resolves.toStrictEqual({
    type: "unavailable",
  });
  await expect(channel.receive()).resolves.toStrictEqual({
    type: "unavailable",
  });
});

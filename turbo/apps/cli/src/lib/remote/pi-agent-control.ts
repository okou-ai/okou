import { timingSafeEqual } from "node:crypto";
import type { Socket } from "node:net";
import { literal, number, object, string, union } from "zod";
import { steerRunSubagent } from "../pi-subagents";
import type { LiveSubagents } from "./pi-live-subagents";

export const PI_CONTROL_REQUEST = 0x44;
const MAX_LINE_BYTES = 8192;
const requestId = string().min(1).max(128);
const delegate = object({
  type: literal("delegate"),
  requestId,
  target: union([literal("main"), number().int().nonnegative()]),
  message: string().trim().min(1),
}).strict();

// One watcher per Run. Each authenticated viewer gets a replacement snapshot
// on connect and on change, including terminal results after directory removal.
export class PiAgentControl {
  private agents: LiveSubagents = [];
  private snapshot = '{"type":"subagents","subagents":[]}\n';
  private readonly viewers = new Set<Socket>();

  constructor(
    private readonly root: string,
    private readonly steer: (message: string) => Promise<void>,
  ) {}

  update(agents: LiveSubagents, results: ReadonlyMap<number, string>) {
    this.agents = agents;
    this.snapshot =
      JSON.stringify({
        type: "subagents",
        subagents: agents.map((agent) => {
          return { ...agent, result: results.get(agent.id) };
        }),
      }) + "\n";
    for (const socket of this.viewers) this.send(socket, this.snapshot);
  }

  private send(socket: Socket, frame: string) {
    // Never let a stalled viewer retain an unbounded queue of snapshots.
    if (socket.writableLength > 256 * 1024) socket.destroy();
    else socket.write(frame);
  }

  private async dispatch(input: unknown) {
    const parsed = delegate.safeParse(input);
    if (!parsed.success) {
      const envelope = object({ requestId }).safeParse(input);
      return {
        requestId: envelope.data?.requestId ?? null,
        status: "rejected",
      };
    }
    const { target, message, requestId: id } = parsed.data;
    try {
      if (target === "main") {
        await this.steer(message);
      } else {
        const agent = this.agents.find((item) => {
          return item.id === target;
        });
        if (agent?.status !== "running")
          return { requestId: id, status: "rejected" };
        // The live index is zero-based. Pi reserves one-based directory IDs.
        await steerRunSubagent(this.root, String(target + 1), message);
      }
      return { requestId: id, status: "accepted" };
    } catch {
      // A task can settle between snapshot and admission. No automatic reroute.
      return { requestId: id, status: "rejected" };
    }
  }

  async serve(socket: Socket, key: string, signal: AbortSignal) {
    const expected = Buffer.from(key);
    let pending = Buffer.alloc(0);
    const decoder = new TextDecoder("utf-8", { fatal: true });
    try {
      for await (const chunk of socket) {
        if (!Buffer.isBuffer(chunk)) return;
        pending = Buffer.concat([pending, chunk]);
        if (!this.viewers.has(socket)) {
          if (pending.length < expected.length) continue;
          if (!timingSafeEqual(pending.subarray(0, expected.length), expected))
            return;
          pending = pending.subarray(expected.length);
          this.viewers.add(socket);
          this.send(socket, this.snapshot);
        }
        for (;;) {
          const end = pending.indexOf(10);
          if (end < 0 || end > MAX_LINE_BYTES) break;
          if (signal.aborted || socket.destroyed) return;
          const input: unknown = JSON.parse(
            decoder.decode(pending.subarray(0, end)),
          );
          pending = pending.subarray(end + 1);
          const receipt = await this.dispatch(input);
          this.send(
            socket,
            JSON.stringify({ type: "delegate", ...receipt }) + "\n",
          );
        }
        if (pending.length > MAX_LINE_BYTES) return;
      }
    } finally {
      this.viewers.delete(socket);
    }
  }
}

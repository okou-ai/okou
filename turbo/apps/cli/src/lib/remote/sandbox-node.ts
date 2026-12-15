import { localChannel } from "@okouai/core/node-tunnel/guest-relay";
import { once } from "node:events";
import { createConnection, createServer } from "node:net";
import { array, object, string, uuid } from "zod";
import { decodeSandboxTokenPayload } from "../api/config";
import type { ContextSource } from "./agent-context";

interface SandboxPublication {
  readonly context?: ContextSource;
  readonly ports: readonly number[];
  readonly agentPort?: number;
  readonly log: (message: string) => void;
  readonly ready: (runId: string, targets: readonly string[]) => void;
}

const readySchema = object({ runId: uuid(), targets: array(string()) });

// Keep the local registration open only for the lifetime of this service.
// The Guest owns authentication, relay pairing and the Run's node process.
export async function publishSandbox(
  options: SandboxPublication,
  parent: AbortSignal,
) {
  if (
    !options.context &&
    !options.ports.length &&
    options.agentPort === undefined
  )
    throw new Error(
      "Specify --port or --agent-port to publish a local service.",
    );
  const runId = uuid().parse(decodeSandboxTokenPayload()?.runId);
  const lifetime = new AbortController();
  const signal = AbortSignal.any([parent, lifetime.signal]);
  const source = options.context;
  const server = source
    ? createServer((socket) => {
        const reader = new AbortController();
        const streamSignal = AbortSignal.any([signal, reader.signal]);
        socket.on("error", () => {
          socket.destroy();
        });
        socket.on("close", () => {
          reader.abort();
        });
        // One optional, fixed-size probe per stream. A diagnostics ticket
        // cannot submit prompts, interrupt a turn or invoke tools.
        socket.once("data", (chunk: Buffer) => {
          if (chunk.length === 1 && chunk[0] === 0x3f) {
            socket.write('"pong"\n');
          }
        });
        void source
          .stream(streamSignal, async (data) => {
            if (!socket.write(data))
              await once(socket, "drain", { signal: streamSignal });
          })
          .catch(() => {
            if (!streamSignal.aborted) options.log("Context unavailable");
          })
          .finally(() => {
            socket.destroy();
          });
      })
    : undefined;
  try {
    signal.throwIfAborted();
    if (server && source) {
      source.start(signal);
      server.listen({ path: "/tmp/okou-context-" + runId + ".sock", signal });
      await once(server, "listening", { signal });
    }
    const socket = createConnection({
      path: "/tmp/okou-node-" + runId + ".sock",
      signal,
    });
    const channel = localChannel(socket);
    await channel.sendHeader({
      ports: options.ports,
      agentPort: options.agentPort,
      context: !!source,
    });
    const ready = readySchema.parse(await channel.readHeader());
    if (ready.runId !== runId) throw new Error("Unexpected node Run");
    options.ready(ready.runId, ready.targets);
    socket.resume();
    await once(socket, "close", { signal });
    if (!signal.aborted) throw new Error("Sandbox registration closed");
  } catch (error) {
    if (!signal.aborted) throw error;
  } finally {
    lifetime.abort();
    server?.close();
  }
}

import { createActivityPublisher } from "./activity-publisher";
import {
  LIVE_PROGRESS_REQUEST,
  RUN_ACTIVITY_REQUEST,
} from "@okouai/core/node-tunnel/agent-context";
import { localChannel } from "@okouai/core/node-tunnel/guest-relay";
import { once } from "node:events";
import { createConnection, createServer } from "node:net";
import { array, object, string, uuid } from "zod";
import { decodeSandboxTokenPayload } from "../api/config";
import { PI_CONTROL_REQUEST } from "./pi-agent-control";
import type { ContextSource } from "./agent-context";

interface SandboxPublication {
  readonly context?: ContextSource;
  readonly ports: readonly number[];
  readonly agentPort?: number;
  readonly log: (message: string) => void;
  readonly ready: (runId: string, targets: readonly string[]) => void;
}

const readySchema = object({
  runId: uuid(),
  targets: array(string()),
  contextKey: uuid().optional(),
});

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
  const { subscribe, observe, onProgress } = createActivityPublisher(
    runId,
    source,
    signal,
  );
  let contextKey: string | undefined;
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
        let progress = false;
        let controlling = false;
        socket.once("readable", () => {
          const first: unknown = socket.read(1);
          if (!Buffer.isBuffer(first)) return;
          const activity = first[0] === RUN_ACTIVITY_REQUEST;
          progress = activity || first[0] === LIVE_PROGRESS_REQUEST;
          if (activity) {
            subscribe(streamSignal, (panel) => {
              if (socket.writable && !socket.writableNeedDrain) {
                socket.write(JSON.stringify({ panel }) + "\n");
              }
            });
          }
          if (first[0] !== PI_CONTROL_REQUEST) {
            socket.resume();
            return;
          }
          if (!source.control || !contextKey || streamSignal.aborted) {
            socket.destroy();
            return;
          }
          controlling = true;
          const close = () => {
            socket.destroy();
          };
          void source.control
            .serve(socket, contextKey, streamSignal)
            .then(close, close);
        });
        void source
          .stream(
            streamSignal,
            async (data) => {
              if (controlling) return;
              if (!socket.write(data))
                await once(socket, "drain", { signal: streamSignal });
            },
            () => {
              return progress;
            },
          )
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
      source.start(signal, observe, onProgress);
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
    contextKey = ready.contextKey;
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

import { Channel, PROTOCOL_VERSION } from "./frames";
import { MAX_STREAMS, type TunnelLink } from "./links";
import type { NodeKind, NodeTunnelStream } from "./session";

/** A service decides how to reach its endpoint. The mux only sees bytes. */
export interface NodeEndpoint {
  serve(stream: NodeTunnelStream, protocol?: string): void;
  close(): void;
}
export type NodeService = (signal: AbortSignal) => Promise<NodeEndpoint>;
export interface Admission {
  readonly target: string;
  readonly expires: number;
}
export interface NodeRegistration {
  readonly kind: NodeKind;
  readonly nodeId: string;
  readonly version: string;
  readonly services: ReadonlyMap<string, NodeService>;
  authorize(ticket: string): Admission | null;
}

async function refuse(channel: Channel, code: string, message: string) {
  await channel.sendHeader({ type: "error", code, message });
  await channel.stream.close();
}

/** Serve v2 over an inbound Yamux link. The first stream owns the session. */
export function serveNode(link: TunnelLink, node: NodeRegistration): void {
  let control: Channel | undefined;
  let access: Admission | null = null;
  const handshake = setTimeout(() => {
    return link.close("Hello timed out", "abort");
  }, 10000);
  const clearHandshake = () => {
    clearTimeout(handshake);
  };
  void link.closed.then(clearHandshake, clearHandshake);

  async function handleControl(channel: Channel) {
    const hello = await channel.readHeader();
    const versions = hello.versions;
    if (
      hello.type !== "hello" ||
      !Array.isArray(versions) ||
      versions.length !== 2 ||
      versions[0] !== PROTOCOL_VERSION ||
      versions[1] !== PROTOCOL_VERSION ||
      typeof hello.ticket !== "string"
    ) {
      await refuse(channel, "protocol_error", "Expected a v2 hello");
      return;
    }
    const admission = node.authorize(hello.ticket);
    if (
      !admission ||
      !node.services.has(admission.target) ||
      admission.expires * 1000 <= Date.now()
    ) {
      await refuse(channel, "ticket_invalid", "Ticket is invalid or expired");
      return;
    }
    clearTimeout(handshake);
    access = admission;
    await channel.sendHeader({
      type: "welcome",
      version: PROTOCOL_VERSION,
      nodeId: node.nodeId,
      kind: node.kind,
      nodeVersion: node.version,
      services: [admission.target],
      sessionId: crypto.randomUUID(),
      ticketExp: admission.expires,
      limits: { maxStreams: MAX_STREAMS },
    });
    for (;;) {
      const request = await channel.readControl();
      if (!request) return;
      const next =
        request.type === "reauth" && typeof request.ticket === "string"
          ? node.authorize(request.ticket)
          : null;
      if (
        !next ||
        next.target !== admission.target ||
        next.expires * 1000 <= Date.now()
      ) {
        await channel.sendHeader({
          type: "error",
          code: "ticket_invalid",
          message: "Invalid renewal",
        });
        continue;
      }
      access = next;
      await channel.sendHeader({ type: "reauthOk", ticketExp: next.expires });
    }
  }

  async function open(channel: Channel, signal: AbortSignal) {
    const { target, protocol } = await channel.readHeader();
    if (!access || access.expires * 1000 <= Date.now()) {
      await refuse(channel, "unauthorized", "Authorize the session first");
      return;
    }
    const connect =
      target === access.target ? node.services.get(access.target) : undefined;
    if (!connect) {
      await refuse(channel, "refused", "Target is not authorized");
      return;
    }
    let endpoint: NodeEndpoint;
    try {
      endpoint = await connect(signal);
    } catch {
      if (!signal.aborted)
        await refuse(channel, "refused", "Local service unavailable");
      return;
    }
    if (signal.aborted) {
      endpoint.close();
      return;
    }
    signal.addEventListener(
      "abort",
      () => {
        return endpoint.close();
      },
      { once: true },
    );
    await channel.sendHeader({ type: "opened" });
    endpoint.serve(
      channel.body(),
      typeof protocol === "string" ? protocol : undefined,
    );
  }

  link.mux.addEventListener("stream", ({ detail: stream }) => {
    const channel = new Channel(stream);
    if (!control) {
      control = channel;
      void handleControl(channel).then(
        () => {
          return link.close("Control ended");
        },
        () => {
          return link.close("Control failed", "abort");
        },
      );
      return;
    }
    const lifetime = new AbortController();
    const timer = setTimeout(() => {
      return lifetime.abort();
    }, 10000);
    const stop = () => {
      clearTimeout(timer);
      lifetime.abort();
    };
    stream.addEventListener("close", stop, { once: true });
    lifetime.signal.addEventListener(
      "abort",
      () => {
        if (stream.status === "open") stream.abort(new Error("Open cancelled"));
      },
      { once: true },
    );
    void open(channel, lifetime.signal).then(
      () => {
        return clearTimeout(timer);
      },
      () => {
        stop();
      },
    );
  });
}

import { MAX_STREAMS, IROH_CONTROL_VERSION } from "./protocol";

export type NodeKind = "desktop" | "standalone" | "sandbox";

export interface NodeTunnelClientInfo {
  readonly kind: "web" | "cli";
  readonly version: string;
}

export interface NodeTunnelWelcome {
  readonly version: number;
  readonly nodeId: string;
  readonly kind: NodeKind;
  readonly nodeVersion: string;
  readonly screenFeatures?: readonly string[];
  readonly services: string[];
  readonly limits: {
    readonly maxStreams: number;
  };
  readonly sessionId: string;
  readonly ticketExp: number;
  readonly endpointId: string;
  readonly transportPath?: string;
}

/** A protocol error with a code from docs/node-tunnel-protocol.md. */
export class NodeTunnelError extends Error {
  constructor(
    readonly code: string,
    message: string,
  ) {
    super(message);
    this.name = "NodeTunnelError";
  }
}

export interface NodeTunnelStream {
  readonly readable: ReadableStream<Uint8Array>;
  readonly writable: WritableStream<Uint8Array>;
  reset(code: string, message: string): void;
}

/** Labels the node writes to the Desktop activity log for a stream. */
export interface NodeActivityLabels {
  readonly reason?: string;
  readonly threadId?: string;
  readonly threadTitle?: string;
}

/** The labels that are set, keyed by their wire names. */
export function definedLabels(
  labels: NodeActivityLabels,
): Partial<Record<keyof NodeActivityLabels, string>> {
  return Object.fromEntries(
    Object.entries({
      reason: labels.reason,
      threadId: labels.threadId,
      threadTitle: labels.threadTitle,
    }).filter(([, value]) => {
      return value !== undefined;
    }),
  );
}

export interface IrohNetworkStats {
  readonly direct: boolean;
  readonly rttMs: number | undefined;
  readonly homeRelay: string | undefined;
  readonly pathRelay: string | undefined;
}

export interface IrohSessionStats extends IrohNetworkStats {
  readonly computerRelay: string | undefined;
}

export interface NodeTunnelSession {
  readonly networkStats?: () => IrohSessionStats;
  readonly welcome: NodeTunnelWelcome;
  readonly closed: Promise<string>;
  openStream(
    target: string,
    options?: NodeActivityLabels & {
      readonly signal?: AbortSignal;
      readonly pairId?: string;
      /**
       * When true on a native stream transport (Tunnel v3 QUIC), return the
       * stream immediately after sending the Open header without waiting 1 RTT
       * for `opened`. Any server `error` reply still surfaces on read/write.
       */
      readonly pipelined?: boolean;
    },
  ): Promise<NodeTunnelStream>;
  reauth(ticket: string): Promise<void>;
  close(reason?: string): void;
}

const HANDSHAKE_TIMEOUT_MS = 10_000;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function streamRoute(welcome: NodeTunnelWelcome, target: string) {
  const [service] = welcome.services;
  if (welcome.kind === "sandbox") {
    if (target !== service) {
      throw new NodeTunnelError("policy_denied", "Unexpected Sandbox target");
    }
    return { target };
  }
  if (service === "svc:network") {
    if (!target.startsWith("tcp://")) {
      throw new NodeTunnelError("policy_denied", "Expected a TCP target");
    }
    return {
      target: service,
      operation: "tcp",
      address: target.slice("tcp://".length),
    };
  }
  if (!target.startsWith("svc:")) {
    throw new NodeTunnelError("policy_denied", "Expected a Control operation");
  }
  const operation = target === "svc:screen" ? "desktop" : target.slice(4);
  return { target: service, operation };
}

function parseWelcome(
  value: Record<string, unknown>,
  expectedEndpointId: string,
): NodeTunnelWelcome | null {
  const kind = value.kind;
  const limits = value.limits;
  if (
    value.version !== IROH_CONTROL_VERSION ||
    typeof value.nodeId !== "string" ||
    (kind !== "desktop" && kind !== "standalone" && kind !== "sandbox") ||
    typeof value.nodeVersion !== "string" ||
    !Array.isArray(value.services) ||
    value.services.length !== 1 ||
    typeof value.services[0] !== "string" ||
    (kind !== "sandbox" &&
      value.services[0] !== "svc:control" &&
      value.services[0] !== "svc:network") ||
    !isRecord(limits) ||
    typeof limits.maxStreams !== "number" ||
    typeof value.sessionId !== "string" ||
    typeof value.ticketExp !== "number"
  ) {
    return null;
  }
  if (value.endpointId !== expectedEndpointId) {
    throw new NodeTunnelError(
      "endpoint_mismatch",
      "The node answered with an unexpected iroh EndpointId",
    );
  }
  return {
    version: value.version,
    nodeId: value.nodeId,
    kind,
    nodeVersion: value.nodeVersion,
    screenFeatures: Array.isArray(value.screenFeatures)
      ? value.screenFeatures.filter((feature): feature is string => {
          return typeof feature === "string";
        })
      : [],
    services: [value.services[0]],
    limits: {
      maxStreams: Number(limits.maxStreams),
    },
    sessionId: value.sessionId,
    ticketExp: value.ticketExp,
    endpointId: value.endpointId,
    ...(typeof value.transportPath === "string"
      ? { transportPath: value.transportPath }
      : {}),
  };
}

function controlError(value: Record<string, unknown>): NodeTunnelError {
  return new NodeTunnelError(
    typeof value.code === "string" ? value.code : "protocol_error",
    typeof value.message === "string"
      ? value.message
      : "Node rejected the request",
  );
}

interface PendingControl {
  readonly resolve: (value: Record<string, unknown>) => void;
  readonly reject: (error: Error) => void;
}

export interface StreamChannel {
  readControl(): Promise<Record<string, unknown> | null>;
  readHeader(): Promise<Record<string, unknown>>;
  sendHeader(value: unknown): Promise<void>;
  body(): NodeTunnelStream;
  abort(error: Error): void;
  onClose(callback: () => void): void;
  /**
   * Optional write-only body handle safe to use immediately after `sendHeader`
   * while `readHeader` is still awaiting the server's `opened` / `error` reply.
   */
  pipelinedWritable?(): WritableStream<Uint8Array>;
}

export interface NativeTunnelLink {
  readonly closed: Promise<string>;
  close(reason: string, mode?: "normal" | "abort"): void;
  readonly networkStats?: () => IrohNetworkStats;
  readonly streamCount: number;
  open(): Promise<StreamChannel>;
}

class TunnelSessionImpl implements NodeTunnelSession {
  welcome!: NodeTunnelWelcome;
  readonly networkStats?: NodeTunnelSession["networkStats"];
  private computerRelay?: string;

  private readonly pendingControls: PendingControl[] = [];
  private draining = false;
  private closeReason: string | null = null;
  private control!: StreamChannel;

  constructor(private readonly link: NativeTunnelLink) {
    if (link.networkStats) {
      const sample = link.networkStats.bind(link);
      this.networkStats = () => {
        return { ...sample(), computerRelay: this.computerRelay };
      };
    }
    void link.closed.then(
      (reason) => {
        this.close(reason);
      },
      () => {
        this.close("Tunnel link failed", "abort");
      },
    );
  }

  get closed(): Promise<string> {
    return this.link.closed;
  }

  private async receiveControl(): Promise<void> {
    while (this.closeReason === null) {
      const message = await this.control.readControl();
      if (!message) return this.close("Control stream closed");
      if (message.type === "goaway") this.draining = true;
      else if (message.type === "homeRelay" && this.networkStats) {
        // Notifications never consume a pending handshake or reauth response.
        const host = message.host;
        this.computerRelay =
          typeof host === "string" && /^[a-z0-9.:[\]-]{1,253}$/iu.test(host)
            ? host
            : undefined;
      } else this.pendingControls.shift()?.resolve(message);
    }
  }

  private request(value: unknown): Promise<Record<string, unknown>> {
    if (this.closeReason !== null)
      throw new NodeTunnelError("internal", this.closeReason);
    const reply = this.nextControl(HANDSHAKE_TIMEOUT_MS);
    void this.control.sendHeader(value).catch(() => {
      this.close("Control write failed", "abort");
    });
    return reply;
  }

  async handshake(
    ticket: string,
    client: NodeTunnelClientInfo,
    expectedNodeId: string,
    expectedEndpointId: string,
  ): Promise<void> {
    this.control = await this.link.open();
    void this.receiveControl().catch(() => {
      this.close("Control stream closed", "abort");
    });
    const message = await this.request({
      type: "hello",
      ...(this.networkStats ? { watchRelay: true } : {}),
      versions: [IROH_CONTROL_VERSION, IROH_CONTROL_VERSION],
      ticket,
      client,
    });
    if (message.type === "error") throw controlError(message);
    const welcome =
      message.type === "welcome"
        ? parseWelcome(message, expectedEndpointId)
        : null;
    if (!welcome) {
      throw new NodeTunnelError("protocol_error", "Expected welcome from node");
    }
    if (welcome.nodeId !== expectedNodeId) {
      throw new NodeTunnelError(
        "node_mismatch",
        "The node answering this tunnel is not the expected device",
      );
    }
    this.welcome = welcome;
  }

  async openStream(
    target: string,
    options: NodeActivityLabels & {
      readonly signal?: AbortSignal;
      readonly pairId?: string;
      readonly pipelined?: boolean;
    } = {},
  ): Promise<NodeTunnelStream> {
    options.signal?.throwIfAborted();

    if (this.draining)
      throw new NodeTunnelError("going_away", "Tunnel session is draining");
    if (this.closeReason !== null)
      throw new NodeTunnelError("internal", this.closeReason);
    const limit = Math.min(MAX_STREAMS, this.welcome.limits.maxStreams);
    if (this.link.streamCount > limit)
      throw new NodeTunnelError(
        "too_many_streams",
        `At most ${limit} streams can be open`,
      );
    const route = streamRoute(this.welcome, target);
    const channel = await this.link.open();
    const abort = () => {
      channel.abort(new NodeTunnelError("cancelled", "Request aborted"));
    };
    const signal = options.signal;
    signal?.addEventListener("abort", abort, { once: true });
    const cleanup = () => {
      signal?.removeEventListener("abort", abort);
    };
    channel.onClose(cleanup);
    try {
      signal?.throwIfAborted();
      await channel.sendHeader({
        ...route,
        pairId: options.pairId,
        ...definedLabels(options),
      });
      if (options.pipelined && channel.pipelinedWritable) {
        const openAck = channel
          .readHeader()
          .then((reply) => {
            if (reply.type === "error") throw controlError(reply);
            if (reply.type !== "opened") {
              throw new NodeTunnelError("protocol_error", "Expected opened");
            }
          })
          .catch((error: unknown) => {
            cleanup();
            channel.abort(new Error("Open failed"));
            throw error;
          });
        // Avoid unhandled rejection warnings when the caller cancels early.
        openAck.catch(() => {
          return undefined;
        });

        const rawWriter = channel.pipelinedWritable().getWriter();
        let bodyReader: ReadableStreamDefaultReader<Uint8Array> | null = null;
        let failed: unknown = null;

        const rethrowOpenOrFallback = async (
          fallback: unknown,
        ): Promise<never> => {
          await openAck;
          throw fallback;
        };

        const readable = new ReadableStream<Uint8Array>({
          async pull(controller) {
            try {
              if (!bodyReader) {
                await openAck;
                bodyReader = channel.body().readable.getReader();
              }
              const next = await bodyReader.read();
              if (next.done) {
                controller.close();
              } else {
                controller.enqueue(next.value);
              }
            } catch (error) {
              failed = error;
              controller.error(error);
            }
          },
          async cancel(reason) {
            if (bodyReader) {
              await bodyReader.cancel(reason).catch(() => {
                return undefined;
              });
            } else {
              channel.abort(
                new NodeTunnelError("cancelled", "Stream cancelled"),
              );
            }
          },
        });

        const writable = new WritableStream<Uint8Array>({
          async write(chunk) {
            if (failed !== null) throw failed;
            try {
              await rawWriter.write(chunk);
            } catch (writeError) {
              await rethrowOpenOrFallback(writeError);
            }
          },
          async close() {
            if (failed !== null) throw failed;
            try {
              await rawWriter.close();
            } catch (closeError) {
              await rethrowOpenOrFallback(closeError);
            }
          },
          async abort(reason) {
            await rawWriter.abort(reason).catch(() => {
              return undefined;
            });
            channel.abort(new NodeTunnelError("cancelled", "Stream aborted"));
          },
        });

        return {
          readable,
          writable,
          reset(code: string, message: string) {
            channel.abort(new NodeTunnelError(code, message));
          },
        };
      }
      const reply = await channel.readHeader();
      if (reply.type === "error") throw controlError(reply);
      if (reply.type !== "opened")
        throw new NodeTunnelError("protocol_error", "Expected opened");
      return channel.body();
    } catch (error) {
      cleanup();
      channel.abort(new Error("Open failed"));
      throw error;
    }
  }

  async reauth(ticket: string): Promise<void> {
    const message = await this.request({ type: "reauth", ticket });
    if (message.type === "error") throw controlError(message);
    if (message.type !== "reauthOk" || typeof message.ticketExp !== "number") {
      throw new NodeTunnelError(
        "protocol_error",
        "Expected reauthOk from node",
      );
    }
    this.welcome = { ...this.welcome, ticketExp: message.ticketExp };
  }

  close(reason = "closed by client", mode?: "normal" | "abort"): void {
    if (this.closeReason !== null) return;
    this.closeReason = reason;
    const pending = this.pendingControls.splice(0);
    for (const request of pending)
      request.reject(new NodeTunnelError("internal", reason));
    this.link.close(reason, pending.length ? "abort" : mode);
  }

  private nextControl(timeoutMs: number): Promise<Record<string, unknown>> {
    return new Promise<Record<string, unknown>>((resolve, reject) => {
      const timer = setTimeout(() => {
        const index = this.pendingControls.indexOf(entry);
        if (index !== -1) this.pendingControls.splice(index, 1);
        reject(new NodeTunnelError("timeout", "Node did not answer in time"));
        this.close("Control timed out", "abort");
      }, timeoutMs);
      const entry: PendingControl = {
        resolve: (value) => {
          clearTimeout(timer);
          resolve(value);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      };
      this.pendingControls.push(entry);
    });
  }
}

export async function startTunnelSession(
  link: NativeTunnelLink,
  options: {
    readonly ticket: string;
    readonly client: NodeTunnelClientInfo;
    readonly expectedNodeId: string;
    readonly expectedEndpointId: string;
    readonly signal: AbortSignal;
  },
): Promise<NodeTunnelSession> {
  const session = new TunnelSessionImpl(link);
  const onAbort = () => {
    session.close("aborted", "abort");
  };
  options.signal.addEventListener("abort", onAbort, { once: true });
  try {
    options.signal.throwIfAborted();
    await session.handshake(
      options.ticket,
      options.client,
      options.expectedNodeId,
      options.expectedEndpointId,
    );
    return session;
  } catch (error) {
    session.close("handshake failed", "abort");
    throw error;
  } finally {
    options.signal.removeEventListener("abort", onAbort);
  }
}

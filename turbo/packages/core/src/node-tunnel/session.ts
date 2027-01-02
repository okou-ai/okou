import { MAX_STREAMS, IROH_CONTROL_VERSION } from "./protocol";
import { underReadBytes } from "./v3/mux";
import { wasmCause, wasmStreamCause, type WasmCause } from "./wasm-error";

export type NodeKind = "desktop" | "standalone" | "android" | "sandbox";

export interface NodeTunnelClientInfo {
  readonly kind: "web" | "cli";
  readonly version: string;
}

const fsFeatures = new Set([
  "stat",
  "entries",
  "mkdir",
  "remove",
  "rename",
  "writeNoOverwrite",
  "writeConditional",
  "fileVersion",
  "mkdirParents",
  "removeRecursive",
  "renameOverwrite",
  "transfer",
]);

export interface NodeTunnelWelcome {
  readonly version: number;
  readonly nodeId: string;
  readonly kind: NodeKind;
  readonly nodeVersion: string;
  readonly fsFeatures?: readonly string[];
  readonly screenFeatures?: readonly string[];
  readonly chromeTabGroupTitle?: boolean;
  readonly streamGrants?: boolean;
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

// A peer error frame with the same code is still a protocol refusal.
export class NodeControlClosedError extends NodeTunnelError {
  constructor(
    override readonly code: "node_shutdown" | "publication_withdrawn",
    request: "hello" | "reauth",
  ) {
    super(
      code,
      code === "node_shutdown"
        ? `Node shut down during ${request}`
        : "Publication withdrawn during hello",
    );
  }
}

// The connection or its control reader can close before the first openStream.
// A peer's protocol error frame cannot supply this transport classification.
export class NodeTransportClosedError extends NodeTunnelError {
  constructor(
    message: string,
    readonly closeCause: WasmCause,
  ) {
    super("internal", message);
  }
}

// Only the local adapter can identify the source of a missing download FIN.
export class LocalStreamClosedError extends NodeTunnelError {
  constructor(readonly diagnostics: { service: string; cause: string }) {
    super("internal", "Local stream closed before FIN");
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
  readonly relayRegions: ReadonlyMap<string, string>;
}

export interface DirectStreamReservation {
  readonly socketPath: string;
  readonly openHeader: Record<string, unknown>;
  cancel(id: number): void;
  release(): void;
}

export interface NodeTunnelSession {
  readonly networkStats?: () => IrohSessionStats;
  readonly welcome: NodeTunnelWelcome;
  readonly closed: Promise<string>;
  openStream(
    target: string,
    options?: NodeActivityLabels & {
      readonly signal?: AbortSignal;
      readonly authorization?: { ticket: string } | { desktop: string };
      /**
       * When true on a native stream transport (Tunnel v3 QUIC), return the
       * stream immediately after sending the Open header without waiting 1 RTT
       * for `opened`. Any server `error` reply still surfaces on read/write.
       */
      readonly pipelined?: boolean;
    },
  ): Promise<NodeTunnelStream>;
  reserveDirectStream?(
    target: string,
    options?: NodeActivityLabels & {
      readonly authorization?: { ticket: string } | { desktop: string };
    },
  ): DirectStreamReservation;
  reauth(ticket: string): Promise<void>;
  close(reason?: string): void;
}

const HANDSHAKE_TIMEOUT_MS = 10_000;

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function streamRoute(welcome: NodeTunnelWelcome, target: string) {
  const [service] = welcome.services;
  if (service === undefined) {
    throw new NodeTunnelError(
      "policy_denied",
      "No active service on this host",
    );
  }
  if (service === "svc:agent" || service === "svc:agent:context") {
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

function validWelcomeServices(
  kind: NodeKind,
  services: unknown[],
): services is string[] {
  if (services.length === 0) return kind === "android";
  if (services.length !== 1) return false;
  const [service] = services;
  if (service === "svc:network" || service === "svc:control") return true;
  return (
    kind === "sandbox" &&
    (service === "svc:agent" || service === "svc:agent:context")
  );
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
    (kind !== "desktop" &&
      kind !== "standalone" &&
      kind !== "android" &&
      kind !== "sandbox") ||
    typeof value.nodeVersion !== "string" ||
    !Array.isArray(value.services) ||
    !validWelcomeServices(kind, value.services) ||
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
    chromeTabGroupTitle: value.chromeTabGroupTitle === true,
    streamGrants: value.streamGrants === true,
    fsFeatures: Array.isArray(value.fsFeatures)
      ? value.fsFeatures.filter((feature): feature is string => {
          return typeof feature === "string" && fsFeatures.has(feature);
        })
      : [],
    screenFeatures: Array.isArray(value.screenFeatures)
      ? value.screenFeatures.filter((feature): feature is string => {
          return typeof feature === "string";
        })
      : [],
    services: value.services,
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

// Only retain who closed the link and the handshake stage.
function handshakeClosed(
  peer: boolean,
  stage:
    | "while opening the control stream"
    | "while awaiting welcome"
    | "after welcome, before session handoff",
) {
  const event = peer ? "Peer aborted the tunnel" : "Tunnel link closed";
  return new NodeTunnelError("handshake_closed", `${event} ${stage}`);
}

function helloClose(cause: WasmCause | undefined) {
  if (cause === "node_shutdown" || cause === "publication_withdrawn") {
    return new NodeControlClosedError(cause, "hello");
  }
  return undefined;
}

function controlOpenError(error: unknown) {
  // WASM openBiStream can reject before waitClosed resolves.
  if (error instanceof Error) return error;
  const cause = wasmCause("open_bi failed", error);
  const closed = helloClose(cause);
  if (closed) return closed;
  if (cause === "peer_aborted") {
    return handshakeClosed(true, "while opening the control stream");
  }
  return new NodeTunnelError(
    "internal",
    "Could not open the tunnel control stream",
  );
}

export interface StreamChannel {
  /** Stop prefetching without discarding a control frame already received. */
  readonly readAhead?: {
    /** Undefined while open, null on FIN, otherwise the terminal error. */
    readonly end: unknown;
    finish(error: Error): void;
  };
  readControl(): Promise<Record<string, unknown> | null>;
  readHeader(): Promise<Record<string, unknown>>;
  sendHeader(value: unknown): Promise<void>;
  body(opened?: Promise<void>): NodeTunnelStream;
  abort(error: Error): void;
  onClose(callback: () => void): void;
}

export interface LocalStreamEndpoint {
  readonly path: string;
  cancel(id: number): void;
}

export interface NativeTunnelLink {
  readonly closed: Promise<string>;
  /** The transport may already have failed open() when closed settles first. */
  readonly openFailure?: NodeTunnelError | undefined;
  close(reason: string, mode?: "normal" | "abort"): void;
  readonly networkStats?: () => IrohNetworkStats;
  readonly streamCount: number;
  readonly localStream?: LocalStreamEndpoint;
  open(target?: string): Promise<StreamChannel>;
}

class TunnelSessionImpl implements NodeTunnelSession {
  welcome!: NodeTunnelWelcome;
  readonly networkStats?: NodeTunnelSession["networkStats"];
  private computerRelay?: string;

  private abortOpen?: (error: Error) => void;
  private pending?: PendingControl;
  private draining = false;
  private directStreams = 0;
  private phase: "opening" | "hello" | "ready" = "opening";
  private shutdown?: { reason: string; error?: Error };
  private control!: StreamChannel;

  constructor(
    private readonly link: NativeTunnelLink,
    relayRegions: ReadonlyMap<string, string>,
  ) {
    if (link.networkStats) {
      const sample = link.networkStats.bind(link);
      this.networkStats = () => {
        return { ...sample(), computerRelay: this.computerRelay, relayRegions };
      };
    }
    void link.closed.then(
      (reason) => {
        this.transportClosed(wasmCause("connection closed", reason), {
          link: reason,
        });
      },
      () => {
        this.close("Tunnel link failed", "abort");
      },
    );
  }

  get closed(): Promise<string> {
    return this.link.closed;
  }

  private transportClosed(
    cause: WasmCause | undefined,
    source: { link: string } | { control: string },
  ) {
    if (this.shutdown) return;
    if (this.phase === "opening") {
      this.close(
        "handshake failed",
        "abort",
        this.link.openFailure ??
          helloClose(cause) ??
          handshakeClosed(
            cause === "peer_aborted",
            "while opening the control stream",
          ),
      );
      return;
    }
    if (this.phase === "hello") {
      const error = this.helloFailure(cause, source);
      // A normal rejection also closes the link after sending the reply.
      // Drain buffered frames before settling a pending hello.
      if ("link" in source && this.pending && this.control.readAhead) {
        this.control.readAhead.finish(error);
      } else {
        this.close("handshake failed", "abort", error);
      }
      return;
    }
    if (this.pending && cause === "node_shutdown") {
      const error = new NodeControlClosedError(cause, "reauth");
      this.close(error.message, "abort", error);
      this.control.abort(error);
      return;
    }
    const message =
      "control" in source
        ? source.control
        : this.pending
          ? source.link
          : "Tunnel link closed after startup";
    // After handoff, a new stream can race the disconnect.
    const error =
      !this.pending && cause
        ? new NodeTransportClosedError(message, cause)
        : undefined;
    this.close(message, "abort", error);
  }

  private helloFailure(
    cause: WasmCause | undefined,
    source: { link: string } | { control: string },
  ) {
    const closed = helloClose(cause);
    if (closed) return closed;
    if ("control" in source)
      return new NodeTunnelError("internal", source.control);
    return handshakeClosed(
      cause === "peer_aborted",
      this.pending
        ? "while awaiting welcome"
        : "after welcome, before session handoff",
    );
  }

  private controlFailure(reason: unknown) {
    if (
      reason instanceof NodeTunnelError &&
      reason === this.control.readAhead?.end
    )
      return reason;
    return this.helloFailure(wasmStreamCause(reason), {
      control: "Control stream closed",
    });
  }

  private throwIfClosed() {
    if (this.shutdown) {
      throw (
        this.shutdown.error ??
        new NodeTunnelError("internal", this.shutdown.reason)
      );
    }
  }

  // The control reply can settle before the caller takes ownership.
  handoff(signal: AbortSignal): NodeTunnelSession {
    this.throwIfClosed();
    signal.throwIfAborted();
    const end = this.control.readAhead?.end;
    if (end !== undefined) throw this.controlFailure(end);
    this.phase = "ready";
    return this;
  }

  private onControlEnd(reason: unknown) {
    if (this.phase !== "hello") {
      this.transportClosed(wasmStreamCause(reason), {
        control: "Control stream closed",
      });
      return;
    }
    // A link close can arrive after FIN while the decoder is still reading
    // the final frame. Only an incomplete or absent reply needs that cause.
    const cause =
      reason === null || underReadBytes(reason) !== undefined
        ? this.control.readAhead?.end
        : reason;
    this.close("Control stream closed", "abort", this.controlFailure(cause));
  }

  private async receiveControl(): Promise<void> {
    while (!this.shutdown) {
      const message = await this.control.readControl();
      if (!message) return this.onControlEnd(null);
      if (message.type === "goaway") this.draining = true;
      else if (message.type === "homeRelay" && this.networkStats) {
        // Notifications never consume a pending handshake or reauth response.
        const host = message.host;
        this.computerRelay =
          typeof host === "string" && /^[a-z0-9.:[\]-]{1,253}$/iu.test(host)
            ? host
            : undefined;
      } else {
        const pending = this.pending;
        this.pending = undefined;
        pending?.resolve(message);
      }
    }
  }

  private request(value: unknown): Promise<Record<string, unknown>> {
    this.throwIfClosed();
    if (this.pending)
      throw new NodeTunnelError(
        "protocol_error",
        "Control request already in progress",
      );
    const reply = this.nextControl();
    void this.control.sendHeader(value).catch((reason: unknown) => {
      if (
        this.phase === "hello" &&
        (reason instanceof NodeTunnelError ||
          wasmCause("stream read error", reason)) &&
        this.control.readAhead?.end === reason
      )
        return;
      this.transportClosed(wasmStreamCause(reason), {
        control: "Control write failed",
      });
    });
    return reply;
  }

  async handshake(
    ticket: string,
    client: NodeTunnelClientInfo,
    expectedNodeId: string,
    expectedEndpointId: string,
    signal: AbortSignal,
  ): Promise<void> {
    // Closing the link can also reject open(). Keep the first failure.
    const opening = this.link.open();
    const cancelled = new Promise<never>((_, reject) => {
      this.abortOpen = (error) => {
        reject(error);
        void opening.then(
          (control) => {
            control.abort(new Error("Handshake stopped"));
          },
          () => {
            // The race already observes a failed open.
          },
        );
      };
    });
    try {
      this.control = await Promise.race([opening, cancelled]);
    } catch (error) {
      if (signal.aborted && error === signal.reason) throw error;
      throw controlOpenError(error);
    } finally {
      this.abortOpen = undefined;
    }
    this.throwIfClosed();
    signal.throwIfAborted();
    this.phase = "hello";
    void this.receiveControl().catch((reason: unknown) => {
      this.onControlEnd(reason);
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

  private prepareStreamOpen(
    target: string,
    options: NodeActivityLabels & {
      readonly authorization?: { ticket: string } | { desktop: string };
    },
  ): Record<string, unknown> {
    if (this.draining)
      throw new NodeTunnelError("going_away", "Tunnel session is draining");
    this.throwIfClosed();
    const limit = Math.min(MAX_STREAMS, this.welcome.limits.maxStreams);
    if (this.link.streamCount + this.directStreams > limit)
      throw new NodeTunnelError(
        "too_many_streams",
        `At most ${limit} streams can be open`,
      );
    const route = streamRoute(this.welcome, target);
    return {
      ...route,
      ...(options.authorization
        ? { authorization: options.authorization }
        : {}),
      ...definedLabels(options),
    };
  }

  async openStream(
    target: string,
    options: NodeActivityLabels & {
      readonly signal?: AbortSignal;
      readonly authorization?: { ticket: string } | { desktop: string };
      readonly pipelined?: boolean;
    } = {},
  ): Promise<NodeTunnelStream> {
    options.signal?.throwIfAborted();
    const openHeader = this.prepareStreamOpen(target, options);
    const channel = await this.link.open(target);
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
      await channel.sendHeader(openHeader);
      const opened = channel.readHeader().then((reply) => {
        if (reply.type === "error") throw controlError(reply);
        if (reply.type !== "opened") {
          throw new NodeTunnelError("protocol_error", "Expected opened");
        }
      });
      if (!options.pipelined) await opened;
      return channel.body(opened);
    } catch (error) {
      cleanup();
      channel.abort(new Error("Open failed"));
      throw error;
    }
  }

  reserveDirectStream(
    target: string,
    options: NodeActivityLabels & {
      readonly authorization?: { ticket: string } | { desktop: string };
    } = {},
  ): DirectStreamReservation {
    const openHeader = this.prepareStreamOpen(target, options);
    const endpoint = this.link.localStream;
    if (!endpoint) {
      throw new NodeTunnelError(
        "unsupported",
        "Tunnel transport does not support direct local streams",
      );
    }
    this.directStreams += 1;
    let released = false;
    return {
      socketPath: endpoint.path,
      openHeader,
      cancel(id) {
        endpoint.cancel(id);
      },
      release: () => {
        if (released) return;
        released = true;
        this.directStreams -= 1;
      },
    };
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

  close(
    reason = "closed by client",
    mode?: "normal" | "abort",
    error?: Error,
  ): void {
    if (this.shutdown) return;
    this.shutdown = { reason, error };
    this.abortOpen?.(error ?? new NodeTunnelError("internal", reason));
    this.abortOpen = undefined;
    const pending = this.pending;
    this.pending = undefined;
    pending?.reject(error ?? new NodeTunnelError("internal", reason));
    // The owner can close during reauth. A pending reply alone does not
    // mean the session failed and interrupted the other streams.
    this.link.close(reason, mode);
    // A FIN only releases the receive half. No caller owns a failed hello.
    if (this.phase === "hello") this.control.abort(error ?? new Error(reason));
  }

  private nextControl(): Promise<Record<string, unknown>> {
    return new Promise<Record<string, unknown>>((resolve, reject) => {
      const timer = setTimeout(() => {
        reject(new NodeTunnelError("timeout", "Node did not answer in time"));
        this.close("Control timed out", "abort");
      }, HANDSHAKE_TIMEOUT_MS);
      this.pending = {
        resolve: (value) => {
          clearTimeout(timer);
          resolve(value);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      };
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
    readonly relayRegions?: Readonly<Record<string, string>>;
    readonly signal: AbortSignal;
  },
): Promise<NodeTunnelSession> {
  const session = new TunnelSessionImpl(
    link,
    new Map(Object.entries(options.relayRegions ?? {})),
  );
  const onAbort = () => {
    session.close("aborted", "abort", options.signal.reason);
  };
  options.signal.addEventListener("abort", onAbort, { once: true });
  try {
    options.signal.throwIfAborted();
    await session.handshake(
      options.ticket,
      options.client,
      options.expectedNodeId,
      options.expectedEndpointId,
      options.signal,
    );
    return session.handoff(options.signal);
  } catch (error) {
    session.close("handshake failed", "abort");
    throw error;
  } finally {
    options.signal.removeEventListener("abort", onAbort);
  }
}

import { uuid } from "zod";
import { recordComputer } from "./run-computers";
import { decodeSandboxTokenPayload } from "../api/config";
import {
  dialGuestIrohV3,
  dialProcessIrohV3,
  type IrohV3Dial,
} from "@okouai/core/node-tunnel/v3/local";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import type {
  NodeTunnelService,
  NodeTunnelV3ConnectResponse,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  claimSandboxTarget,
  connectThreadNode,
  connectNodeTunnelV3,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

// Renew one minute before expiry. A failed renewal leaves open streams intact.
const RENEW_BEFORE_EXPIRY_MS = 60_000;
const MIN_RENEW_DELAY_MS = 1_000;
const CLIENT = { kind: "cli", version: __CLI_VERSION__ } as const;

export interface CliTunnel {
  readonly session: NodeTunnelSession;
  /** Stop issuing new credentials while the daemon drains admitted work. */
  stopRenewal?(): void;
  beforeOpen?(): Promise<void>;
  /** The calling run's chat thread, for the Desktop activity log. */
  readonly managed?: boolean;
  readonly thread: {
    readonly threadId?: string;
    readonly threadTitle?: string;
  };
  close(reason: string): void;
}

export async function openThreadTunnel(
  threadId: string,
  target: string,
  dialV3?: IrohV3Dial,
): Promise<CliTunnel> {
  const source = uuid().safeParse(decodeSandboxTokenPayload()?.runId);
  if (!source.success)
    throw new Error("Use --thread-id from a running Sandbox.");
  const issue = () => {
    return connectThreadNode(threadId, target);
  };
  const issued = await issue();
  const session = await (dialV3 ?? dialGuestIrohV3(source.data))({
    target: issued.target,
    ticket: issued.ticket,
    expectedNodeId: threadId,
    client: CLIENT,
    signal: AbortSignal.timeout(15_000),
  });
  if (
    session.welcome.kind !== "sandbox" ||
    session.welcome.services.length !== 1 ||
    session.welcome.services[0] !== target
  ) {
    session.close("Unexpected Thread service");
    throw new Error("Unexpected Thread service");
  }

  // A long-lived pipe requests another ticket only when opening a new stream.
  let pending: Promise<void> | undefined;
  async function renew() {
    const next = await issue();
    if (
      next.target.runId !== issued.target.runId ||
      next.target.endpointId !== issued.target.endpointId
    ) {
      throw new Error("Thread node changed. Reopen the pipe.");
    }
    await session.reauth(next.ticket);
  }
  return {
    session,
    thread: {},
    async beforeOpen() {
      if (session.welcome.ticketExp * 1000 <= Date.now() + 1000) {
        pending ??= renew().finally(() => {
          pending = undefined;
        });
        await pending;
      }
    },
    close(reason) {
      session.close(reason);
    },
  };
}

// A Sandbox offer is already waiting. Never wake a device or retry a consumed grant.
export async function openSandboxTunnel(
  runId: string,
  target: number | "svc:agent",
  options?: { readonly dialV3?: IrohV3Dial },
): Promise<CliTunnel> {
  const source = uuid().safeParse(decodeSandboxTokenPayload()?.runId);
  if (!source.success) throw new Error("Use --run-id from a running Sandbox.");
  const { authorization, v3 } = await claimSandboxTarget(runId, target);
  const session = await (options?.dialV3 ?? dialGuestIrohV3(source.data))({
    target: v3.target,
    ticket: authorization.ticket,
    expectedNodeId: authorization.nodeId,
    client: CLIENT,
    signal: AbortSignal.timeout(15_000),
  });
  return {
    session,
    thread: {},
    close(reason) {
      session.close(reason);
    },
  };
}

export async function openCliTunnel(options: {
  readonly service: "control" | "network";
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
  readonly log?: (message: string) => void;
  /** Custom native Tunnel v3 dialer (defaults to Guest socket or `okou-node iroh mux`). */
  readonly dialV3?: IrohV3Dial;
}): Promise<CliTunnel> {
  const started = Date.now();
  const body = {
    connectionId: options.connectionId,
    services: options.services,
  };
  const runId = uuid().safeParse(decodeSandboxTokenPayload()?.runId).data;

  const issue = async (renewEndpoint?: string) => {
    const grant = await connectNodeTunnelV3(
      body,
      options.service,
      renewEndpoint,
    );
    if (grant.service !== options.service) {
      throw new Error("Service session negotiation failed");
    }
    return grant;
  };
  const issued = await issue();
  const dialV3 =
    options.dialV3 ?? (runId ? dialGuestIrohV3(runId) : dialProcessIrohV3());
  const session = await dialV3({
    target: issued.target,
    ticket: issued.ticket,
    expectedNodeId: issued.target.nodeId,
    client: CLIENT,
    signal: new AbortController().signal,
  });
  if (
    session.welcome.services.length !== 1 ||
    session.welcome.services[0] !== "svc:" + options.service
  ) {
    session.close("Service negotiation failed");
    throw new Error("Unexpected tunnel service");
  }
  options.log?.(
    "service=" +
      options.service +
      " service_version=1 transport=iroh-v3 reason=cli setup_ms=" +
      (Date.now() - started),
  );
  if (runId && session.welcome.kind !== "sandbox") {
    await recordComputer(runId, options.connectionId);
  }
  return manageTunnel(
    session,
    issued,
    () => {
      return issue(session.welcome.endpointId);
    },
    options.log,
  );
}

function manageTunnel(
  opened: NodeTunnelSession,
  issued: NodeTunnelV3ConnectResponse,
  renew: () => Promise<NodeTunnelV3ConnectResponse>,
  log?: (message: string) => void,
): CliTunnel {
  let renewal: ReturnType<typeof setTimeout> | null = null;
  let renewing = true;
  function scheduleFromExpiry() {
    if (!renewing) return;
    const delayMs = Math.max(
      MIN_RENEW_DELAY_MS,
      opened.welcome.ticketExp * 1000 - Date.now() - RENEW_BEFORE_EXPIRY_MS,
    );
    renewal = setTimeout(renewTicket, delayMs);
    renewal.unref();
  }
  function renewTicket() {
    void renew()
      .then(async (next) => {
        if (!renewing) return;
        const previousExpiry = opened.welcome.ticketExp;
        await opened.reauth(next.ticket);
        // A temporary grant caps the ticket. Only an extension needs another renewal.
        if (opened.welcome.ticketExp > previousExpiry) scheduleFromExpiry();
      })
      .catch((error: unknown) => {
        if (!renewing) return;
        log?.(
          `could not renew the node tunnel ticket: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
  }
  scheduleFromExpiry();
  const stopRenewal = () => {
    renewing = false;
    if (renewal) clearTimeout(renewal);
  };
  opened.closed.then(stopRenewal, stopRenewal);

  return {
    session: opened,
    stopRenewal,
    managed: issued.managed,
    thread: issued.managed
      ? {}
      : {
          ...(issued.threadId === undefined
            ? {}
            : { threadId: issued.threadId }),
          ...(issued.threadTitle === undefined
            ? {}
            : { threadTitle: issued.threadTitle }),
        },
    close: (reason) => {
      stopRenewal();
      opened.close(reason);
    },
  };
}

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
  connectNodeTunnelV3,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

// Renew one minute before expiry. A failed renewal leaves open streams intact.
const RENEW_BEFORE_EXPIRY_MS = 60_000;
const MIN_RENEW_DELAY_MS = 1_000;
const CLIENT = { kind: "cli", version: __CLI_VERSION__ } as const;

export interface CliTunnel {
  readonly session: NodeTunnelSession;
  /** Ticket for service request headers; renewed while the tunnel is open. */
  ticket(): string;
  /** Stop issuing new credentials while the daemon drains admitted work. */
  stopRenewal?(): void;
  /** The calling run's chat thread, for the Desktop activity log. */
  readonly managed?: boolean;
  readonly thread: {
    readonly threadId?: string;
    readonly threadTitle?: string;
  };
  close(reason: string): void;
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
    ticket: () => {
      return authorization.ticket;
    },
    thread: {},
    close(reason) {
      session.close(reason);
    },
  };
}

async function openCliTunnelV3(options: {
  readonly service?: "control" | "network";
  readonly connectionId: string;
  readonly body: {
    readonly connectionId: string;
    readonly services: NodeTunnelService[];
  };
  readonly issuedV3: NodeTunnelV3ConnectResponse;
  readonly runId: string | undefined;
  readonly started: number;
  readonly log?: (message: string) => void;
  readonly dialV3?: IrohV3Dial;
}): Promise<CliTunnel> {
  const { issuedV3, runId, started, body } = options;
  if (issuedV3.service !== options.service) {
    throw new Error("Service session negotiation failed");
  }
  const dialV3 =
    options.dialV3 ?? (runId ? dialGuestIrohV3(runId) : dialProcessIrohV3());
  const session = await dialV3({
    target: issuedV3.target,
    ticket: issuedV3.ticket,
    expectedNodeId: issuedV3.target.nodeId,
    client: CLIENT,
    signal: new AbortController().signal,
  });
  if (
    options.service &&
    (session.welcome.services.length !== 1 ||
      session.welcome.services[0] !== "svc:" + options.service)
  ) {
    session.close("Service negotiation failed");
    throw new Error("Unexpected tunnel service");
  }
  if (options.service) {
    options.log?.(
      "service=" +
        options.service +
        " service_version=1 transport=iroh-v3 reason=cli setup_ms=" +
        (Date.now() - started),
    );
  }
  if (runId && session.welcome.kind !== "sandbox") {
    await recordComputer(runId, options.connectionId);
  }
  const renewV3 = async () => {
    const next = await connectNodeTunnelV3(body, options.service);
    if (next.service !== options.service) {
      throw new Error("Service session negotiation failed");
    }
    return next;
  };
  return manageTunnel(session, issuedV3, renewV3, options.log);
}

export async function openCliTunnel(options: {
  readonly service?: "control" | "network";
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

  const issuedV3 = await connectNodeTunnelV3(body, options.service);
  return openCliTunnelV3({
    service: options.service,
    connectionId: options.connectionId,
    body,
    issuedV3,
    runId,
    started,
    log: options.log,
    dialV3: options.dialV3,
  });
}
function manageTunnel(
  opened: NodeTunnelSession,
  issued: NodeTunnelV3ConnectResponse,
  renew: () => Promise<NodeTunnelV3ConnectResponse>,
  log?: (message: string) => void,
): CliTunnel {
  let ticket = issued.ticket;
  let renewal: ReturnType<typeof setTimeout> | null = null;
  let renewing = true;
  function scheduleFromExpiry(ticketExp: number) {
    if (!renewing) return;
    const delayMs = Math.max(
      MIN_RENEW_DELAY_MS,
      ticketExp * 1000 - Date.now() - RENEW_BEFORE_EXPIRY_MS,
    );
    renewal = setTimeout(renewTicket, delayMs);
    renewal.unref();
  }
  function renewTicket() {
    void renew()
      .then(async (next) => {
        if (!renewing) return;
        await opened.reauth(next.ticket);
        if (!renewing) return;
        ticket = next.ticket;
        scheduleFromExpiry(next.ticketExp);
      })
      .catch((error: unknown) => {
        if (!renewing) return;
        log?.(
          `could not renew the node tunnel ticket: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
  }
  scheduleFromExpiry(issued.ticketExp);
  const stopRenewal = () => {
    renewing = false;
    if (renewal) clearTimeout(renewal);
  };
  opened.closed.then(stopRenewal, stopRenewal);

  return {
    session: opened,
    stopRenewal,
    ticket: () => {
      return ticket;
    },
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

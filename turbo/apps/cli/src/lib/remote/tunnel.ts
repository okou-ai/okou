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
  connectThreadNode,
  connectNodeTunnelV3,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

// Ordinary terminals retain admitted streams on a transient renewal failure.
// Chrome releases its debugger when the Control grant cannot be reconfirmed.
const RENEW_BEFORE_EXPIRY_MS = 60_000;
// A Thread ticket itself lasts at most one minute.
const THREAD_RENEW_BEFORE_EXPIRY_MS = 10_000;
const MIN_RENEW_DELAY_MS = 1_000;
const CLIENT = { kind: "cli", version: __CLI_VERSION__ } as const;

export interface CliTunnel {
  readonly session: NodeTunnelSession;
  /** Keep the current ticket until expiry without requesting another one. */
  stopRenewal(): void;
  beforeOpen?(): Promise<void>;
  /** The calling run's chat thread, for the Desktop activity log. */
  readonly managed?: boolean;
  readonly thread: {
    readonly threadId?: string;
    readonly threadTitle?: string;
  };
  close(reason: string): void;
}

type Grant = Pick<
  NodeTunnelV3ConnectResponse,
  "managed" | "threadId" | "threadTitle"
> & {
  readonly target: NodeTunnelV3ConnectResponse["target"] & {
    readonly runId?: string;
  };
  readonly ticket: string;
};

async function dialService(dial: IrohV3Dial, grant: Grant, service: string) {
  const sandbox = grant.target.runId !== undefined;
  const session = await dial({
    target: grant.target,
    ticket: grant.ticket,
    expectedNodeId: grant.target.nodeId,
    client: CLIENT,
    signal: sandbox
      ? AbortSignal.timeout(15_000)
      : new AbortController().signal,
  });
  const { kind, services } = session.welcome;
  if (
    (kind === "sandbox") !== sandbox ||
    services.length !== 1 ||
    services[0] !== service
  ) {
    session.close("Service negotiation failed");
    throw new Error("Unexpected tunnel service");
  }
  return session;
}

async function renewSession(
  session: NodeTunnelSession,
  original: Grant,
  next: Grant,
) {
  if (
    next.target.nodeId !== original.target.nodeId ||
    next.target.runId !== original.target.runId ||
    next.target.endpointId !== original.target.endpointId
  ) {
    throw new Error(
      original.target.runId
        ? "Thread node changed. Reopen the pipe."
        : "Device changed. Reopen the tunnel.",
    );
  }
  await session.reauth(next.ticket);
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
  const session = await dialService(
    dialV3 ?? dialGuestIrohV3(source.data),
    issued,
    target === "svc:fs" || target === "svc:exec" ? "svc:control" : target,
  );

  return manageTunnel(session, false, issued, issue);
}

export async function openCliTunnel(options: {
  readonly service: "control" | "network";
  readonly deviceId: string;
  readonly services: NodeTunnelService[];
  readonly log?: (message: string) => void;
  /** Custom native Tunnel v3 dialer (defaults to Guest socket or `okou-node iroh mux`). */
  readonly dialV3?: IrohV3Dial;
}): Promise<CliTunnel> {
  const started = Date.now();
  const body = {
    deviceId: options.deviceId,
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
  const session = await dialService(dialV3, issued, "svc:" + options.service);
  options.log?.(
    "service=" +
      options.service +
      " service_version=1 transport=iroh-v3 reason=cli setup_ms=" +
      (Date.now() - started),
  );
  if (runId) {
    await recordComputer(runId, options.deviceId);
  }
  return manageTunnel(
    session,
    options.services.includes("svc:chrome"),
    issued,
    () => {
      return issue(session.welcome.endpointId);
    },
    options.log,
  );
}

function manageTunnel(
  opened: NodeTunnelSession,
  closeOnRenewalFailure: boolean,
  issued: Grant,
  renew: () => Promise<Grant>,
  log?: (message: string) => void,
): CliTunnel {
  const lead = issued.target.runId
    ? THREAD_RENEW_BEFORE_EXPIRY_MS
    : RENEW_BEFORE_EXPIRY_MS;
  let renewal: ReturnType<typeof setTimeout> | undefined;
  let pending: Promise<void> | undefined;
  let renewing = true;
  function scheduleFromExpiry() {
    if (!renewing) return;
    const delayMs = Math.max(
      MIN_RENEW_DELAY_MS,
      opened.welcome.ticketExp * 1000 - Date.now() - lead,
    );
    renewal = setTimeout(() => {
      void renewTicket().catch((error: unknown) => {
        if (!renewing) return;
        if (closeOnRenewalFailure) opened.close("Chrome authorization ended");
        log?.(
          `could not renew the node tunnel ticket: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
    }, delayMs);
    renewal.unref();
  }
  function renewTicket() {
    // The timer and concurrent TCP opens must share one control exchange.
    if (pending) return pending;
    clearTimeout(renewal);
    pending = renew()
      .then(async (next) => {
        if (!renewing) throw new Error("Tunnel is draining");
        const previousExpiry = opened.welcome.ticketExp;
        await renewSession(opened, issued, next);
        // A temporary grant caps the ticket. Only an extension needs another renewal.
        if (opened.welcome.ticketExp > previousExpiry) scheduleFromExpiry();
      })
      .finally(() => {
        pending = undefined;
      });
    return pending;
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
    async beforeOpen() {
      if (!renewing) throw new Error("Tunnel is draining");
      if (opened.welcome.ticketExp * 1000 <= Date.now() + MIN_RENEW_DELAY_MS) {
        await renewTicket();
      }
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

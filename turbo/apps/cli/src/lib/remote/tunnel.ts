import {
  openLoopbackTunnel,
  openRelayTunnel,
  openWokenRelayTunnel,
} from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import type {
  NodeTunnelService,
  NodeTunnelTicket,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  connectSandbox,
  renewSandbox,
  createNodeTunnelPipe,
  createNodeTunnelTicket,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

const LOOPBACK_TIMEOUT_MS = 150;
// Each relay attempt asks for a fresh pipe, which wakes the node again, and
// waits one window for it to pair (`openWokenRelayTunnel`). Wakes go out at
// 0/5/15/35 s, close to the legacy pipe's re-wakes at 3/8/18/35 s, and the
// open gives up after 90 s, the legacy pipe's pairing timeout.
const RELAY_WINDOWS_MS: readonly number[] = [5_000, 10_000, 20_000, 55_000];
// Tickets live at most five minutes. Renew one a minute before it expires,
// and retry a failed renewal after a pause while the old ticket still holds.
const RENEW_BEFORE_EXPIRY_MS = 60_000;
const MIN_RENEW_DELAY_MS = 1_000;
const RENEW_RETRY_MS = 15_000;
const CLIENT = { kind: "cli", version: __CLI_VERSION__ } as const;

export interface CliTunnel {
  readonly session: NodeTunnelSession;
  /** Ticket for service request headers; renewed while the tunnel is open. */
  ticket(): string;
  /** The calling run's chat thread, for the Desktop activity log. */
  readonly thread: {
    readonly threadId?: string;
    readonly threadTitle?: string;
  };
  close(reason: string): void;
}

/**
 * Opens a node tunnel to a Desktop/Gateway connection: the local node first
 * when the device reports a loopback port, otherwise through the relay.
 */
export async function openCliTunnel(
  options:
    | {
        readonly connectionId: string;
        readonly services: NodeTunnelService[];
        readonly log?: (message: string) => void;
        /** Window of each relay attempt; `RELAY_WINDOWS_MS` unless given. */
        readonly relayWindowsMs?: readonly number[];
      }
    | {
        readonly sandbox: { readonly runId: string; readonly target: string };
        readonly log: (message: string) => void;
      },
): Promise<CliTunnel> {
  if ("sandbox" in options)
    return openSandboxTunnel(
      options.sandbox.runId,
      options.sandbox.target,
      options.log,
    );
  const issued = await createNodeTunnelTicket({
    connectionId: options.connectionId,
    services: options.services,
  });
  const ticket = issued.ticket;
  const base = {
    expectedNodeId: issued.nodeId,
    client: CLIENT,
  };

  let session: NodeTunnelSession | null = null;
  if (issued.localPort !== null) {
    try {
      session = await openLoopbackTunnel({
        ...base,
        port: issued.localPort,
        ticket,
        signal: AbortSignal.timeout(5000),
        connectTimeoutMs: LOOPBACK_TIMEOUT_MS,
      });
    } catch {
      // Not on the same machine, or another process owns the port.
      session = null;
    }
  }
  session ??= await openWokenRelayTunnel({
    ...base,
    ticket,
    requestPipe: () => {
      return createNodeTunnelPipe({ connectionId: options.connectionId });
    },
    windowsMs: options.relayWindowsMs ?? RELAY_WINDOWS_MS,
    // The CLI command owns no cancellation; its process exit ends the open.
    signal: new AbortController().signal,
    onRewake: (attempt, total) => {
      options.log?.(
        `the node has not connected to the relay; waking it again (attempt ${attempt} of ${total})`,
      );
    },
  });

  return manageTunnel(
    session,
    issued,
    () => {
      return createNodeTunnelTicket({
        connectionId: options.connectionId,
        services: options.services,
      });
    },
    options.log,
  );
}

async function openSandboxTunnel(
  runId: string,
  target: string,
  log: (message: string) => void,
): Promise<CliTunnel> {
  const { grant, authorization, instanceId } = await connectSandbox(
    runId,
    target,
  );
  const session = await openRelayTunnel({
    grant,
    ticket: authorization.ticket,
    expectedNodeId: authorization.nodeId,
    client: CLIENT,
    signal: AbortSignal.timeout(15000),
  });
  return manageTunnel(
    session,
    authorization,
    () => {
      return renewSandbox(runId, instanceId, target);
    },
    log,
  );
}

function manageTunnel(
  opened: NodeTunnelSession,
  issued: NodeTunnelTicket,
  renew: () => Promise<NodeTunnelTicket>,
  log?: (message: string) => void,
): CliTunnel {
  let ticket = issued.ticket;
  let renewal: ReturnType<typeof setTimeout> | null = null;
  let renewing = true;
  const scheduleRenewal = (delayMs: number) => {
    if (!renewing) return;
    renewal = setTimeout(renewTicket, delayMs);
    renewal.unref();
  };
  const scheduleFromExpiry = (ticketExp: number) => {
    scheduleRenewal(
      Math.max(
        MIN_RENEW_DELAY_MS,
        ticketExp * 1000 - Date.now() - RENEW_BEFORE_EXPIRY_MS,
      ),
    );
  };
  function renewTicket() {
    void renew()
      .then(async (next) => {
        await opened.reauth(next.ticket);
        ticket = next.ticket;
        scheduleFromExpiry(next.ticketExp);
      })
      .catch((error: unknown) => {
        log?.(
          `could not renew the node tunnel ticket: ${error instanceof Error ? error.message : String(error)}`,
        );
        scheduleRenewal(RENEW_RETRY_MS);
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
    ticket: () => {
      return ticket;
    },
    thread: {
      ...(issued.threadId === undefined ? {} : { threadId: issued.threadId }),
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

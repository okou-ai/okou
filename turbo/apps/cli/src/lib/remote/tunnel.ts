import {
  openLoopbackTunnel,
  openRelayTunnel,
} from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import type { NodeTunnelService } from "@okouai/api-contracts/contracts/node-tunnel";
import {
  createNodeTunnelPipe,
  createNodeTunnelTicket,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

const LOOPBACK_TIMEOUT_MS = 150;
// Tickets live five minutes; renew well before they expire.
const REAUTH_INTERVAL_MS = 3 * 60_000;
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
 * Returns null for nodes that predate the tunnel (callers use the legacy
 * pipe path).
 */
export async function openCliTunnel(options: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
  readonly log?: (message: string) => void;
}): Promise<CliTunnel | null> {
  const issued = await createNodeTunnelTicket({
    connectionId: options.connectionId,
    services: options.services,
  });
  if (!issued) return null;
  let ticket = issued.ticket;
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
  if (!session) {
    const grant = await createNodeTunnelPipe({
      connectionId: options.connectionId,
    });
    session = await openRelayTunnel({
      ...base,
      grant,
      ticket,
      signal: AbortSignal.timeout(95_000),
      relay: { log: options.log },
    });
  }

  const opened = session;
  const renew = setInterval(() => {
    void createNodeTunnelTicket({
      connectionId: options.connectionId,
      services: options.services,
    })
      .then(async (next) => {
        if (!next) return;
        await opened.reauth(next.ticket);
        ticket = next.ticket;
      })
      .catch((error: unknown) => {
        options.log?.(
          `could not renew the device tunnel ticket: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
  }, REAUTH_INTERVAL_MS);
  renew.unref();
  const stopRenewal = () => {
    clearInterval(renew);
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

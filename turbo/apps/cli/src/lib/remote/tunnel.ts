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
// A wake can miss the node: Desktop drops wakes while its node restarts, and
// no route repeats the wake for a pipe that already exists. Each relay attempt
// therefore asks for a fresh pipe, which wakes the node again, and waits one
// window for it to pair. Wakes go out at 0/5/15/35 s, close to the legacy
// pipe's re-wakes at 3/8/18/35 s, and the open gives up after 90 s, the
// legacy pipe's pairing timeout.
const RELAY_WINDOWS_MS: readonly number[] = [5_000, 10_000, 20_000, 55_000];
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
 * Opens the relay session, waking the node again with a fresh pipe whenever
 * it does not pair and answer within a window. Any other failure (the API,
 * the relay, or the node's handshake) would repeat, so it ends the open.
 */
async function openRelaySession(options: {
  readonly connectionId: string;
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly windowsMs: readonly number[];
  readonly log?: (message: string) => void;
}): Promise<NodeTunnelSession> {
  for (const [attempt, windowMs] of options.windowsMs.entries()) {
    if (attempt > 0) {
      options.log?.(
        `the node has not connected to the relay; waking it again (attempt ${attempt + 1} of ${options.windowsMs.length})`,
      );
    }
    const grant = await createNodeTunnelPipe({
      connectionId: options.connectionId,
    });
    const elapsed = new AbortController();
    const timer = setTimeout(() => {
      elapsed.abort();
    }, windowMs);
    try {
      return await openRelayTunnel({
        expectedNodeId: options.expectedNodeId,
        client: CLIENT,
        grant,
        ticket: options.ticket,
        signal: elapsed.signal,
        relay: { log: options.log },
      });
    } catch (error) {
      // The abort closed this attempt's link; only then is another wake due.
      if (!elapsed.signal.aborted) throw error;
    } finally {
      clearTimeout(timer);
    }
  }
  const totalMs = options.windowsMs.reduce((sum, windowMs) => {
    return sum + windowMs;
  }, 0);
  throw new Error(
    `The node did not connect to the relay within ${Math.round(totalMs / 1000)} s`,
  );
}

/**
 * Opens a node tunnel to a Desktop/Gateway connection: the local node first
 * when the device reports a loopback port, otherwise through the relay.
 * Returns null when the node or the API predates the tunnel (callers use the
 * legacy pipe path).
 */
export async function openCliTunnel(options: {
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
  readonly log?: (message: string) => void;
  /** Window of each relay attempt; `RELAY_WINDOWS_MS` unless given. */
  readonly relayWindowsMs?: readonly number[];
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
  session ??= await openRelaySession({
    connectionId: options.connectionId,
    ticket,
    expectedNodeId: issued.nodeId,
    windowsMs: options.relayWindowsMs ?? RELAY_WINDOWS_MS,
    log: options.log,
  });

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

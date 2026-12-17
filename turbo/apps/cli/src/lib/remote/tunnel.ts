import { uuid } from "zod";
import { recordComputer } from "./run-computers";
import { decodeSandboxTokenPayload } from "../api/config";
import {
  dialGuestIrohV3,
  dialGuestRelay,
  dialProcessIrohV3,
  type IrohV3Dial,
} from "@okouai/core/node-tunnel/guest-relay";
import { generateEphemeralIrohIdentity } from "@okouai/core/node-tunnel/v3/crypto";
import { openWokenRelayTunnel } from "@okouai/core/node-tunnel/index";
import type { NodeTunnelSession } from "@okouai/core/node-tunnel/session";
import type {
  NodeTunnelService,
  NodeTunnelTicket,
  NodeTunnelV3ConnectResponse,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  claimSandboxTarget,
  connectNodeTunnelV3,
  createNodeTunnelPipe,
  createNodeTunnelTicket,
  tryConnectNodeTunnelV3,
} from "../api/domains/node-tunnel";

declare const __CLI_VERSION__: string;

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
  readonly managed?: boolean;
  readonly thread: {
    readonly threadId?: string;
    readonly threadTitle?: string;
  };
  close(reason: string): void;
}

function v3TicketMetadata(
  response: NodeTunnelV3ConnectResponse,
): NodeTunnelTicket {
  return {
    ticket: response.ticket,
    ticketExp: response.ticketExp,
    nodeId: response.target.nodeId,
    localPort: null,
    managed: response.managed,
    service: response.service,
    threadId: response.threadId,
    threadTitle: response.threadTitle,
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
  const { authorization, grant, v3 } = await claimSandboxTarget(runId, target);
  // Fail closed when the target Sandbox advertises Tunnel v3: never fall back to V2.
  const session = v3
    ? await (options?.dialV3 ?? dialGuestIrohV3(source.data))({
        target: v3.target,
        ticket: authorization.ticket,
        expectedNodeId: authorization.nodeId,
        client: CLIENT,
        signal: AbortSignal.timeout(15_000),
      })
    : await dialGuestRelay(source.data)({
        grant,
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
    readonly clientEndpointId?: string;
  };
  readonly issuedV3: NodeTunnelV3ConnectResponse;
  readonly runId: string | undefined;
  readonly identitySeedHex?: string;
  readonly started: number;
  readonly log?: (message: string) => void;
  readonly dialV3?: IrohV3Dial;
}): Promise<CliTunnel> {
  const { issuedV3, runId, identitySeedHex, started, body } = options;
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
    ...(identitySeedHex ? { identitySeedHex } : {}),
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
    return v3TicketMetadata(next);
  };
  return manageTunnel(
    session,
    v3TicketMetadata(issuedV3),
    renewV3,
    options.log,
  );
}

export async function openCliTunnel(options: {
  readonly service?: "control" | "network";
  readonly connectionId: string;
  readonly services: NodeTunnelService[];
  readonly log?: (message: string) => void;
  /** Window of each relay attempt; `RELAY_WINDOWS_MS` unless given. */
  readonly relayWindowsMs?: readonly number[];
  /** Custom native Tunnel v3 dialer (defaults to Guest socket or `okou-node iroh mux`). */
  readonly dialV3?: IrohV3Dial;
}): Promise<CliTunnel> {
  const started = Date.now();
  const body = {
    connectionId: options.connectionId,
    services: options.services,
  };
  const runId = uuid().safeParse(decodeSandboxTokenPayload()?.runId).data;
  const clientIdentity = runId ? null : await generateEphemeralIrohIdentity();
  const v3Body = {
    ...body,
    ...(clientIdentity ? { clientEndpointId: clientIdentity.endpointId } : {}),
  };

  // Probe Tunnel v3 first. Only explicit `409 HOST_UNSUPPORTED` selects legacy V2;
  // any other V3 error or native QUIC dial failure fails closed with zero V2 fallback.
  const probed = await tryConnectNodeTunnelV3(v3Body, options.service);
  if (probed.supported) {
    return openCliTunnelV3({
      service: options.service,
      connectionId: options.connectionId,
      body: v3Body,
      issuedV3: probed.response,
      runId,
      identitySeedHex: clientIdentity?.seedHex,
      started,
      log: options.log,
      dialV3: options.dialV3,
    });
  }

  async function authorize() {
    const issued = await createNodeTunnelTicket(body, options.service);
    if (issued.service !== options.service)
      throw new Error("Service session negotiation failed");
    return issued;
  }
  const issued = await authorize();
  const ticket = issued.ticket;
  const base = {
    expectedNodeId: issued.nodeId,
    client: CLIENT,
  };

  const session = await openWokenRelayTunnel({
    ...base,
    ticket,
    ...(runId ? { dial: dialGuestRelay(runId) } : {}),
    requestPipe: () => {
      return createNodeTunnelPipe(
        {
          connectionId: options.connectionId,
          ...(issued.managed || options.service
            ? { services: options.services }
            : {}),
        },
        options.service,
      );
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

  if (
    options.service &&
    (session.welcome.services.length !== 1 ||
      session.welcome.services[0] !== "svc:" + options.service)
  ) {
    session.close("Service negotiation failed");
    throw new Error("Unexpected tunnel service");
  }
  if (options.service)
    options.log?.(
      "service=" +
        options.service +
        " service_version=1 transport=relay reason=cli setup_ms=" +
        (Date.now() - started),
    );
  if (runId && session.welcome.kind !== "sandbox") {
    await recordComputer(runId, options.connectionId);
  }
  return manageTunnel(session, issued, authorize, options.log);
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

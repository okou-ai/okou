import type {
  DesktopShellPipeGrant,
  DesktopShellPipeMode,
} from "@okouai/api-contracts/contracts/desktop-shell";
import { wakeDesktopPipeDirect } from "../../lib/api/domains/computer-use";
import {
  buildSignedPipeUrl,
  connectDirectPipe,
  resolveGrantRelayUrl,
} from "../../lib/pipe/client";
import type { PipeConnection } from "../../lib/pipe/connection";

/**
 * Connects a CLI pipe from an API-issued grant using stateless Ably direct wake.
 */
export async function connectGrantPipe(options: {
  readonly connectionId?: string;
  readonly grant: DesktopShellPipeGrant;
  readonly mode: DesktopShellPipeMode;
  readonly log?: (message: string) => void;
}): Promise<PipeConnection> {
  const relayUrl = resolveGrantRelayUrl(options.grant);
  const clientUrl = buildSignedPipeUrl(options.grant, "client", relayUrl);

  return connectDirectPipe(
    clientUrl,
    () => {
      return wakeDesktopPipeDirect({
        ...(options.connectionId ? { hostId: options.connectionId } : {}),
        pipeId: options.grant.pipeId,
        port: options.grant.port,
        exp: options.grant.exp,
        clientSig: options.grant.clientSig,
        mode: options.mode,
      });
    },
    { log: options.log },
  );
}

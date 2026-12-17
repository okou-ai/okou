export interface SandboxIrohTransport {
  readonly endpointId: string;
  readonly relayUrls: readonly string[];
  readonly directAddrs: readonly string[];
}

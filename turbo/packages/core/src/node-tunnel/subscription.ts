type SubscriptionService = "svc:agent:context" | "svc:resources";

export class NodeSubscriptionReadError extends Error {
  constructor(
    readonly diagnostics: {
      service: SubscriptionService;
      phase: "first_chunk" | "streaming";
      owner_closed: boolean;
    },
    cause: unknown,
  ) {
    super("Node subscription read failed", { cause });
    this.name = diagnostics.owner_closed
      ? "AbortError"
      : "NodeSubscriptionReadError";
  }
}

// A stream can reject with a string when its owner closes the connection
// mid-read. Keep parsing outside this boundary so invalid frames stay distinct.
export async function* readNodeSubscription(
  body: ReadableStream<Uint8Array>,
  service: SubscriptionService,
  signal: AbortSignal,
) {
  let phase: "first_chunk" | "streaming" = "first_chunk";
  try {
    for await (const chunk of body) {
      yield chunk;
      phase = "streaming";
    }
  } catch (cause) {
    throw new NodeSubscriptionReadError(
      { service, phase, owner_closed: signal.aborted },
      cause,
    );
  }
}

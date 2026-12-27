import type { Miniflare, V4WorkerOptions } from "miniflare";

export function createTestWorker(
  contents: string,
  options: Pick<
    V4WorkerOptions,
    | "name"
    | "bindings"
    | "hyperdrives"
    | "outboundService"
    | "r2Buckets"
    | "durableObjects"
  >,
): Promise<Miniflare>;

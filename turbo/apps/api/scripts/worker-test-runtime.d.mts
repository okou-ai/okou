import type { Miniflare, V4WorkerOptions } from "miniflare";

export type TestWorkerFactory = (
  options: Pick<
    V4WorkerOptions,
    | "name"
    | "bindings"
    | "hyperdrives"
    | "outboundService"
    | "r2Buckets"
    | "durableObjects"
  >,
) => Miniflare;

export function compileTestWorker(contents: string): Promise<TestWorkerFactory>;

import type { PoolConfig } from "pg";

import { createInstrumentedPgStream } from "./db-instrumentation";
import { env } from "./env";

export function nodeDbPoolOptions(): PoolConfig {
  const max = env("DB_POOL_MAX");
  return {
    allowExitOnIdle: true,
    connectionString: env("DATABASE_URL"),
    min: Math.min(env("DB_POOL_MIN"), max),
    max,
    idleTimeoutMillis: env("DB_POOL_IDLE_TIMEOUT_MS"),
    connectionTimeoutMillis: env("DB_POOL_CONNECT_TIMEOUT_MS"),
    stream: () => {
      return createInstrumentedPgStream();
    },
  };
}

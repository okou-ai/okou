import { describe, expect, it } from "vitest";

import { apiTestEnvironment } from "../../__tests__/test-environment";
import { nodeDbPoolOptions } from "../db-pool-config";
import { mockEnv } from "../env";
import { decodeApiEnv } from "../env-schema";

function testRuntimeEnv(
  overrides: Readonly<Record<string, string | undefined>> = {},
): Readonly<Record<string, string | undefined>> {
  return {
    ...apiTestEnvironment,
    DATABASE_URL: "postgresql://postgres:postgres@localhost:5432/vm0_test",
    ...overrides,
  };
}

interface PoolOverrideCase {
  readonly name: string;
  readonly overrides: {
    readonly DB_POOL_MIN?: number;
    readonly DB_POOL_MAX?: number;
    readonly DB_POOL_CONNECT_TIMEOUT_MS?: number;
  };
  readonly expected: {
    readonly min: number;
    readonly max: number;
    readonly idleTimeoutMillis: number;
    readonly connectionTimeoutMillis?: number;
  };
}

const POOL_OVERRIDE_CASES: readonly PoolOverrideCase[] = [
  {
    name: "clamps default DB_POOL_MIN=4 down when only DB_POOL_MAX is lowered",
    overrides: { DB_POOL_MAX: 2 },
    expected: { min: 2, max: 2, idleTimeoutMillis: 5000 },
  },
  {
    name: "clamps explicit DB_POOL_MIN above DB_POOL_MAX",
    overrides: { DB_POOL_MIN: 12, DB_POOL_MAX: 8 },
    expected: { min: 8, max: 8, idleTimeoutMillis: 5000 },
  },
  {
    name: "supports rollback to DB_POOL_MIN=1 and forwards connect timeout",
    overrides: { DB_POOL_MIN: 1, DB_POOL_CONNECT_TIMEOUT_MS: 3000 },
    expected: {
      min: 1,
      max: 10,
      idleTimeoutMillis: 5000,
      connectionTimeoutMillis: 3000,
    },
  },
  {
    name: "allows DB_POOL_MIN=0 for zero retained idle connections",
    overrides: { DB_POOL_MIN: 0 },
    expected: { min: 0, max: 10, idleTimeoutMillis: 5000 },
  },
];

describe("DB_POOL_MIN env schema and Node pg.Pool configuration", () => {
  it("decodes DB_POOL_MIN defaults, explicit bounds, and low DB_POOL_MAX compatibility", () => {
    expect(decodeApiEnv(testRuntimeEnv()).DB_POOL_MIN).toBe(4);
    expect(decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "" })).DB_POOL_MIN).toBe(
      4,
    );
    expect(decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "0" })).DB_POOL_MIN).toBe(
      0,
    );
    expect(decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "1" })).DB_POOL_MIN).toBe(
      1,
    );
    expect(decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "3" })).DB_POOL_MIN).toBe(
      3,
    );
    // Environments that only override DB_POOL_MAX < 4 must still validate cleanly;
    // nodeDbPoolOptions() clamps min to max at pool construction time.
    const lowMax = decodeApiEnv(testRuntimeEnv({ DB_POOL_MAX: "2" }));
    expect(lowMax.DB_POOL_MIN).toBe(4);
    expect(lowMax.DB_POOL_MAX).toBe(2);
  });

  it("builds default Node pool options with 4 warm connections and 5s idle timeout", () => {
    const options = nodeDbPoolOptions();
    expect(options).toMatchObject({
      allowExitOnIdle: true,
      min: 4,
      max: 10,
      idleTimeoutMillis: 5000,
      connectionTimeoutMillis: undefined,
    });
    expect(typeof options.stream).toBe("function");
  });

  it.each(POOL_OVERRIDE_CASES)("$name", ({ overrides, expected }) => {
    if (overrides.DB_POOL_MIN !== undefined) {
      mockEnv("DB_POOL_MIN", overrides.DB_POOL_MIN);
    }
    if (overrides.DB_POOL_MAX !== undefined) {
      mockEnv("DB_POOL_MAX", overrides.DB_POOL_MAX);
    }
    if (overrides.DB_POOL_CONNECT_TIMEOUT_MS !== undefined) {
      mockEnv(
        "DB_POOL_CONNECT_TIMEOUT_MS",
        overrides.DB_POOL_CONNECT_TIMEOUT_MS,
      );
    }

    expect(nodeDbPoolOptions()).toMatchObject({
      allowExitOnIdle: true,
      ...expected,
    });
  });
});

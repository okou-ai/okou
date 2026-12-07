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

interface PoolMinCase {
  readonly name: string;
  readonly overrides: {
    readonly DB_POOL_MIN?: number;
    readonly DB_POOL_MAX?: number;
  };
  readonly expectedMin: number;
}

const POOL_MIN_CASES: readonly PoolMinCase[] = [
  {
    name: "clamps default DB_POOL_MIN=4 down when only DB_POOL_MAX is lowered",
    overrides: { DB_POOL_MAX: 2 },
    expectedMin: 2,
  },
  {
    name: "clamps explicit DB_POOL_MIN above DB_POOL_MAX",
    overrides: { DB_POOL_MIN: 12, DB_POOL_MAX: 8 },
    expectedMin: 8,
  },
  {
    name: "supports rollback to DB_POOL_MIN=1",
    overrides: { DB_POOL_MIN: 1 },
    expectedMin: 1,
  },
  {
    name: "allows DB_POOL_MIN=0 for zero retained idle connections",
    overrides: { DB_POOL_MIN: 0 },
    expectedMin: 0,
  },
];

describe("DB_POOL_MIN env schema and Node pg.Pool configuration", () => {
  it("decodes DB_POOL_MIN defaults, rollback bounds, and low DB_POOL_MAX compatibility", () => {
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
    // Environments that only override DB_POOL_MAX < 4 must still validate cleanly;
    // nodeDbPoolOptions() clamps min to max at pool construction time.
    const lowMax = decodeApiEnv(testRuntimeEnv({ DB_POOL_MAX: "2" }));
    expect(lowMax.DB_POOL_MIN).toBe(4);
    expect(lowMax.DB_POOL_MAX).toBe(2);
  });

  it("defaults Node pool min to 4 warm connections", () => {
    expect(nodeDbPoolOptions().min).toBe(4);
  });

  it.each(POOL_MIN_CASES)("$name", ({ overrides, expectedMin }) => {
    if (overrides.DB_POOL_MIN !== undefined) {
      mockEnv("DB_POOL_MIN", overrides.DB_POOL_MIN);
    }
    if (overrides.DB_POOL_MAX !== undefined) {
      mockEnv("DB_POOL_MAX", overrides.DB_POOL_MAX);
    }

    expect(nodeDbPoolOptions().min).toBe(expectedMin);
  });
});

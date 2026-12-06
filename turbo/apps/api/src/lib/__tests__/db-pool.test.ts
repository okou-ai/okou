import { afterEach, describe, expect, it } from "vitest";

import { apiTestEnvironment } from "../../__tests__/test-environment";
import { nodeDbPoolOptions } from "../db-pool-config";
import { clearMockedEnv, mockEnv } from "../env";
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

describe("DB_POOL_MIN env schema and Node pg.Pool configuration", () => {
  afterEach(() => {
    clearMockedEnv();
  });

  it("decodes DB_POOL_MIN with default 4, allows 0, and rejects invalid inputs", () => {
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

    expect(() => {
      decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "-1" }));
    }).toThrow("Invalid environment variables");
    expect(() => {
      decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "1.5" }));
    }).toThrow("Invalid environment variables");
    expect(() => {
      decodeApiEnv(testRuntimeEnv({ DB_POOL_MIN: "abc" }));
    }).toThrow("Invalid environment variables");
  });

  it("clamps min to DB_POOL_MAX while preserving idleTimeoutMillis and allowExitOnIdle", () => {
    expect(nodeDbPoolOptions()).toMatchObject({
      min: 4,
      max: 10,
      idleTimeoutMillis: 5000,
      allowExitOnIdle: true,
    });

    mockEnv("DB_POOL_MAX", 2);
    expect(nodeDbPoolOptions()).toMatchObject({
      min: 2,
      max: 2,
      idleTimeoutMillis: 5000,
      allowExitOnIdle: true,
    });

    mockEnv("DB_POOL_MAX", 10);
    mockEnv("DB_POOL_MIN", 12);
    expect(nodeDbPoolOptions()).toMatchObject({
      min: 10,
      max: 10,
      idleTimeoutMillis: 5000,
    });

    mockEnv("DB_POOL_MIN", 1);
    expect(nodeDbPoolOptions()).toMatchObject({
      min: 1,
      max: 10,
      idleTimeoutMillis: 5000,
    });

    mockEnv("DB_POOL_MIN", 0);
    expect(nodeDbPoolOptions()).toMatchObject({
      min: 0,
      max: 10,
      idleTimeoutMillis: 5000,
    });
  });
});

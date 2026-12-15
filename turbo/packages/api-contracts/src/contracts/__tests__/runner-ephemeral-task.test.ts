import { describe, expect, it } from "vitest";
import {
  ephemeralEgressObservationSchema,
  ephemeralEgressRuleSchema,
  ephemeralTaskRequestSchema,
  ephemeralTaskResponseSchema,
} from "../runner-ephemeral-task";

const taskId = "550e8400-e29b-41d4-a716-446655440000";
const validRequest = {
  taskId,
  limits: { timeoutMs: 1_000 },
  workload: { argv: ["/usr/bin/true"] },
};

describe("Runner ephemeral task contracts", () => {
  it("accepts omitted egress and capture with the exact timeout boundaries", () => {
    expect(ephemeralTaskRequestSchema.parse(validRequest)).toEqual(
      validRequest,
    );
    for (const [timeoutMs, success] of [
      [999, false],
      [60_000, true],
      [60_001, false],
    ] as const) {
      expect(
        ephemeralTaskRequestSchema.safeParse({
          ...validRequest,
          limits: { timeoutMs },
        }).success,
      ).toBe(success);
    }
  });

  it("bounds nested rules, input modes and output capture", () => {
    const rule = {
      scheme: "https",
      host: "api.example.com",
      methods: ["GET"],
      pathPrefixes: ["/v1/usage"],
      injectHeaders: { Authorization: "x".repeat(8192) },
    };
    expect(ephemeralEgressRuleSchema.safeParse(rule).success).toBe(true);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        scheme: "https",
        host: "chatgpt.com",
        methods: ["GET"],
        exactPaths: ["/backend-api/wham/usage"],
      }).success,
    ).toBe(true);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        scheme: "https",
        host: "chatgpt.com",
        methods: ["GET"],
        pathPrefixes: ["/v1/usage"],
        exactPaths: ["/backend-api/wham/usage"],
      }).success,
    ).toBe(true);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        scheme: "https",
        host: "chatgpt.com",
        methods: ["GET"],
      }).success,
    ).toBe(false);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        scheme: "https",
        host: "chatgpt.com",
        methods: ["GET"],
        exactPaths: [],
      }).success,
    ).toBe(false);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        ...rule,
        injectHeaders: { Authorization: "x".repeat(8193) },
      }).success,
    ).toBe(false);
    expect(
      ephemeralEgressRuleSchema.safeParse({ ...rule, extra: true }).success,
    ).toBe(false);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        ...rule,
        captureResponseBody: true,
      }).success,
    ).toBe(true);
    expect(
      ephemeralEgressRuleSchema.safeParse({
        ...rule,
        captureResponseBody: "yes",
      }).success,
    ).toBe(false);
    expect(
      ephemeralTaskRequestSchema.safeParse({
        ...validRequest,
        egress: {
          rules: Array.from({ length: 17 }, () => {
            return rule;
          }),
        },
      }).success,
    ).toBe(false);
    expect(
      ephemeralTaskRequestSchema.safeParse({
        ...validRequest,
        capture: { stdoutMaxBytes: 512 * 1024 + 1 },
      }).success,
    ).toBe(false);
    expect(
      ephemeralTaskRequestSchema.safeParse({
        ...validRequest,
        workload: {
          ...validRequest.workload,
          files: [{ path: "config", contentBase64: "", mode: 0o644 }],
        },
      }).success,
    ).toBe(false);
  });

  it("distinguishes unavailable observations from an empty observed summary", () => {
    const response = {
      taskId,
      status: "timed_out",
      exitCode: null,
      stdout: "",
      stderr: "",
      stdoutTruncated: false,
      stderrTruncated: false,
      files: [],
      egress: null,
    };
    expect(ephemeralTaskResponseSchema.parse(response).egress).toBeNull();
    const observation = {
      host: "api.example.com",
      method: "GET",
      path: "/usage",
      status: 401,
    };
    expect(ephemeralEgressObservationSchema.parse(observation)).toEqual(
      observation,
    );
    expect(
      ephemeralEgressObservationSchema.parse({
        ...observation,
        status: 429,
        retryAfterSeconds: 120,
      }),
    ).toEqual({
      ...observation,
      status: 429,
      retryAfterSeconds: 120,
    });
    for (const [retryAfterSeconds, success] of [
      [0, true],
      [86_400, true],
      [-1, false],
      [86_401, false],
      [1.5, false],
    ] as const) {
      expect(
        ephemeralEgressObservationSchema.safeParse({
          ...observation,
          status: 429,
          retryAfterSeconds,
        }).success,
      ).toBe(success);
    }
    expect(
      ephemeralEgressObservationSchema.parse({
        ...observation,
        status: 200,
        responseBody: "x".repeat(16 * 1024),
      }),
    ).toEqual({
      ...observation,
      status: 200,
      responseBody: "x".repeat(16 * 1024),
    });
    expect(
      ephemeralEgressObservationSchema.safeParse({
        ...observation,
        status: 200,
        responseBody: "x".repeat(16 * 1024 + 1),
      }).success,
    ).toBe(false);
    expect(
      ephemeralEgressObservationSchema.parse({
        ...observation,
        status: 200,
        responseBodyTruncated: true,
      }),
    ).toEqual({
      ...observation,
      status: 200,
      responseBodyTruncated: true,
    });
    expect(
      ephemeralTaskResponseSchema.parse({
        ...response,
        egress: { requests: [], requestsTruncated: false, deniedCount: 0 },
      }).egress,
    ).toEqual({ requests: [], requestsTruncated: false, deniedCount: 0 });
  });
});

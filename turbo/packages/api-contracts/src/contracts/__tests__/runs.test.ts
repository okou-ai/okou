import { describe, expect, it } from "vitest";

import {
  claudeToolEntrySchema,
  runResultSchema,
  networkLogEntrySchema,
} from "../runs";
import { runContextArchiveSchema } from "../run-context-archive";

describe("Run context archive Storage observations", () => {
  const memoryMount = {
    kind: "memory" as const,
    name: "memory",
    version: "version-1",
    mountPath: "/home/user/.gemini/memory",
    writeback: true,
    outcome: "applied" as const,
    archiveBytes: 256,
  };
  const skillMount = {
    kind: "skill" as const,
    name: "github",
    version: "a".repeat(64),
    mountPath: "/home/user/.gemini/skills/github",
    writeback: false,
    outcome: "reused" as const,
  };
  const baseContext = {
    prompt: "Inspect the output",
    appendSystemPrompt: null,
    runId: "run-1",
    sessionId: null,
    secretNames: [],
    vars: null,
    environment: {},
    firewalls: [],
    networkPolicies: null,
    featureFlags: null,
  };

  it("retains unified runner mounts and deduplicated cleanup paths", () => {
    const context = runContextArchiveSchema.parse({
      ...baseContext,
      storageMounts: [
        memoryMount,
        { ...skillMount, archiveBytes: null },
        { malformed: true },
      ],
      cleanupPaths: [
        "",
        "/home/user/.gemini/skills/removed",
        "/home/user/.gemini/skills/removed",
        42,
      ],
    });
    expect(context.storageMounts).toStrictEqual([memoryMount, skillMount]);
    expect(context.cleanupPaths).toStrictEqual([
      "/home/user/.gemini/skills/removed",
    ]);
  });

  it("degrades missing or invalid mount lists safely to an empty array", () => {
    for (const storage of [
      {},
      { storageMounts: null, cleanupPaths: [] },
      {
        storageMounts: [
          {
            name: "memory",
            version: "v1",
            mountPath: "/memory",
            writeback: true,
          },
        ],
      },
    ]) {
      const context = runContextArchiveSchema.parse({
        ...baseContext,
        ...storage,
      });
      expect(context.storageMounts).toStrictEqual([]);
      expect(context.cleanupPaths).toBeUndefined();
    }
  });
});

describe("Claude tool entry contract", () => {
  it("accepts single Claude tool names", () => {
    expect(claudeToolEntrySchema.safeParse("Bash").success).toBe(true);
    expect(claudeToolEntrySchema.safeParse("mcp__github__search").success).toBe(
      true,
    );
  });

  it("rejects ambiguous Claude tool entries", () => {
    for (const tool of ["", "   ", "Bash,Read", "--help", " -x"]) {
      expect(claudeToolEntrySchema.safeParse(tool).success).toBe(false);
    }
  });
});

describe("network log capture completeness", () => {
  const baseEntry = {
    timestamp: "2026-08-13T12:00:00.000Z",
    type: "http",
  };

  it("accepts independent request and response header truncation state", () => {
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        request_headers: { accept: "application/json" },
        request_headers_truncated: true,
        response_headers: { server: "***" },
        response_headers_truncated: false,
      }).success,
    ).toBe(true);
  });

  it("rejects non-boolean header truncation state", () => {
    for (const invalidEntry of [
      { request_headers_truncated: "true" },
      { response_headers_truncated: 1 },
    ]) {
      expect(
        networkLogEntrySchema.safeParse({
          ...baseEntry,
          ...invalidEntry,
        }).success,
      ).toBe(false);
    }
  });
});

describe("network log model catalog cache telemetry", () => {
  const baseEntry = {
    timestamp: "2026-07-27T12:00:00.000Z",
    type: "http",
  };

  it("accepts bounded cache outcome fields", () => {
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        model_catalog_cache_status: "model_catalog_revalidated_200_same",
        model_catalog_cache_upstream_encoding: "br",
        model_catalog_cache_bypass_reason: "response_cache_control",
        model_catalog_cache_entry_age_ms: 61_000,
        model_catalog_cache_validation_latency_ms: 1700,
        model_catalog_cache_eviction_count: 1,
        model_catalog_prefetch_role: "inflight_consumer",
      }).success,
    ).toBe(true);
  });

  it("rejects cache outcome values outside the declared vocabulary", () => {
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        model_catalog_cache_status: "credential-specific-value",
      }).success,
    ).toBe(false);
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        model_catalog_cache_upstream_encoding: "gzip",
      }).success,
    ).toBe(false);
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        model_catalog_cache_bypass_reason: "provider-body-details",
      }).success,
    ).toBe(false);
    expect(
      networkLogEntrySchema.safeParse({
        ...baseEntry,
        model_catalog_prefetch_role: "account-specific-value",
      }).success,
    ).toBe(false);
  });

  it("rejects cache telemetry numbers outside their bounds", () => {
    for (const invalidEntry of [
      { model_catalog_cache_entry_age_ms: -1 },
      { model_catalog_cache_entry_age_ms: 1.5 },
      { model_catalog_cache_entry_age_ms: 2_147_483_648 },
      { model_catalog_cache_validation_latency_ms: -1 },
      { model_catalog_cache_validation_latency_ms: Number.POSITIVE_INFINITY },
      { model_catalog_cache_eviction_count: -1 },
      { model_catalog_cache_eviction_count: 1.5 },
      { model_catalog_cache_eviction_count: 33 },
    ]) {
      expect(
        networkLogEntrySchema.safeParse({
          ...baseEntry,
          ...invalidEntry,
        }).success,
      ).toBe(false);
    }
  });
});

describe("Run completion results", () => {
  it("reads native identity and storage output versions with or without mountPath", () => {
    const withPath = {
      framework: "pi",
      frameworkSessionId: "native-session",
      storageOutputs: [
        {
          name: "memory",
          version: "version",
          mountPath: "/memory",
          missingRootPolicy: "preserveParentVersion",
        },
      ],
    };
    const withoutPath = {
      framework: "antigravity",
      frameworkSessionId: "native-session",
      storageOutputs: [
        {
          name: "memory",
          version: "version",
          missingRootPolicy: "preserveParentVersion",
        },
      ],
    };
    expect(runResultSchema.parse(withPath)).toStrictEqual(withPath);
    expect(runResultSchema.parse(withoutPath)).toStrictEqual(withoutPath);
  });
});

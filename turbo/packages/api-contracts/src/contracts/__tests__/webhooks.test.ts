import { describe, expect, it } from "vitest";

import {
  knownRunFailureReasonSchema,
  runFailureReasonTokenSchema,
} from "../run-failure-reasons";
import {
  STORAGE_MANIFEST_MAX_FILES,
  STORAGE_MANIFEST_MAX_PATH_BYTES,
  storageManifestFilesSchema,
} from "../storages";
import {
  webhookCompleteContract,
  webhookEventsContract,
  webhookSessionOutputContract,
  webhookStoragesCommitContract,
  webhookStoragesPrepareContract,
  webhookUsageEventContract,
} from "../webhooks";

const storageId = "00000000-0000-4000-8000-000000000000";
const manifestHash = "a".repeat(64);

describe("captured runtime usage identities", () => {
  it("separates opaque supplier receipts from locally priced batches", () => {
    const schema = webhookUsageEventContract.send.body;
    const receipt = { dataRouterReceipt: "opaque" };
    expect(schema.parse(receipt)).toEqual(receipt);
    const runner = { ...receipt, runId: storageId };
    expect(schema.parse(runner)).toEqual(runner);
    expect(schema.safeParse({ ...runner, credits: 7 }).success).toBe(false);
    expect(schema.safeParse({ ...runner, events: [] }).success).toBe(false);
    expect(
      schema.safeParse({ dataRouterReceipt: "x".repeat(257) }).success,
    ).toBe(false);
  });

  it.each(["okou-1.0", "@preset/okou-1-0", "@preset/" + "x".repeat(247)])(
    "accepts complete billing identity %s",
    (provider) => {
      const body = {
        runId: storageId,
        events: [
          {
            idempotencyKey: storageId,
            kind: "model",
            provider,
            category: "tokens.input",
            quantity: 1,
          },
        ],
      };
      expect(webhookUsageEventContract.send.body.parse(body)).toEqual(body);
      expect(
        webhookUsageEventContract.send.body.safeParse({
          ...body,
          events: [{ ...body.events[0], provider: "x".repeat(256) }],
        }).success,
      ).toBe(false);
    },
  );
});

describe("Sandbox transient session output", () => {
  const body = {
    runId: "00000000-0000-4000-8000-000000000001",
    threadId: "00000000-0000-4000-8000-000000000002",
    runEventId: "sandbox:00000000-0000-4000-8000-000000000003:0",
    chunkIndex: 0,
    delta: "hello",
  };

  it("accepts one bounded text delta", () => {
    expect(webhookSessionOutputContract.send.body.safeParse(body).success).toBe(
      true,
    );
  });

  it("rejects channel authority, empty text, and oversized fields", () => {
    for (const invalid of [
      { ...body, userId: "another-user" },
      { ...body, orgId: "another-org" },
      { ...body, channel: "run-output:another" },
      { ...body, delta: "" },
      { ...body, delta: "x".repeat(4097) },
      { ...body, runEventId: "x".repeat(513) },
      { ...body, chunkIndex: -1 },
      { ...body, chunkIndex: 2 ** 32 },
    ]) {
      expect(
        webhookSessionOutputContract.send.body.safeParse(invalid).success,
      ).toBe(false);
    }
  });
});

describe("Run completion metadata", () => {
  const body = { runId: "run", exitCode: 0 };
  it("accepts an empty Guest completion and metadata-free Runner fallback", () => {
    for (const metadata of [{ completion: {} }, {}]) {
      expect(
        webhookCompleteContract.complete.body.parse({ ...body, ...metadata }),
      ).toStrictEqual({ ...body, ...metadata });
    }
  });
  it("accepts authorized writeback Storage outputs", () => {
    for (const outputs of [
      [],
      [
        {
          name: "memory",
          version: manifestHash,
          missingRootPolicy: "preserveParentVersion",
        },
      ],
    ]) {
      const request = { ...body, completion: { storageOutputs: outputs } };
      expect(
        webhookCompleteContract.complete.body.parse(request),
      ).toStrictEqual(request);
    }
  });
  it("rejects unknown fields and malformed outputs", () => {
    for (const invalid of [
      { unexpected: true },
      { storageOutputs: [{ name: "memory" }] },
    ]) {
      expect(
        webhookCompleteContract.complete.body.safeParse({
          ...body,
          completion: invalid,
        }).success,
      ).toBe(false);
    }
  });
});

function manifestFile(path: string) {
  return { path, hash: manifestHash, size: 0 };
}

describe("storage webhook manifest limits", () => {
  it("accepts the exact file-count boundary and rejects one more file", () => {
    const exactFiles = Array.from(
      { length: STORAGE_MANIFEST_MAX_FILES },
      (_, index) => {
        return manifestFile(`f-${index}`);
      },
    );
    const overFiles = [...exactFiles, manifestFile("over-limit")];

    expect(storageManifestFilesSchema.safeParse(exactFiles).success).toBe(true);
    expect(
      webhookStoragesPrepareContract.prepare.body.safeParse({
        runId: "run-id",
        storageId,
        files: overFiles,
      }).success,
    ).toBe(false);
  });

  it("accepts the exact path-byte boundary and rejects one more byte", () => {
    const exactFiles = [
      manifestFile("é".repeat(STORAGE_MANIFEST_MAX_PATH_BYTES / 2)),
    ];
    const overFiles = [
      manifestFile(`${"é".repeat(STORAGE_MANIFEST_MAX_PATH_BYTES / 2)}a`),
    ];

    expect(storageManifestFilesSchema.safeParse(exactFiles).success).toBe(true);
    expect(
      webhookStoragesCommitContract.commit.body.safeParse({
        runId: "run-id",
        storageId,
        versionId: manifestHash,
        files: overFiles,
      }).success,
    ).toBe(false);
  });
});

describe("agent completion failure reasons", () => {
  const baseBody = {
    runId: "00000000-0000-4000-8000-000000000000",
    exitCode: 1,
  };

  it("accepts known reasons, future tokens, and omission", () => {
    expect(knownRunFailureReasonSchema.options).toStrictEqual([
      "unknown",
      "finalization_failed",
      "heartbeat_failed",
      "session_history_limit",
      "guest_root_filesystem_full",
      "guest_home_filesystem_full",
      "guest_memory_oom_killed",
      "sandbox_dns_readiness_failed",
      "execution_timeout",
      "insufficient_credits",
      "provider_insufficient_credits",
      "invalid_api_key",
      "invalid_credentials",
      "terms_acceptance_required",
      "account_verification_required",
      "google_account_verification_required",
      "context_window_exceeded",
      "input_too_large",
      "provider_image_too_large",
      "output_token_limit",
      "provider_rate_limited",
      "provider_overloaded",
      "provider_stream_error",
      "provider_stream_timeout",
      "provider_request_timeout",
      "provider_queue_timeout",
      "provider_server_error",
      "firewall_auth_failed",
      "provider_bad_request",
      "response_connection_lost",
      "safety_policy_refusal",
      "reconnect_required",
      "codex_access_program_unavailable",
      "unsupported_model",
      "provider_model_restricted",
      "usage_limit",
    ]);
    for (const failureReason of knownRunFailureReasonSchema.options) {
      expect(
        webhookCompleteContract.complete.body.parse({
          ...baseBody,
          failureReason,
        }),
      ).toMatchObject({ failureReason });
    }
    for (const failureReason of ["future_reason", "a", "a".repeat(64)]) {
      expect(runFailureReasonTokenSchema.parse(failureReason)).toBe(
        failureReason,
      );
      expect(
        webhookCompleteContract.complete.body.parse({
          ...baseBody,
          failureReason,
        }),
      ).toMatchObject({ failureReason });
    }
    expect(
      webhookCompleteContract.complete.body.safeParse(baseBody).success,
    ).toBe(true);
  });

  it("rejects malformed and oversized reason tokens", () => {
    for (const failureReason of [
      "",
      "ProviderOverloaded",
      "provider-overloaded",
      "_provider_overloaded",
      "provider_overloaded_",
      "provider__overloaded",
      "1_provider_overloaded",
      "a".repeat(65),
    ]) {
      expect(
        webhookCompleteContract.complete.body.safeParse({
          ...baseBody,
          failureReason,
        }).success,
      ).toBe(false);
    }
  });
});

it("accepts existing Pi and Codex shapes used by bounded delivery", () => {
  const notice = "[event content truncated for delivery]";
  const imageNotice = "[image omitted for delivery]";
  const events = [
    {
      type: "assistant",
      sequenceNumber: 1,
      message: {
        content: [
          {
            type: "tool_use",
            id: "pi-call",
            name: "read",
            input: { _delivery_notice: notice },
          },
        ],
      },
    },
    {
      type: "user",
      sequenceNumber: 2,
      message: {
        content: [
          {
            type: "tool_result",
            tool_use_id: "pi-call",
            is_error: true,
            content: [
              { type: "text", text: notice },
              { type: "text", text: imageNotice },
            ],
          },
        ],
      },
    },
    {
      type: "item.completed",
      sequenceNumber: 3,
      thread_id: "thread",
      turn_id: "turn",
      item: {
        type: "function_call_output",
        id: "codex-call",
        name: "read",
        namespace: "tools",
        output: [
          { type: "input_text", text: notice },
          { type: "input_text", text: imageNotice },
        ],
      },
    },
  ];
  const payload = { runId: "bounded-delivery", events };
  expect(webhookEventsContract.send.body.parse(payload)).toStrictEqual(payload);
});

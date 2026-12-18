import { describe, expect, it } from "vitest";

import { extractFields, formatMessage, serializeError } from "../log-utils";

describe("serializeError", () => {
  it("preserves nested cause chains and enumerable error metadata", () => {
    const inner = Object.assign(new Error("connect timeout"), {
      code: "UND_ERR_CONNECT_TIMEOUT",
    });
    const outer = new TypeError("fetch failed", { cause: inner });

    expect(serializeError(outer)).toMatchObject({
      name: "TypeError",
      message: "fetch failed",
      cause: {
        name: "Error",
        message: "connect timeout",
        code: "UND_ERR_CONNECT_TIMEOUT",
      },
    });
  });

  it("preserves non-enumerable AggregateError.errors including nested causes", () => {
    const v6 = Object.assign(new Error("connect ECONNREFUSED ::1:443"), {
      code: "ECONNREFUSED",
    });
    const v4 = Object.assign(new Error("connect ETIMEDOUT 1.2.3.4:443"), {
      code: "ETIMEDOUT",
    });
    const aggregate = new AggregateError([v6, v4], "All addresses failed");
    const outer = new TypeError("fetch failed", { cause: aggregate });

    expect(serializeError(outer)).toMatchObject({
      name: "TypeError",
      message: "fetch failed",
      cause: {
        name: "AggregateError",
        message: "All addresses failed",
        errors: [
          {
            name: "Error",
            message: "connect ECONNREFUSED ::1:443",
            code: "ECONNREFUSED",
          },
          {
            name: "Error",
            message: "connect ETIMEDOUT 1.2.3.4:443",
            code: "ETIMEDOUT",
          },
        ],
      },
    });
  });

  it("handles cyclic AggregateError references and unreadable getters", () => {
    const cyclic = new AggregateError([], "cycle");
    cyclic.errors.push(cyclic);

    expect(serializeError(cyclic)).toMatchObject({
      name: "AggregateError",
      message: "cycle",
      errors: ["[Circular]"],
    });

    const unreadable = new AggregateError([], "broken");
    Object.defineProperty(unreadable, "errors", {
      get() {
        throw new Error("cannot read errors");
      },
    });
    expect(serializeError(unreadable)).toMatchObject({
      name: "AggregateError",
      message: "broken",
      errors: "[Unreadable]",
    });
  });
});

describe("extractFields", () => {
  it("serializes Error values inside structured fields without mutating caller input", () => {
    const cause = Object.assign(new Error("socket hang up"), {
      code: "ECONNRESET",
    });
    const error = new TypeError("fetch failed", { cause });
    const createdAt = new Date("2026-12-17T07:43:03.380Z");
    const input = Object.freeze({
      error,
      providerType: "claude-code-oauth-token",
      createdAt,
      nested: Object.freeze({
        secondary: new Error("secondary failure"),
      }),
    });

    const extracted = extractFields(["failed to refresh", input]);

    expect(extracted).not.toBe(input);
    expect(extracted).toMatchObject({
      providerType: "claude-code-oauth-token",
      createdAt,
      error: {
        name: "TypeError",
        message: "fetch failed",
        cause: {
          name: "Error",
          message: "socket hang up",
          code: "ECONNRESET",
        },
      },
      nested: {
        secondary: {
          name: "Error",
          message: "secondary failure",
        },
      },
    });
    expect(input.error).toBe(error);
  });

  it("serializes independent Error values and multi-argument Error entries", () => {
    const profileError = new TypeError("fetch failed", {
      cause: Object.assign(new Error("profile reset"), { code: "ECONNRESET" }),
    });
    const usageError = new TypeError("fetch failed", {
      cause: Object.assign(new Error("usage reset"), {
        code: "UND_ERR_SOCKET",
      }),
    });

    const dualFields = extractFields([
      "failed to refresh",
      {
        error: Object.assign(
          new Error("Claude Code profile and usage requests failed"),
          {
            name: "ClaudeCodeSubscriptionReadError",
            profileError,
            usageError,
          },
        ),
      },
    ]);

    expect(dualFields).toMatchObject({
      error: {
        name: "ClaudeCodeSubscriptionReadError",
        message: "Claude Code profile and usage requests failed",
        profileError: {
          name: "TypeError",
          message: "fetch failed",
          cause: { code: "ECONNRESET" },
        },
        usageError: {
          name: "TypeError",
          message: "fetch failed",
          cause: { code: "UND_ERR_SOCKET" },
        },
      },
    });

    const multiArg = extractFields(["failed", "context", profileError]);
    expect(multiArg).toMatchObject({
      args: [
        "context",
        {
          name: "TypeError",
          message: "fetch failed",
          cause: { code: "ECONNRESET" },
        },
      ],
    });
  });

  it("returns the original fields object when no nested Error is present and survives cyclic plain objects", () => {
    const plain = {
      type: "request_lifecycle",
      status: 200,
      tags: ["a", "b"],
      at: new Date("2026-12-17T07:43:03.380Z"),
    };
    expect(extractFields(["ok", plain])).toBe(plain);

    const cyclic: Record<string, unknown> = {
      error: new Error("boom"),
    };
    cyclic.self = cyclic;

    const extracted = extractFields(["cyclic", cyclic]);
    expect(extracted).toMatchObject({
      error: {
        name: "Error",
        message: "boom",
      },
    });
    expect(extracted.self).toBe(cyclic);
  });

  it("bounds diamond-DAG traversal, null-prototype records, and throwing proxies inside fields", () => {
    let dag: Record<string, unknown> = { leaf: new Error("leaf error") };
    for (let level = 0; level < 25; level += 1) {
      dag = { left: dag, right: dag };
    }
    const extractedDag = extractFields(["dag", dag]);
    let cursor: unknown = extractedDag;
    for (let level = 0; level < 25; level += 1) {
      cursor = (cursor as Record<string, unknown>).left;
    }
    expect(cursor).toMatchObject({
      leaf: {
        name: "Error",
        message: "leaf error",
      },
    });

    const nullProto = Object.create(null) as Record<string, unknown>;
    nullProto.error = new TypeError("fetch failed", {
      cause: Object.assign(new Error("dns failure"), { code: "EAI_AGAIN" }),
    });
    expect(extractFields(["null-proto", nullProto])).toMatchObject({
      error: {
        name: "TypeError",
        message: "fetch failed",
        cause: { code: "EAI_AGAIN" },
      },
    });

    const { proxy: revoked, revoke } = Proxy.revocable({}, {});
    revoke();
    const fieldsWithProxy = {
      revoked,
      error: new Error("still serialized"),
    };
    const extractedProxy = extractFields(["proxy", fieldsWithProxy]);
    expect(extractedProxy).toMatchObject({
      error: {
        name: "Error",
        message: "still serialized",
      },
    });
    expect(extractedProxy.revoked).toBe(revoked);
  });

  it("extracts messages from strings and direct Error arguments", () => {
    expect(formatMessage(["hello"])).toBe("hello");
    expect(formatMessage([new Error("direct")])).toBe("direct");
    expect(extractFields([new Error("direct")])).toMatchObject({
      error: { name: "Error", message: "direct" },
    });
  });
});

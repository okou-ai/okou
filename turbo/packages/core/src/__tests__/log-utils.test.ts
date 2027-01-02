import { describe, expect, it } from "vitest";

import {
  extractFields,
  formatMessage,
  redactedRequestError,
  serializeError,
  StorageReadSite,
} from "../log-utils";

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
    expect(extracted.self).toBe("[Circular]");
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

describe("redactedRequestError", () => {
  it("keeps source locations without exposing application messages or metadata", () => {
    const error = Object.assign(new TypeError("private@example.invalid"), {
      code: "EPIPE",
      token: "private-token",
    });
    error.stack = `TypeError: ${error.message}\n    at worker.js:12:34\n    at handler (/private/worker.js:56:78)`;
    const { fields, issue } = redactedRequestError(error);
    expect(fields).toEqual({
      error_class: "TypeError",
      stack: "worker.js:12:34\nworker.js:56:78",
    });
    expect(extractFields(["failed", fields])).toEqual(fields);
    expect(issue).toBeInstanceOf(Error);
    expect(issue.name).toBe("TypeError");
    expect(issue.message).toBe("Unhandled request error");
    expect(issue.stack).toBe(
      "TypeError: Unhandled request error\n    at worker.js:12:34\n    at worker.js:56:78",
    );
    expect(issue).not.toHaveProperty("token");
    expect(error.message).toBe("private@example.invalid");
  });

  it("keeps the stack of a message-less error without copying arbitrary names", () => {
    const error = new Error();
    error.name = "private@example.invalid\n    at fake (private.js:5:6)";
    error.stack = `${error.name}\n    at handler (worker.js:1:2)`;
    const { fields, issue } = redactedRequestError(error);
    expect(fields).toEqual({
      error_class: "Error",
      stack: "worker.js:1:2",
    });
    expect(issue.stack).toBe(
      "Error: Unhandled request error\n    at worker.js:1:2",
    );
  });

  it("omits unreadable frames without attributing the failure to the reporter", () => {
    const error = new RangeError("private value");
    error.stack = "untrusted header\n    at fake.js:1:1";
    const { fields, issue } = redactedRequestError(error);
    expect(fields).toEqual({ error_class: "RangeError" });
    expect(issue.stack).toBe("RangeError: Unhandled request error");
  });

  it("uses the native R2 read site when the provider supplies only a header", () => {
    const error = new Error("head: private-bucket/private-key (10001)");
    error.stack = error.toString();
    Object.freeze(error);
    const callSite = new StorageReadSite("R2HeadObject");
    callSite.stack =
      "Error: R2HeadObject\n    at lookupObject (/private/worker.js:12:34)\n    at worker.js:56:78";
    const { fields, issue } = redactedRequestError(error, callSite);
    expect(fields).toEqual({
      error_class: "R2HeadObjectError",
      storage_operation: "R2HeadObject",
      storage_error_code: "10001",
      stack_source: "storage_call_site",
      stack: "worker.js:12:34\nworker.js:56:78",
    });
    expect(issue.stack).toBe(
      "R2HeadObjectError: Unhandled request error\n    at worker.js:12:34\n    at worker.js:56:78",
    );
    expect(issue.cause).toBeUndefined();
    expect(error.stack).toBe(error.toString());
  });

  it("rejects a stale SDK header and reports only a known code and the read site", () => {
    const error = Object.assign(new Error("private-key\n    at leak.js:1:2"), {
      name: "AccessDenied",
      $metadata: { requestId: "private-id" },
      cause: new Error("private-token"),
    });
    error.stack = "AccessDenied\n    at fake.js:1:2";
    const callSite = new StorageReadSite("S3GetObject");
    callSite.stack = "Error: S3GetObject\n    at getObject (worker.js:45:67)";
    const { fields, issue } = redactedRequestError(error, callSite);
    expect(fields).toEqual({
      error_class: "S3GetObjectError",
      storage_operation: "S3GetObject",
      storage_error_code: "AccessDenied",
      stack_source: "storage_call_site",
      stack: "worker.js:45:67",
    });
    expect(issue.stack).toBe(
      "S3GetObjectError: Unhandled request error\n    at worker.js:45:67",
    );
    expect(issue.cause).toBeUndefined();
    expect(issue).not.toHaveProperty("$metadata");
  });

  it("prefers valid provider frames and drops arbitrary provider codes", () => {
    const error = new Error("sensitive");
    error.name = "private-token";
    error.stack = `${error.toString()}\n    at worker.js:1:2`;
    const { fields, issue } = redactedRequestError(
      error,
      new StorageReadSite("S3ListObjectsV2"),
    );
    expect(fields).toEqual({
      error_class: "S3ListObjectsV2Error",
      storage_operation: "S3ListObjectsV2",
      stack: "worker.js:1:2",
    });
    expect(issue.stack).toBe(
      "S3ListObjectsV2Error: Unhandled request error\n    at worker.js:1:2",
    );
  });
});

describe("database error logging", () => {
  function queryFailure() {
    const query = 'insert into "accounts" ("email") values ($1)';
    const email = "private@example.invalid\n    at fake (/tmp/leak.ts:2:1)";
    const cause = Object.assign(new Error("duplicate key"), {
      name: "error",
      code: "23505",
      severity: "ERROR",
      detail: `Key (email)=(${email}) already exists`,
      internalQuery: query,
    });
    // Drizzle 0.45 uses the default Error name and repeats values in the stack.
    const error = Object.assign(
      new Error(`Failed query: ${query}\nparams: ${email}`, { cause }),
      {
        query,
        params: [email],
      },
    );
    error.stack = `Error: ${error.message}\n    at save (/srv/private/accounts.ts:12:3)`;
    return error;
  }

  it("emits only safe diagnostics for a direct query error without changing the thrown error", () => {
    const error = queryFailure();
    expect(formatMessage([error])).toBe("Database operation failed");
    expect(extractFields([error])).toEqual({
      error: {
        name: "DatabaseError",
        message: "Database operation failed",
        code: "23505",
        stack: "accounts.ts:12:3",
      },
    });
    expect(error.params[0]).toContain("private@example.invalid");
  });

  it("keeps SQLSTATE in the record and only safe frames in the native error", () => {
    const error = queryFailure();
    const { fields, issue } = redactedRequestError(error);
    expect(fields).toEqual({
      error_class: "DatabaseError",
      sqlstate: "23505",
      stack: "accounts.ts:12:3",
    });
    expect(extractFields(["failed", fields])).toEqual(fields);
    expect(issue.name).toBe("DatabaseError");
    expect(issue.message).toBe("Unhandled request error");
    expect(issue.stack).toBe(
      "DatabaseError: Unhandled request error\n    at accounts.ts:12:3",
    );
    expect(issue.cause).toBeUndefined();
    expect(issue).not.toHaveProperty("query");
    expect(issue).not.toHaveProperty("params");
  });

  it("redacts query and driver errors before an array becomes the log message", () => {
    const error = queryFailure();
    expect(formatMessage([[error]])).toBe("Database operation failed");
    expect(
      formatMessage([["batch", [error.cause], new Error("timeout")]]),
    ).toBe("batch,Database operation failed,Error: timeout");
  });

  it("protects driver detail and copied messages through causes and aggregate errors", () => {
    const error = queryFailure();
    const wrapper = new Error(`dispatch failed: ${error.message}`, {
      cause: error,
    });
    const fields = extractFields([
      "request failed",
      {
        duration_ms: 42,
        error: new AggregateError(
          [wrapper, error.cause, new Error("timeout")],
          "batch failed",
        ),
      },
    ]);
    expect(fields).toMatchObject({
      duration_ms: 42,
      error: {
        errors: [
          { name: "DatabaseError", code: "23505" },
          { name: "DatabaseError", code: "23505" },
          { message: "timeout" },
        ],
      },
    });
    expect(JSON.stringify(fields)).not.toMatch(
      /private@example|insert into|duplicate key|Key \(email\)/,
    );
  });

  it("protects copied query messages and plain records after the error prototype is lost", () => {
    const error = queryFailure();
    expect(formatMessage([error.message])).toBe("Database operation failed");
    const result = extractFields([
      "failed",
      {
        error: { ...error, message: error.message },
        copied: { query: error.query, params: error.params },
        search: { query: "recent runs", params: ["mine"] },
      },
    ]);
    expect(result).toMatchObject({
      error: { name: "DatabaseError" },
      copied: { name: "DatabaseError" },
      search: { query: "recent runs", params: ["mine"] },
    });
    expect(JSON.stringify(result)).not.toMatch(/private@example|insert into/);
  });
});

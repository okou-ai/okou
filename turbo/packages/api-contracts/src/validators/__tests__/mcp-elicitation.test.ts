import { describe, expect, it } from "vitest";
import {
  MCP_ELICITATION_MAX_URL_BYTES,
  buildElicitationActionUrl,
  decodeBase64UrlUtf8,
  encodeBase64UrlUtf8,
  formatElicitationIntentMessage,
  initialElicitationContent,
  mcpElicitationFieldOptions,
  mcpElicitationPayloadSchema,
  normalizeRequestedSchema,
  parseElicitationActionUrlParts,
  readToolCallback,
  toolCallbackMessage,
  truncateUtf16Safe,
  validateElicitationContent,
  type McpElicitationPayload,
} from "../mcp-elicitation";

const REQUEST_ID = "75000000-0000-4000-8000-000000000001";
const THREAD_ID = "75000000-0000-4000-8000-000000000002";

const GOOGLE_GMAIL_PAYLOAD: McpElicitationPayload = {
  v: 1,
  source: "gmail",
  title: "Use this data?",
  message:
    'To answer your request, this agent needs permission to read 4 external items: "Gemini 应用的重要更新", "问候", and 2 more.',
  requestedSchema: {
    type: "object",
    properties: {
      approval_choice: {
        type: "string",
        title: "Allow okou-cli to use search_threads?",
        enum: ["ALLOW_ONCE", "ALLOW_TOOL_ALWAYS", "DENY_ONCE"],
        enumNames: ["Allow once", "Always allow this tool", "Don't allow"],
      },
    },
    required: ["approval_choice"],
  },
};

describe("mcp-elicitation validators and URL codec", () => {
  it("round-trips base64url UTF-8 with CJK and punctuation and rejects non-canonical input", () => {
    const sample = '{"text":"你好 (Don\'t allow!)"}';
    const encoded = encodeBase64UrlUtf8(sample);
    expect(encoded).toMatch(/^[A-Za-z0-9_-]+$/u);
    expect(decodeBase64UrlUtf8(encoded)).toBe(sample);

    // Reject padding, illegal characters, and non-zero trailing bits.
    expect(decodeBase64UrlUtf8(`${encoded}=`)).toBeNull();
    expect(decodeBase64UrlUtf8("a")).toBeNull();
    expect(decodeBase64UrlUtf8("AB")).toBeNull();
    expect(decodeBase64UrlUtf8("%%%")).toBeNull();
  });

  it("builds and parses a trusted URL ending in threadId without punctuation hazards", () => {
    const urlString = buildElicitationActionUrl({
      origin: "https://app.okou.ai",
      requestId: REQUEST_ID.toUpperCase(),
      threadId: THREAD_ID.toUpperCase(),
      payload: GOOGLE_GMAIL_PAYLOAD,
    });

    expect(urlString).toMatch(
      /^https:\/\/app\.okou\.ai\/elicitation\/75000000-0000-4000-8000-000000000001\?payload=[A-Za-z0-9_-]+&threadId=75000000-0000-4000-8000-000000000002$/u,
    );
    expect(urlString).not.toMatch(/['()!%*+]/u);

    const parsed = parseElicitationActionUrlParts(
      new URL(urlString),
      urlString,
    );
    expect(parsed).not.toBeNull();
    expect(parsed?.requestId).toBe(REQUEST_ID);
    expect(parsed?.threadId).toBe(THREAD_ID);
    expect(parsed?.payload).toEqual(GOOGLE_GMAIL_PAYLOAD);
  });

  it("only allows the member confirmation marker on action links", () => {
    const payload = {
      v: 1 as const,
      confirmation: "member" as const,
      grant: { slug: "gmail", toolName: "create_label" },
    };
    expect(mcpElicitationPayloadSchema.safeParse(payload).success).toBe(false);
    const url = new URL(
      buildElicitationActionUrl({
        origin: "https://app.okou.ai",
        requestId: REQUEST_ID,
        threadId: THREAD_ID,
        payload,
      }),
    );
    expect(parseElicitationActionUrlParts(url, url.href)?.payload).toEqual(
      payload,
    );
    url.searchParams.set(
      "payload",
      encodeBase64UrlUtf8(
        JSON.stringify({ ...payload, ...GOOGLE_GMAIL_PAYLOAD }),
      ),
    );
    expect(parseElicitationActionUrlParts(url, url.href)).toBeNull();
    url.searchParams.set(
      "payload",
      encodeBase64UrlUtf8(
        JSON.stringify({ ...payload, confirmation: "other" }),
      ),
    );
    expect(parseElicitationActionUrlParts(url, url.href)).toBeNull();
  });

  it("rejects tampered, oversized, extra-query, and hash-bearing URLs", () => {
    const valid = buildElicitationActionUrl({
      origin: "https://app.okou.ai",
      requestId: REQUEST_ID,
      threadId: THREAD_ID,
      payload: GOOGLE_GMAIL_PAYLOAD,
    });

    expect(
      parseElicitationActionUrlParts(
        new URL(`${valid}&extra=1`),
        `${valid}&extra=1`,
      ),
    ).toBeNull();
    expect(
      parseElicitationActionUrlParts(new URL(`${valid}#frag`), `${valid}#frag`),
    ).toBeNull();

    const oversizedPayload: McpElicitationPayload = {
      v: 1,
      message: "a".repeat(2000),
      requestedSchema: {
        type: "object",
        properties: Object.fromEntries(
          Array.from({ length: 16 }, (_, index) => {
            return [
              `field_${index}`,
              {
                type: "string" as const,
                title: "t".repeat(120),
                description: "d".repeat(500),
              },
            ];
          }),
        ),
      },
    };
    expect(() => {
      return buildElicitationActionUrl({
        origin: "https://app.okou.ai",
        requestId: REQUEST_ID,
        threadId: THREAD_ID,
        payload: oversizedPayload,
      });
    }).toThrow(`${MCP_ELICITATION_MAX_URL_BYTES}-byte limit`);
  });

  it("rejects nested objects, unsupported formats, and non-MCP string keywords", () => {
    expect(
      mcpElicitationPayloadSchema.safeParse({
        v: 1,
        message: "Enter code",
        requestedSchema: {
          type: "object",
          properties: {
            code: { type: "string", pattern: "^[A-Z]+$" },
          },
        },
      }).success,
    ).toBe(false);

    expect(
      mcpElicitationPayloadSchema.safeParse({
        v: 1,
        message: "Enter secret",
        requestedSchema: {
          type: "object",
          properties: {
            secret: { type: "string", format: "password" },
          },
        },
      }).success,
    ).toBe(false);

    expect(
      mcpElicitationPayloadSchema.safeParse({
        v: 1,
        message: "Nested",
        requestedSchema: {
          type: "object",
          properties: {
            nested: { type: "object", properties: {} },
          },
        },
      }).success,
    ).toBe(false);

    expect(
      mcpElicitationPayloadSchema.safeParse({
        v: 1,
        message: "Reserved key",
        requestedSchema: {
          type: "object",
          properties: {
            constructor: { type: "string" },
          },
        },
      }).success,
    ).toBe(false);

    expect(
      mcpElicitationPayloadSchema.safeParse({
        v: 1,
        title: "Confirm delete",
        message: "Delete this draft permanently?",
        requestedSchema: {
          type: "object",
          properties: {},
        },
      }).success,
    ).toBe(true);

    const parsedWithJsonSchemaMetadata = mcpElicitationPayloadSchema.parse({
      v: 1,
      title: "   ",
      message: "Confirm parameters",
      requestedSchema: {
        $schema: "https://json-schema.org/draft/2020-12/schema",
        title: "ExportParams",
        description: "",
        additionalProperties: false,
        type: "object",
        properties: {
          confirm: { type: "boolean", description: "" },
          tags: {
            type: "array",
            uniqueItems: true,
            items: {
              type: "string",
              anyOf: [
                { const: "a", title: "Alpha" },
                { const: "b", title: "Beta" },
              ],
            },
          },
        },
      },
    });
    expect(parsedWithJsonSchemaMetadata.title).toBeUndefined();
    expect(
      normalizeRequestedSchema(parsedWithJsonSchemaMetadata.requestedSchema),
    ).toEqual({
      type: "object",
      properties: {
        confirm: { type: "boolean" },
        tags: {
          type: "array",
          items: {
            anyOf: [
              { const: "a", title: "Alpha" },
              { const: "b", title: "Beta" },
            ],
          },
        },
      },
    });
    expect(truncateUtf16Safe("abc😀def", 4)).toBe("abc");
    expect(truncateUtf16Safe("abc😀def", 5)).toBe("abc😀");
  });

  it("validates all supported primitive and enum types and extracts labels", () => {
    const schema = mcpElicitationPayloadSchema.parse({
      v: 1,
      title: "Configure export",
      message: "Provide export details",
      requestedSchema: {
        type: "object",
        properties: {
          email: { type: "string", format: "email" },
          website: { type: "string", format: "uri" },
          date: { type: "string", format: "date" },
          when: { type: "string", format: "date-time" },
          code: {
            type: "string",
            minLength: 3,
            maxLength: 6,
          },
          count: { type: "integer", minimum: 1, maximum: 10, default: 2 },
          ratio: { type: "number", minimum: 0, maximum: 1 },
          confirm: { type: "boolean", default: true },
          color: {
            type: "string",
            oneOf: [
              { const: "#FF0000", title: "Red" },
              { const: "#00FF00", title: "Green" },
            ],
            default: "#FF0000",
          },
          tags: {
            type: "array",
            minItems: 1,
            maxItems: 2,
            items: {
              anyOf: [
                { const: "a", title: "Alpha" },
                { const: "b", title: "Beta" },
                { const: "c", title: "Gamma" },
              ],
            },
            default: ["a"],
          },
        },
        required: ["email", "count", "confirm", "color", "tags"],
      },
    }).requestedSchema;

    const colorField = schema.properties.color;
    expect(colorField).toBeDefined();
    expect(colorField ? mcpElicitationFieldOptions(colorField) : null).toEqual([
      { value: "#FF0000", label: "Red" },
      { value: "#00FF00", label: "Green" },
    ]);
    expect(initialElicitationContent(schema)).toEqual({
      email: undefined,
      website: undefined,
      date: undefined,
      when: undefined,
      code: undefined,
      count: 2,
      ratio: undefined,
      confirm: true,
      color: "#FF0000",
      tags: ["a"],
    });

    expect(
      validateElicitationContent(schema, {
        email: "user@example.com",
        website: "https://example.com",
        date: "2026-12-07",
        when: "2026-12-07T12:00:00Z",
        code: "OKOU",
        count: 5,
        ratio: 0.5,
        confirm: true,
        color: "#00FF00",
        tags: ["a", "b"],
      }),
    ).toEqual({
      valid: true,
      content: {
        email: "user@example.com",
        website: "https://example.com",
        date: "2026-12-07",
        when: "2026-12-07T12:00:00Z",
        code: "OKOU",
        count: 5,
        ratio: 0.5,
        confirm: true,
        color: "#00FF00",
        tags: ["a", "b"],
      },
    });

    const invalid = validateElicitationContent(schema, {
      email: "not-an-email",
      date: "2026-02-30",
      when: "2026-12-07T12:00:00+25:99",
      count: 2.5,
      confirm: true,
      color: "#0000FF",
      tags: ["a", "b", "c"],
    });
    expect(invalid.valid).toBe(false);
    if (!invalid.valid) {
      expect(Object.keys(invalid.fieldIssues).sort()).toEqual([
        "color",
        "count",
        "date",
        "email",
        "tags",
        "when",
      ]);
    }

    expect(
      validateElicitationContent(
        {
          type: "object",
          properties: {
            tags: {
              type: "array",
              minItems: 2,
              items: { type: "string", enum: ["a", "b", "c"] },
            },
          },
        },
        { tags: [] },
      ),
    ).toEqual({ valid: true, content: {} });

    expect(
      validateElicitationContent(
        {
          type: "object",
          properties: {
            tags: {
              type: "array",
              minItems: 2,
              items: { type: "string", enum: ["a", "b", "c"] },
            },
          },
        },
        { tags: ["a"] },
      ),
    ).toEqual({
      valid: false,
      fieldIssues: { tags: { code: "too_few_options", min: 2 } },
    });
  });

  it("preserves wire identifiers and validates JSON Schema lengths and formats", () => {
    const schema = mcpElicitationPayloadSchema.parse({
      v: 1,
      message: "Enter a character and a reference",
      requestedSchema: {
        type: "object",
        properties: {
          " label ": { type: "string", minLength: 1, maxLength: 1 },
          toString: { type: "boolean" },
          ref: { type: "string", format: "uri" },
          time: { type: "string", format: "date-time" },
        },
        required: [" label "],
      },
    }).requestedSchema;
    const content = {
      " label ": "😀",
      ref: "urn:isbn:9780140327243",
      time: "2026-12-07T12:00:00+08:00",
    };
    expect(validateElicitationContent(schema, content)).toEqual({
      valid: true,
      content,
    });
    expect(
      validateElicitationContent(schema, {
        ...content,
        " label ": "😀😀",
        time: "2026-01-01T12:00Z",
      }),
    ).toMatchObject({
      valid: false,
      fieldIssues: {
        " label ": { code: "string_too_long" },
        time: { code: "invalid_format" },
      },
    });
  });

  it("formats human-readable and machine-parseable messages for all response actions", () => {
    const accepted = formatElicitationIntentMessage({
      elicitationId: REQUEST_ID,
      title: GOOGLE_GMAIL_PAYLOAD.title,
      source: GOOGLE_GMAIL_PAYLOAD.source,
      action: "accept",
      content: { approval_choice: "ALLOW_ONCE" },
      requestedSchema: GOOGLE_GMAIL_PAYLOAD.requestedSchema,
    });
    expect(accepted).toContain(
      'Submitted response for "Use this data?": Allow once.',
    );
    expect(accepted).toContain(
      `{"elicitationId":"${REQUEST_ID}","action":"accept","content":{"approval_choice":"ALLOW_ONCE"}}`,
    );

    const declined = formatElicitationIntentMessage({
      elicitationId: REQUEST_ID,
      title: GOOGLE_GMAIL_PAYLOAD.title,
      source: GOOGLE_GMAIL_PAYLOAD.source,
      action: "decline",
      requestedSchema: GOOGLE_GMAIL_PAYLOAD.requestedSchema,
    });
    expect(declined).toContain('Declined "Use this data?".');
    expect(declined).toContain(
      `{"elicitationId":"${REQUEST_ID}","action":"decline"}`,
    );

    const canceled = formatElicitationIntentMessage({
      elicitationId: REQUEST_ID,
      title: GOOGLE_GMAIL_PAYLOAD.title,
      action: "cancel",
      requestedSchema: GOOGLE_GMAIL_PAYLOAD.requestedSchema,
    });
    expect(canceled).toContain('Canceled "Use this data?".');
    expect(canceled).toContain(
      `{"elicitationId":"${REQUEST_ID}","action":"cancel"}`,
    );

    const fenced = formatElicitationIntentMessage({
      elicitationId: REQUEST_ID,
      title: "Provide\nsnippet",
      action: "accept",
      content: { snippet: "line1\n```js\nalert(1)\n```" },
      requestedSchema: {
        type: "object",
        properties: {
          snippet: { type: "string", title: "Code\nsnippet" },
        },
      },
    });
    expect(fenced).toContain(
      'Submitted response for "Provide snippet": line1 ```js alert(1) ```.',
    );
    expect(fenced).toContain(
      '\n\n```json\n{"elicitationId":"75000000-0000-4000-8000-000000000001","action":"accept","content":{"snippet":"line1\\n```js\\nalert(1)\\n```"}}\n```',
    );
  });
});

describe("member tool callback receipts", () => {
  const target = { slug: "google-gmail-mcp", toolName: "create_draft" };

  it.each([true, false])(
    "recognizes only the original callback (refused=%s)",
    (refused) => {
      const message = toolCallbackMessage(target, REQUEST_ID, refused);
      expect(readToolCallback(message, REQUEST_ID)).toStrictEqual({
        ...target,
        refused,
      });
      expect(readToolCallback(message + " extra", REQUEST_ID)).toBeUndefined();
      expect(
        readToolCallback(message.replace("create_draft", "/other"), REQUEST_ID),
      ).toBeUndefined();
    },
  );

  it("does not attribute a continuation to another request", () => {
    const message = toolCallbackMessage(target, REQUEST_ID, false);
    expect(readToolCallback(message, THREAD_ID)).toBeUndefined();
  });
});

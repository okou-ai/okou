import { describe, expect, it } from "vitest";

import {
  BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
  BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH,
  BROWSER_USER_ACTION_MAX_REASON_LENGTH,
  BROWSER_USER_ACTION_MAX_TITLE_LENGTH,
  browserUserActionApplyRequestSchema,
  browserUserActionCreateRequestSchema,
  browserUserActionResponseSchema,
  browserUserActionsContract,
} from "./browser-user-actions";

const uuid = (digit: string) => {
  return `${digit.repeat(8)}-${digit.repeat(4)}-4${digit.repeat(3)}-8${digit.repeat(3)}-${digit.repeat(12)}`;
};

describe("Browser user-action contracts", () => {
  it("accepts a strict bounded input request", () => {
    expect(
      browserUserActionCreateRequestSchema.parse({
        kind: "input",
        title: "  Sign in to download invoices  ",
        reason: "  The website requires sign-in to access your invoices.  ",
        callbackPrompt: "Continue after the user supplies the code",
        pageTargetId: "page-target",
        fields: [
          {
            key: "code",
            label: "Verification code",
            fieldKind: "one_time_code",
            required: true,
            backendNodeId: 42,
          },
        ],
      }),
    ).toMatchObject({
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      fields: [{ key: "code" }],
    });
  });

  it("requires a bounded, nonblank title and reason", () => {
    const request = {
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      callbackPrompt: "Continue after input",
      pageTargetId: "page-target",
      fields: [
        {
          key: "code",
          label: "Verification code",
          fieldKind: "one_time_code",
          required: true,
          backendNodeId: 42,
        },
      ],
    };
    for (const invalid of [
      { title: undefined },
      { title: "" },
      { title: "   " },
      { title: "x".repeat(BROWSER_USER_ACTION_MAX_TITLE_LENGTH + 1) },
      { reason: undefined },
      { reason: "" },
      { reason: "   " },
      { reason: "x".repeat(BROWSER_USER_ACTION_MAX_REASON_LENGTH + 1) },
    ]) {
      expect(
        browserUserActionCreateRequestSchema.safeParse({
          ...request,
          ...invalid,
        }).success,
      ).toBe(false);
    }
  });

  it("reads historical responses without task context but validates supplied context", () => {
    const response = {
      kind: "input",
      requestToken: "vm0_browser_user_action_public-token",
      state: "pending",
      completedAt: null,
      threadId: uuid("2"),
      siteOrigin: "https://example.com",
      callbackIds: {
        success: { clientEventId: uuid("3"), chatThreadSortEventId: uuid("4") },
        cancellation: {
          clientEventId: uuid("5"),
          chatThreadSortEventId: uuid("6"),
        },
      },
      fields: [
        {
          key: "code",
          label: "Code",
          fieldKind: "one_time_code",
          required: true,
          control: { tagName: "INPUT", inputType: "text" },
        },
      ],
    };
    expect(browserUserActionResponseSchema.parse(response)).toStrictEqual(
      response,
    );
    for (const invalid of [
      { title: null },
      { title: " " },
      { title: "x".repeat(BROWSER_USER_ACTION_MAX_TITLE_LENGTH + 1) },
      { reason: null },
      { reason: " " },
      { reason: "x".repeat(BROWSER_USER_ACTION_MAX_REASON_LENGTH + 1) },
    ]) {
      expect(
        browserUserActionResponseSchema.safeParse({ ...response, ...invalid })
          .success,
      ).toBe(false);
    }
  });

  it("accepts indexed select choices and rejects duplicate indices or values in place of choices", () => {
    const choice = {
      key: "region",
      optionIndexes: [0, 2],
      optionSetFingerprint: "a".repeat(64),
    };
    expect(
      browserUserActionApplyRequestSchema.safeParse({ values: [choice] })
        .success,
    ).toBe(true);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [{ ...choice, optionIndexes: [2, 2] }],
      }).success,
    ).toBe(false);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [{ ...choice, value: "private-option-value" }],
      }).success,
    ).toBe(false);
  });

  it("accepts explicit checkbox booleans bound to observed state and rejects scalar or mixed shapes", () => {
    expect(
      browserUserActionCreateRequestSchema.parse({
        kind: "input",
        title: "Sign in to download invoices",
        reason: "The website requires sign-in to access your invoices.",
        callbackPrompt: "Confirm consent",
        pageTargetId: "page-target",
        fields: [
          {
            key: "consent",
            label: "Consent",
            fieldKind: "checkbox",
            required: false,
            backendNodeId: 42,
          },
        ],
      }).fields[0]?.fieldKind,
    ).toBe("checkbox");
    for (const checked of [true, false]) {
      expect(
        browserUserActionApplyRequestSchema.parse({
          values: [{ key: "consent", checked, observedChecked: true }],
        }).values[0],
      ).toMatchObject({ checked, observedChecked: true });
    }
    for (const invalid of [
      { key: "consent", checked: "false", observedChecked: true },
      { key: "consent", checked: false },
      { key: "consent", checked: false, observedChecked: false, value: "on" },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [invalid] })
          .success,
      ).toBe(false);
    }
  });

  it("accepts only bounded, explicit native range selections", () => {
    const base = { key: "level", observedValue: "0.4", value: "0.5" };
    expect(
      browserUserActionApplyRequestSchema.safeParse({ values: [base] }).success,
    ).toBe(true);
    for (const entry of [
      { ...base, observedValue: "" },
      { ...base, value: "" },
      { ...base, value: "1".repeat(129) },
      { ...base, extra: "private" },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [entry] })
          .success,
      ).toBe(false);
    }
  });

  it("accepts only explicit, canonical native color observations and choices", () => {
    const color = { key: "swatch", observedColor: "#123abc", value: "#00ff00" };
    expect(
      browserUserActionApplyRequestSchema.safeParse({ values: [color] })
        .success,
    ).toBe(true);
    // The generic {key,value} shape remains valid for text fields; the API
    // rejects it when the stored fieldKind is color.
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [{ key: "swatch", value: "#00ff00" }],
      }).success,
    ).toBe(true);
    for (const invalid of [
      { ...color, observedColor: "#123ABC" },
      { ...color, value: "#00ff0080" },
      { ...color, value: "color(display-p3 1 0 0)" },
      { ...color, value: "red" },
      { ...color, extra: "secret" },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [invalid] })
          .success,
      ).toBe(false);
    }
  });

  it("bounds native file selections and keeps content out of the persisted creation request", () => {
    const created = browserUserActionCreateRequestSchema.parse({
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      callbackPrompt: "Continue after selecting a file",
      pageTargetId: "page-target",
      fields: [
        {
          key: "document",
          label: "Document",
          fieldKind: "file",
          required: true,
          backendNodeId: 42,
        },
      ],
    });
    expect(JSON.stringify(created)).not.toContain("contentBase64");
    const base = { key: "document", observedFingerprint: "a".repeat(64) };
    const file = {
      name: "note.txt",
      type: "text/plain",
      size: 4,
    };
    for (const entry of [
      { ...base, operation: "replace", files: [file] },
      { ...base, operation: "keep", files: [] },
      { ...base, operation: "clear", files: [] },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [entry] })
          .success,
      ).toBe(true);
    }
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [
          {
            ...base,
            operation: "replace",
            files: [{ ...file, size: 10 * 1024 * 1024 }],
          },
        ],
      }).success,
    ).toBe(true);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [
          {
            ...base,
            operation: "replace",
            files: [
              { ...file, size: 5 * 1024 * 1024 + 1 },
              { ...file, size: 5 * 1024 * 1024 },
            ],
          },
        ],
      }).success,
    ).toBe(false);
    for (const entry of [
      { ...base, operation: "replace", files: [] },
      { ...base, operation: "keep", files: [file] },
      { ...base, operation: "replace", files: Array(4).fill(file) },
      {
        ...base,
        operation: "replace",
        files: [{ ...file, size: 10 * 1024 * 1024 + 1 }],
      },
      {
        ...base,
        operation: "replace",
        files: [{ ...file, contentBase64: "dGVzdA==" }],
      },
      { ...base, operation: "replace", files: [file], value: "fakepath" },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [entry] })
          .success,
      ).toBe(false);
    }
  });

  it("accepts a checksum-free Browser file prepare request and response", () => {
    const endpoint = browserUserActionsContract.prepareFileUpload;
    const input = { key: "document", index: 0, size: 4 };
    expect(endpoint.body.parse(input)).toStrictEqual(input);
    const output = { uploadUrl: "https://uploads.example.test/file" };
    expect(endpoint.responses[200].parse(output)).toStrictEqual(output);
  });

  it("accepts a bounded radio index including explicit clear and rejects ambiguous scalar values", () => {
    const value = {
      key: "delivery",
      memberIndex: 1,
      observedSelectedIndex: 0,
      groupFingerprint: "b".repeat(64),
    };
    expect(
      browserUserActionApplyRequestSchema.parse({ values: [value] }).values[0],
    ).toMatchObject(value);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [{ ...value, memberIndex: -1 }],
      }).success,
    ).toBe(true);
    for (const bad of [
      { ...value, memberIndex: 16 },
      { ...value, observedSelectedIndex: -2 },
      { ...value, value: "same" },
      { key: "delivery", memberIndex: 1 },
    ]) {
      expect(
        browserUserActionApplyRequestSchema.safeParse({ values: [bad] })
          .success,
      ).toBe(false);
    }
  });

  it("accepts five native date/time response types and scalar HTML strings without timezone conversion", () => {
    const request = browserUserActionCreateRequestSchema.parse({
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      callbackPrompt: "Continue after date entry",
      pageTargetId: "page-target",
      fields: [
        {
          key: "arrival",
          label: "Arrival",
          fieldKind: "date_time",
          required: false,
          backendNodeId: 45,
        },
      ],
    });
    expect(request.fields[0]?.fieldKind).toBe("date_time");
    const base = {
      requestToken: "vm0_browser_user_action_public-token",
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      state: "pending",
      siteOrigin: "https://example.com",
      completedAt: null,
      threadId: uuid("2"),
      callbackIds: {
        success: { clientEventId: uuid("3"), chatThreadSortEventId: uuid("4") },
        cancellation: {
          clientEventId: uuid("5"),
          chatThreadSortEventId: uuid("6"),
        },
      },
    };
    for (const inputType of [
      "date",
      "time",
      "datetime-local",
      "month",
      "week",
    ]) {
      expect(
        browserUserActionResponseSchema.safeParse({
          ...base,
          fields: [
            {
              key: "arrival",
              label: "Arrival",
              fieldKind: "date_time",
              required: false,
              control: {
                tagName: "INPUT",
                inputType,
                siteRequired: false,
                min: "2025-01",
                max: "2030-12",
                step: "any",
              },
            },
          ],
        }).success,
      ).toBe(true);
    }
    expect(
      browserUserActionApplyRequestSchema.parse({
        values: [
          { key: "arrival", value: "2026-09-25T09:30" },
          { key: "optional", value: "" },
        ],
      }).values,
    ).toHaveLength(2);
  });

  it("keeps number values as strings and bounds observed constraints", () => {
    const request = browserUserActionCreateRequestSchema.parse({
      kind: "input",
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      callbackPrompt: "Continue after quantity entry",
      pageTargetId: "page-target",
      fields: [
        {
          key: "quantity",
          label: "Quantity",
          fieldKind: "number",
          required: false,
          backendNodeId: 45,
        },
      ],
    });
    expect(request.fields[0]?.fieldKind).toBe("number");
    expect(
      browserUserActionApplyRequestSchema.parse({
        values: [{ key: "quantity", value: "9007199254740993" }],
      }).values[0],
    ).toMatchObject({ value: "9007199254740993" });
    const field = {
      key: "quantity",
      label: "Quantity",
      fieldKind: "number",
      required: false,
      control: {
        tagName: "INPUT",
        inputType: "number",
        min: "0.5",
        max: "100",
        step: "any",
      },
    };
    expect(
      browserUserActionResponseSchema.safeParse({
        requestToken: "vm0_browser_user_action_public-token",
        kind: "input",
        title: "Sign in to download invoices",
        reason: "The website requires sign-in to access your invoices.",
        state: "pending",
        siteOrigin: "https://example.com",
        completedAt: null,
        threadId: uuid("2"),
        callbackIds: {
          success: {
            clientEventId: uuid("3"),
            chatThreadSortEventId: uuid("4"),
          },
          cancellation: {
            clientEventId: uuid("5"),
            chatThreadSortEventId: uuid("6"),
          },
        },
        fields: [field],
      }).success,
    ).toBe(true);
    expect(
      browserUserActionResponseSchema.safeParse({
        requestToken: "vm0_browser_user_action_public-token",
        kind: "input",
        title: "Sign in to download invoices",
        reason: "The website requires sign-in to access your invoices.",
        state: "pending",
        siteOrigin: "https://example.com",
        completedAt: null,
        threadId: uuid("2"),
        callbackIds: {
          success: {
            clientEventId: uuid("3"),
            chatThreadSortEventId: uuid("4"),
          },
          cancellation: {
            clientEventId: uuid("5"),
            chatThreadSortEventId: uuid("6"),
          },
        },
        fields: [
          {
            ...field,
            control: {
              ...field.control,
              step: "x".repeat(
                BROWSER_USER_ACTION_MAX_NUMBER_CONSTRAINT_LENGTH + 1,
              ),
            },
          },
        ],
      }).success,
    ).toBe(false);
  });

  it("counts distinct controls across single and grouped fields", () => {
    const field = {
      key: "pair",
      label: "Pair",
      fieldKind: "text",
      required: true,
    };
    const request = {
      kind: "input",
      title: "Enter code",
      reason: "Complete verification",
      callbackPrompt: "Continue",
      pageTargetId: "page",
    };
    const single = { ...field, key: "other", backendNodeId: 8 };
    const parse = (backendNodeIds: number[]) => {
      return browserUserActionCreateRequestSchema.safeParse({
        ...request,
        fields: [{ ...field, backendNodeIds }, single],
      }).success;
    };
    expect(parse([1, 2, 3, 4, 5, 6, 7])).toBe(true);
    expect(parse([1, 2, 3, 4, 5, 6, 7, 9])).toBe(false);
    expect(parse([1, 8])).toBe(false);
    expect(parse([1, 1])).toBe(false);
  });

  it("rejects duplicate field and submitted-value keys", () => {
    const field = {
      key: "username",
      label: "Username",
      fieldKind: "username" as const,
      required: true,
      backendNodeId: 42,
    };
    expect(
      browserUserActionCreateRequestSchema.safeParse({
        kind: "input",
        title: "Sign in to download invoices",
        reason: "The website requires sign-in to access your invoices.",
        callbackPrompt: "Enter credentials",
        pageTargetId: "page-target",
        fields: [field, field],
      }).success,
    ).toBe(false);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [
          { key: "username", value: "one" },
          { key: "username", value: "two" },
        ],
      }).success,
    ).toBe(false);
  });

  it("rejects unknown properties and oversized values", () => {
    expect(
      browserUserActionCreateRequestSchema.safeParse({
        kind: "input",
        title: "Sign in to download invoices",
        reason: "The website requires sign-in to access your invoices.",
        callbackPrompt: "Finish verification",
        pageTargetId: "page-target",
        fields: [
          {
            key: "code",
            label: "Code",
            fieldKind: "one_time_code",
            required: true,
            backendNodeId: 42,
          },
        ],
        selector: "#must-not-be-accepted",
      }).success,
    ).toBe(false);
    expect(
      browserUserActionApplyRequestSchema.safeParse({
        values: [
          {
            key: "password",
            value: "x".repeat(BROWSER_USER_ACTION_MAX_VALUE_LENGTH + 1),
          },
        ],
      }).success,
    ).toBe(false);
  });

  it("keeps exact target and value data out of public responses", () => {
    const safe = {
      requestToken: "vm0_browser_user_action_public-token",
      kind: "input" as const,
      title: "Sign in to download invoices",
      reason: "The website requires sign-in to access your invoices.",
      state: "pending" as const,
      siteOrigin: "https://example.com",
      completedAt: null,
      threadId: uuid("2"),
      callbackIds: {
        success: {
          clientEventId: uuid("3"),
          chatThreadSortEventId: uuid("4"),
        },
        cancellation: {
          clientEventId: uuid("5"),
          chatThreadSortEventId: uuid("6"),
        },
      },
      fields: [
        {
          key: "password",
          label: "Password",
          fieldKind: "password" as const,
          required: true,
          control: {
            tagName: "INPUT" as const,
            inputType: "password" as const,
          },
        },
      ],
    };
    expect(browserUserActionResponseSchema.parse(safe)).toStrictEqual(safe);
    expect(
      browserUserActionResponseSchema.parse({
        ...safe,
        state: "succeeded",
        completedAt: "2026-09-23T05:00:00.000Z",
        callbackDelivered: true,
      }).callbackDelivered,
    ).toBe(true);
    expect(
      browserUserActionResponseSchema.safeParse({
        ...safe,
        fields: [
          {
            key: "level",
            label: "Level",
            fieldKind: "range" as const,
            required: false,
            control: {
              tagName: "INPUT" as const,
              inputType: "range" as const,
              rangeValue: "0.333333333333333",
              rangeStepBase: "0",
              max: "1",
              step: "0.3333333333333333",
            },
          },
        ],
      }).success,
    ).toBe(true);
    for (const badBase of ["", "1".repeat(129)]) {
      expect(
        browserUserActionResponseSchema.safeParse({
          ...safe,
          fields: [
            {
              key: "level",
              label: "Level",
              fieldKind: "range" as const,
              required: false,
              control: {
                tagName: "INPUT" as const,
                inputType: "range" as const,
                rangeValue: "0.333333333333333",
                rangeStepBase: badBase,
              },
            },
          ],
        }).success,
      ).toBe(false);
    }
    expect(
      browserUserActionResponseSchema.safeParse({
        ...safe,
        pageTargetId: "target",
        value: "secret",
        fields: [{ ...safe.fields[0], backendNodeId: 42 }],
      }).success,
    ).toBe(false);
  });
});

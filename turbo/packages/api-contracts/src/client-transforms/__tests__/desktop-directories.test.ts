import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import { CLIENT_TYPE_DESKTOP } from "../../contracts/client-headers";
import { desktopDirectoryCommandTransforms } from "../desktop-directories";
import { selectClientResponseTransforms } from "../select";

// Pre-directory-listing `command.kind` enum in the Desktop `commands/next`
// 200 response contract. Installed Desktop builds prior to the
// `directories.list` release never advertise the capability and do not declare
// `directories.list` in their baseline contract.
const previousCommandClaimJsonSchema: core.JSONSchema.JSONSchema = {
  $schema: "https://json-schema.org/draft/2020-12/schema",
  anyOf: [
    {
      additionalProperties: false,
      properties: { status: { const: "idle", type: "string" } },
      required: ["status"],
      type: "object",
    },
    {
      additionalProperties: false,
      properties: {
        command: {
          additionalProperties: false,
          properties: {
            claimedAt: { type: ["string", "null"] },
            completedAt: { type: ["string", "null"] },
            createdAt: { type: "string" },
            hostId: { type: ["string", "null"] },
            hostName: { type: ["string", "null"] },
            id: { type: "string" },
            kind: {
              enum: [
                "apps.list",
                "app.state",
                "app.open",
                "element.click",
                "element.scroll",
                "element.set_value",
                "element.perform_action",
                "keyboard.type_text",
                "keyboard.press_key",
                "shell.cmd",
                "shell.list",
                "shell.status",
                "shell.close",
              ],
              type: "string",
            },
            payload: { additionalProperties: {}, type: "object" },
            status: {
              enum: ["queued", "running", "succeeded", "failed"],
              type: "string",
            },
            timeoutMs: { type: ["integer", "null"] },
          },
          required: [
            "id",
            "kind",
            "status",
            "hostId",
            "hostName",
            "payload",
            "timeoutMs",
            "createdAt",
            "claimedAt",
            "completedAt",
          ],
          type: "object",
        },
        status: { const: "command", type: "string" },
      },
      required: ["status", "command"],
      type: "object",
    },
  ],
};
const previousCommandClaimSchema = fromJSONSchema(
  previousCommandClaimJsonSchema,
);

const currentDirectoryClaimBody = {
  status: "command" as const,
  command: {
    id: "00000000-0000-4000-8000-000000000001",
    kind: "directories.list" as const,
    status: "running" as const,
    hostId: "00000000-0000-4000-8000-000000000002",
    hostName: "Ethan's MacBook Air",
    payload: { path: "~" },
    timeoutMs: 15_000,
    createdAt: "2026-12-07T00:00:00.000Z",
    claimedAt: "2026-12-07T00:00:00.100Z",
    completedAt: null,
  },
};

describe("desktop directory command claim transform", () => {
  it("documents that directories.list breaks the previous Desktop command kind enum", () => {
    expect(
      previousCommandClaimSchema.safeParse(currentDirectoryClaimBody).success,
    ).toBe(false);
  });

  it("fails closed if a directories.list claim ever reaches a <= 0.59.0 Desktop build", () => {
    const [transform, ...rest] = selectClientResponseTransforms({
      transforms: desktopDirectoryCommandTransforms,
      client: CLIENT_TYPE_DESKTOP,
      version: "0.59.0",
      method: "POST",
      path: "/api/computer-use/hosts/:hostId/commands/next",
      status: 200,
    });

    expect(rest).toStrictEqual([]);
    expect(() => {
      return transform?.transform(currentDirectoryClaimBody);
    }).toThrow("Directory listing claims require");
  });

  it("passes existing command kinds and idle responses through unchanged for <= 0.59.0 and skips newer Desktop builds", () => {
    const [transform] = selectClientResponseTransforms({
      transforms: desktopDirectoryCommandTransforms,
      client: CLIENT_TYPE_DESKTOP,
      version: "0.59.0",
      method: "POST",
      path: "/api/computer-use/hosts/:hostId/commands/next",
      status: 200,
    });
    const appsListBody = {
      ...currentDirectoryClaimBody,
      command: {
        ...currentDirectoryClaimBody.command,
        kind: "apps.list" as const,
        payload: {},
      },
    };

    expect(
      previousCommandClaimSchema.parse(transform?.transform(appsListBody)),
    ).toStrictEqual(appsListBody);
    expect(
      previousCommandClaimSchema.parse(
        transform?.transform({ status: "idle" }),
      ),
    ).toStrictEqual({ status: "idle" });
    expect(
      selectClientResponseTransforms({
        transforms: desktopDirectoryCommandTransforms,
        client: CLIENT_TYPE_DESKTOP,
        version: "0.59.1",
        method: "POST",
        path: "/api/computer-use/hosts/:hostId/commands/next",
        status: 200,
      }),
    ).toStrictEqual([]);
    expect(
      selectClientResponseTransforms({
        transforms: desktopDirectoryCommandTransforms,
        client: CLIENT_TYPE_DESKTOP,
        version: "0.60.0",
        method: "POST",
        path: "/api/computer-use/hosts/:hostId/commands/next",
        status: 200,
      }),
    ).toStrictEqual([]);
  });
});

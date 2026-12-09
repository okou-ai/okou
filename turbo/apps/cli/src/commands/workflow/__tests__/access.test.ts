import { afterEach, beforeEach, expect, test, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { workflowCommand } from "../index";
import { accessCommand } from "../access";

const ID = "22222222-2222-4222-8222-222222222222";
const PRIVATE = "33333333-3333-4333-8333-333333333333";
const output = vi.spyOn(console, "log").mockImplementation(() => {});
const errors = vi.spyOn(console, "error").mockImplementation(() => {});
vi.spyOn(process, "exit").mockImplementation(() => {
  throw new Error("command failed");
});

beforeEach(() => {
  accessCommand.setOptionValue("json", false);
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_TOKEN", "test-okou-token");
});
afterEach(() => {
  output.mockClear();
  errors.mockClear();
  vi.unstubAllEnvs();
});

test("reads access with the shared API and prints permissions as JSON", async () => {
  server.use(
    http.get(`*/api/workflows/${ID}/access`, () => {
      return HttpResponse.json({
        visibility: "organization",
        organizationRole: "editor",
        canEdit: true,
        canManage: false,
      });
    }),
  );
  await workflowCommand.parseAsync(["node", "okou", "access", ID, "--json"]);
  expect(JSON.parse(String(output.mock.calls[0]?.[0]))).toStrictEqual({
    workflowId: ID,
    visibility: "organization",
    organizationRole: "editor",
    canEdit: true,
    canManage: false,
  });
});

test.each([
  ["private", "private", "viewer", "Only me"],
  ["viewer", "organization", "viewer", "Workspace · Can view"],
  ["editor", "organization", "editor", "Workspace · Can edit"],
] as const)(
  "sets %s access in one operation",
  async (requested, visibility, organizationRole, label) => {
    server.use(
      http.patch(`*/api/workflows/${ID}/access`, async ({ request }) => {
        expect(await request.json()).toStrictEqual({
          visibility,
          organizationRole,
        });
        return HttpResponse.json({
          visibility,
          organizationRole,
          canEdit: true,
          canManage: true,
        });
      }),
    );
    await workflowCommand.parseAsync(["node", "okou", "access", ID, requested]);
    expect(output.mock.calls.flat().join("\n")).toContain(
      `Workflow access: ${label}`,
    );
  },
);

test("reads the caller's private override when its name also matches a shared workflow", async () => {
  server.use(
    http.get("*/api/workflows", () => {
      return HttpResponse.json([
        {
          id: ID,
          name: "weekly-review",
          visibility: "public",
          ownerUserId: "another-member",
          official: null,
        },
        {
          id: PRIVATE,
          name: "weekly-review",
          visibility: "private",
          ownerUserId: "caller",
          official: null,
        },
      ]);
    }),
    http.get(`*/api/workflows/${PRIVATE}/access`, () => {
      return HttpResponse.json({
        visibility: "private",
        organizationRole: "viewer",
        canEdit: true,
        canManage: true,
      });
    }),
  );
  await workflowCommand.parseAsync([
    "node",
    "okou",
    "access",
    "weekly-review",
    "--json",
  ]);
  expect(JSON.parse(String(output.mock.calls[0]?.[0]))).toMatchObject({
    workflowId: PRIVATE,
    visibility: "private",
    organizationRole: "viewer",
  });
});

test("reports the shared feature-switch denial without falling back to legacy publication", async () => {
  server.use(
    http.patch(`*/api/workflows/${ID}/access`, () => {
      return HttpResponse.json(
        {
          error: {
            code: "FORBIDDEN",
            message: "Workflow sharing roles are not available",
          },
        },
        { status: 403 },
      );
    }),
  );
  await expect(
    workflowCommand.parseAsync(["node", "okou", "access", ID, "editor"]),
  ).rejects.toThrow("command failed");
  expect(errors.mock.calls.flat().join("\n")).toContain(
    "Workflow sharing roles are not available",
  );
});

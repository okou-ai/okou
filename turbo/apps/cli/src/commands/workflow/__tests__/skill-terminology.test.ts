import { http, HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { testContext } from "../../../test/cli-context";

vi.hoisted(() => {
  vi.stubEnv("OKOU_WORKFLOW_AS_SKILLS", "1");
});

const context = testContext();
const id = "22222222-2222-4222-8222-222222222222";

test("teaches Skills and Automations while keeping the workflow command", async () => {
  const guide = await context.runCli(["workflow", "guide"]);
  expect(guide.code).toBe(0);
  expect(guide.stdout).toContain(
    "A Skill defines what to do. An Automation defines when to run it.",
  );
  expect(guide.stdout).toContain("A private Skill takes precedence");
  expect(guide.stdout).toContain("okou workflow automation list <workflow>");
  expect(guide.stdout).toContain("--recap-file");
  const help = await context.runCli(["--help"]);
  expect(help.stdout).toContain("Manage Skills");
  expect(help.stdout).toContain("okou workflow --help");
  const intro = await context.runCli(["intro"]);
  expect(intro.stdout).toContain("Skills and Automations");
});

test("keeps user text intact when saving a Skill and printing its next command", async () => {
  const name = "workflow-review";
  const displayName = "Workflow review";
  const instruction = "Check the GitHub Actions workflow.";
  context.use(
    http.post("*/api/workflows", async ({ request }) => {
      expect(await request.json()).toEqual({ name, displayName, instruction });
      return HttpResponse.json(
        { id, name, displayName, visibility: "private" },
        { status: 201 },
      );
    }),
  );
  const result = await context.runCli([
    "workflow",
    "create",
    name,
    "--display-name",
    displayName,
    "--instruction",
    instruction,
  ]);
  expect(result.code).toBe(0);
  expect(result.stdout).toContain('Skill "workflow-review" created');
  expect(result.stdout).toContain("Display Name: Workflow review");
  expect(result.stdout).toContain(`okou workflow view ${id}`);
});

test("keeps a missing Skill's original slug in the lookup error", async () => {
  context.use(
    http.get("*/api/workflows", () => {
      return HttpResponse.json([]);
    }),
  );
  const result = await context.runCli(["workflow", "view", "workflow-review"]);
  expect(result.code).toBe(1);
  expect(result.stderr).toContain('Skill not found: "workflow-review"');
});

test("preserves workflowId in access JSON", async () => {
  const access = {
    visibility: "private",
    organizationRole: "viewer",
    canManage: true,
    canEdit: true,
  };
  context.use(
    http.get(`*/api/workflows/${id}/access`, () => {
      return HttpResponse.json(access);
    }),
  );
  const result = await context.runCli(["workflow", "access", id, "--json"]);
  expect(result.code).toBe(0);
  expect(JSON.parse(result.stdout)).toStrictEqual({
    workflowId: id,
    ...access,
  });
});

test("labels the Skill and leaves a GitHub workflow filter unchanged", async () => {
  context.use(
    http.post(`*/api/workflows/${id}/automations`, async ({ request }) => {
      const eventConfig = {
        provider: "github",
        event: "workflow_run_completed",
        filters: { workflows: ["Release Workflow"] },
      };
      const event = {
        kind: "event",
        eventType: "github-workflow-run-completed",
        eventConfig,
      };
      expect(await request.json()).toEqual(event);
      return HttpResponse.json(
        {
          ...event,
          id: "33333333-3333-4333-8333-333333333333",
          enabled: true,
          ownerUserId: "alice",
          chatThreadId: null,
          lastRunAt: null,
          nextRunAt: null,
        },
        { status: 201 },
      );
    }),
  );
  const result = await context.runCli([
    "workflow",
    "automation",
    "add",
    id,
    "github-workflow-run-completed",
    "--workflow",
    "Release Workflow",
  ]);
  expect(result.code).toBe(0);
  expect(result.stdout).toContain(`Automation added to Skill "${id}"`);
  expect(result.stdout).toMatch(new RegExp(`^Skill:\\s+${id}$`, "m"));
  expect(result.stdout).toContain("GitHub workflow completed");
  expect(result.stdout).toContain("Release Workflow");
  expect(result.stdout).toContain(`okou workflow edit ${id}`);
});

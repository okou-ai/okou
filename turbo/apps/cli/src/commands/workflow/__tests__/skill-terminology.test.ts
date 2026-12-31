import { http, HttpResponse } from "msw";
import { expect, test, vi } from "vitest";
import { testContext } from "../../../test/cli-context";

vi.hoisted(() => {
  vi.stubEnv("OKOU_WORKFLOW_AS_SKILLS", "1");
});

const context = testContext();
const id = "22222222-2222-4222-8222-222222222222";

test("teaches the skill command and accepts the previous guide spelling", async () => {
  const guide = await context.runCli(["skill", "guide"]);
  expect(guide.code).toBe(0);
  expect(guide.stdout).toContain(
    "A Skill defines what to do. An Automation defines when to run it.",
  );
  expect(guide.stdout).toContain("A private Skill takes precedence");
  expect(guide.stdout).toContain("okou skill automation list <skill>");
  expect(guide.stdout).toContain("--recap-file");
  const help = await context.runCli(["--help"]);
  expect(help.stdout).toContain("Manage Skills");
  expect(help.stdout).toContain("okou skill --help");
  const legacy = await context.runCli(["workflow", "guide"]);
  expect(legacy.stdout).toBe(guide.stdout);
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
    "skill",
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
  expect(result.stdout).toContain(`okou skill view ${id}`);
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

test("reports skillId for skill access and preserves workflowId for existing callers", async () => {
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
  const skill = await context.runCli(["skill", "access", id, "--json"]);
  expect(skill.code).toBe(0);
  expect(JSON.parse(skill.stdout)).toStrictEqual({ skillId: id, ...access });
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
    "skill",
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
  expect(result.stdout).toContain(`okou skill edit ${id}`);
});

test("shows the same schedule with an identity that old and new checks can verify", async () => {
  const automation = {
    id: "33333333-3333-4333-8333-333333333333",
    kind: "schedule",
    ownerUserId: "alice",
    enabled: true,
    chatThreadId: null,
    nextRunAt: null,
    lastRunAt: null,
    schedule: { type: "cron", cronExpression: "0 9 * * *", timezone: "UTC" },
    scheduleSummary: "0 9 * * * (UTC)",
  };
  const workflow = {
    id,
    name: "workflow-review",
    visibility: "private",
    ownerUserId: "alice",
  };
  context.use(
    http.get(`*/api/workflow-automations/${automation.id}`, () => {
      return HttpResponse.json(automation);
    }),
    http.get("*/api/workflow-automations", () => {
      return HttpResponse.json([{ workflow, automation }]);
    }),
  );
  const legacy = await context.runCli([
    "workflow",
    "trigger",
    "show",
    automation.id,
  ]);
  expect(legacy.code).toBe(0);
  expect(legacy.stdout).toMatch(/^Workflow:\s+workflow-review$/m);
  const args = ["skill", "automation", "show", automation.id];
  const result = await context.runCli(args);
  expect(result.code).toBe(0);
  expect(result.stdout).toMatch(/^Skill:\s+workflow-review$/m);
  const json = await context.runCli([...args, "--json"]);
  expect(JSON.parse(json.stdout)).toStrictEqual({
    id: automation.id,
    kind: "schedule",
    enabled: true,
    chatThreadId: null,
    ownerUserId: "alice",
    skillId: id,
    skillName: "workflow-review",
  });
});

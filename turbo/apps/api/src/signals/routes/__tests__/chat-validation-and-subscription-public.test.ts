import { randomUUID } from "node:crypto";

import type { UserMessageInputPart } from "@okouai/api-contracts/contracts/chat-threads";
import {
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { runModelsRoutes } from "../run-models";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { credentials as codexCredentials } from "./helpers/codex-reset-credit-expiry";
import { publicPlanLifecycle } from "./helpers/public-plan-lifecycle";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);

const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });
const PLAYFUL_LAUNCH_ID = "template:html-ppt-playful-launch";

const app = setupApp({
  context,
  routes: [
    ...meModelProvidersUpsertRoutes,
    ...meModelProvidersDeleteRoutes,
    ...runModelsRoutes,
  ],
});
const providersMain = app(personalModelProvidersMainContract);
const providersByType = app(personalModelProvidersByTypeContract);
const runModels = app(runModelsMainContract);

function signIn(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return SESSION;
}

describe("Chat template validation and personal subscription admission", () => {
  it("chat-events-attachments-029 rejects unknown or unavailable generation template selections", async () => {
    const actor = bdd.user();
    const thread = await chat.createThread(actor, {
      title: "Template validation",
    });

    const cases: readonly {
      readonly parts: UserMessageInputPart[];
      readonly expectedMessage: string;
    }[] = [
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Missing deck",
            template: {
              type: "presentation",
              selection: { templateId: "template:unknown-presentation" },
            },
          },
        ],
        expectedMessage: "Unknown generation template",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Bad color system",
            template: {
              type: "presentation",
              selection: {
                templateId: PLAYFUL_LAUNCH_ID,
                colorSystemId: "unknown-color-system",
              },
            },
          },
        ],
        expectedMessage: "Unknown generation template color system",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Missing workflow",
            template: {
              type: "workflow",
              selection: { workflowTemplateId: "unknown-workflow-template" },
            },
          },
        ],
        expectedMessage: "Unknown workflow template",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Missing website",
            template: {
              type: "website",
              selection: { websiteTemplateId: "unknown-website-template" },
            },
          },
        ],
        expectedMessage: "Unknown website template",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Missing document",
            template: {
              type: "document",
              selection: { documentTemplateId: "unknown-document-template" },
            },
          },
        ],
        expectedMessage: "Unknown document template",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Solar Veil",
            template: {
              type: "illustration",
              selection: {
                illustrationStyleId: "social-image:solar-veil",
              },
            },
          },
        ],
        expectedMessage: "Categorized image templates are unavailable",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Solar Veil",
            template: {
              type: "illustration",
              selection: {
                illustrationStyleId: "social-image:solar-veil:X:header",
              },
            },
          },
        ],
        expectedMessage: "Categorized image templates are unavailable",
      },
      {
        parts: [
          {
            type: "template",
            titleSnapshot: "Software · Folio",
            template: {
              type: "illustration",
              selection: {
                illustrationStyleId: "brand-guide:folio",
              },
            },
          },
        ],
        expectedMessage: "Categorized image templates are unavailable",
      },
    ];

    const responses = await Promise.all(
      cases.map((entry) => {
        return chat.requestSendEvent(
          actor,
          {
            threadId: thread.id,
            prompt: "Generate from template",
            clientEventId: randomUUID(),
            userMessage: { version: 1, parts: entry.parts },
          },
          [400],
        );
      }),
    );
    for (const [index, entry] of cases.entries()) {
      const response = responses[index];
      expect(response?.status).toBe(400);
      if (response?.status === 400) {
        expect(response.body.error.message).toContain(entry.expectedMessage);
      }
    }

    const events = await readProjectedChatEvents(context, {
      threadId: thread.id,
      headers: signIn(actor),
    });
    expect(events).toStrictEqual([]);
  });

  it("personal-subscription-run-identity-032 requires the configured claude-code-oauth-token subscription", async () => {
    const actor = bdd.user();
    await publicPlanLifecycle(context, actor, "pro").update("active");
    mockClaudeCodeTokenEndpoint();
    await accept(
      providersMain.upsert({
        headers: signIn(actor),
        body: {
          type: "claude-code-oauth-token",
          secret: "bdd-personal-claude-token",
        },
      }),
      [201],
    );
    await runs.updateUserModelPreference(actor, "claude-sonnet-5-5");
    await accept(
      providersByType.delete({
        headers: signIn(actor),
        params: { type: "claude-code-oauth-token" },
      }),
      [204],
    );

    const sent = await chat.requestSendEvent(
      actor,
      {
        prompt: "Run with removed Claude subscription",
        model: "claude-sonnet-5-5",
        clientEventId: randomUUID(),
      },
      [201],
    );
    await flushApiTasksForTest();

    expect(sent.status).toBe(201);
    if (sent.status !== 201) {
      throw new Error("Expected chat event send to return 201");
    }

    const [events, models] = await Promise.all([
      readProjectedChatEvents(context, {
        threadId: sent.body.threadId,
        headers: signIn(actor),
      }),
      accept(runModels.list({ headers: signIn(actor) }), [200]),
    ]);
    expect(
      events.some((event) => {
        return event.runId !== undefined;
      }),
    ).toBeFalsy();
    expect(
      events.some((event) => {
        return (
          event.eventType === "input.rejected" &&
          JSON.stringify(event).includes("conflict")
        );
      }),
    ).toBeTruthy();
    expect(
      events.some((event) => {
        return (
          event.eventType === "output.error" &&
          JSON.stringify(event).toLowerCase().includes("subscription")
        );
      }),
    ).toBeTruthy();

    expect(
      models.body.models.map((entry) => {
        return entry.model;
      }),
    ).toStrictEqual(["auto"]);
  });

  it("personal-subscription-run-identity-033 requires the configured codex-oauth-token subscription", async () => {
    const actor = bdd.user();
    await publicPlanLifecycle(context, actor, "pro").update("active");
    server.use(
      http.get("https://chatgpt.com/backend-api/wham/usage", () => {
        return HttpResponse.json({ plan_type: "pro" });
      }),
    );
    await accept(
      providersMain.upsert({
        headers: signIn(actor),
        body: {
          type: "codex-oauth-token",
          authMethod: "auth_json",
          secrets: { CODEX_AUTH_JSON: codexCredentials().raw },
        },
      }),
      [201],
    );
    await runs.updateUserModelPreference(actor, "gpt-6-astra");
    await accept(
      providersByType.delete({
        headers: signIn(actor),
        params: { type: "codex-oauth-token" },
      }),
      [204],
    );

    const sent = await chat.requestSendEvent(
      actor,
      {
        prompt: "Run with removed Codex subscription",
        model: "gpt-6-astra",
        clientEventId: randomUUID(),
      },
      [201],
    );
    await flushApiTasksForTest();

    expect(sent.status).toBe(201);
    if (sent.status !== 201) {
      throw new Error("Expected chat event send to return 201");
    }

    const [events, models] = await Promise.all([
      readProjectedChatEvents(context, {
        threadId: sent.body.threadId,
        headers: signIn(actor),
      }),
      accept(runModels.list({ headers: signIn(actor) }), [200]),
    ]);
    expect(
      events.some((event) => {
        return event.runId !== undefined;
      }),
    ).toBeFalsy();
    expect(
      events.some((event) => {
        return (
          event.eventType === "input.rejected" &&
          JSON.stringify(event).includes("conflict")
        );
      }),
    ).toBeTruthy();
    expect(
      events.some((event) => {
        return (
          event.eventType === "output.error" &&
          JSON.stringify(event).toLowerCase().includes("subscription")
        );
      }),
    ).toBeTruthy();

    expect(
      models.body.models.map((entry) => {
        return entry.model;
      }),
    ).toStrictEqual(["auto"]);
  });
});

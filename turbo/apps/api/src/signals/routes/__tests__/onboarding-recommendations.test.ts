import { startOAuth, completeOAuth } from "./helpers/connector-oauth-client";
import { randomUUID } from "node:crypto";
import { http, HttpResponse } from "msw";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { feedContract } from "@okouai/api-contracts/contracts/feed";
import {
  onboardingCompleteContract,
  onboardingDraftContract,
  onboardingRecommendationContract,
} from "@okouai/api-contracts/contracts/onboarding";
import { expect, test } from "vitest";
import { requestDeadline } from "../../../__tests__/deadline";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { builtinConnectorsRoutes } from "../connectors";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { feedRoutes } from "../feed";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { onboardingDraftRoutes } from "../onboarding-draft";
import { mockClerkUsers } from "./helpers/clerk-users";
import { onboardingRecommendationRoutes } from "../onboarding-recommendations";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockGitHubConnectorOAuth,
  mockGmailConnectorOAuth,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
} from "./helpers/api-bdd-connectors";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const recommendations = setupApp({
  context,
  routes: onboardingRecommendationRoutes,
})(onboardingRecommendationContract);
const oauthStart = setupApp({
  context,
  routes: builtinConnectorsRoutes,
})(builtinConnectorOauthStartContract);

function authHeaders() {
  return { authorization: "Bearer clerk-session" };
}

function expectedRecommendation() {
  return {
    kind: "task" as const,
    title: "Prepare replies to important client emails",
    outcome: "Draft replies for the client threads waiting on you.",
    prompt:
      "Review my recent client emails and draft replies to the important ones.",
  };
}

test("onboarding-recommendations-001 starts an owned job and shows its bounded status only to the owner", async () => {
  const orgId = `org_${randomUUID()}`;
  const ownerId = `user_${randomUUID()}`;
  const peerId = `user_${randomUUID()}`;
  const mocks = createRouteMocks(context);
  mocks.clerk.session(ownerId, orgId);

  const started = await accept(
    recommendations.start({
      headers: authHeaders(),
      body: { industry: "operations", locale: "en-US" },
    }),
    [202],
  );
  const owner = await accept(
    recommendations.get({
      headers: authHeaders(),
      params: { jobId: started.body.jobId },
    }),
    [200],
  );
  mocks.clerk.session(peerId, orgId, "org:member");
  const peer = await accept(
    recommendations.get({
      headers: authHeaders(),
      params: { jobId: started.body.jobId },
    }),
    [404],
  );

  expect(started.body).toStrictEqual({
    jobId: started.body.jobId,
    status: "pending",
  });
  expect(owner.body).toStrictEqual({
    jobId: started.body.jobId,
    status: expect.stringMatching(/^(pending|running|failed)$/),
  });
  expect(peer.body.error.code).toBe("NOT_FOUND");
  for (const response of [started, owner, peer]) {
    expect(response.headers.get("cache-control")).toBe("private, no-store");
  }
});

async function connect(
  actor: ApiTestUser,
  connectorSlug:
    | "gmail"
    | "github"
    | "google-drive"
    | "google-docs"
    | "google-sheets"
    | "google-calendar",
) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const started = await accept(
    startOAuth(context, ({ extraHeaders, completion }) => {
      return oauthStart.start({
        extraHeaders,
        headers: authHeaders(),
        params: { connectorSlug },
        body: { completion, authMethod: "oauth", account: { intent: "add" } },
      });
    }),
    [200],
  );
  const state = new URL(started.body.authorizationUrl).searchParams.get(
    "state",
  );
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  const result = await accept(
    completeOAuth(
      context,
      { kind: "builtin", connectorSlug: connectorSlug },
      { state, code: `code-${randomUUID()}` },
    ),
    [200],
  );
  expect(result.body.status).toBe("success");
}

function mockGmailInbox() {
  server.use(
    http.get(
      "https://gmail.googleapis.com/gmail/v1/users/me/labels/INBOX",
      () => {
        return HttpResponse.json({ messagesTotal: 120, messagesUnread: 7 });
      },
    ),
    http.get("https://gmail.googleapis.com/gmail/v1/users/me/messages", () => {
      return HttpResponse.json({ messages: [{ id: "message-1" }] });
    }),
    http.get(
      "https://gmail.googleapis.com/gmail/v1/users/me/messages/message-1",
      () => {
        return HttpResponse.json({
          id: "message-1",
          payload: {
            headers: [
              {
                name: "Subject",
                value:
                  "Reply to ceo@client.example.com about https://deals.example.com/q4",
              },
              { name: "From", value: "Client CEO <ceo@client.example.com>" },
            ],
          },
        });
      },
    ),
    http.get("https://api.github.com/user/repos", () => {
      return HttpResponse.json(
        { message: "Service unavailable" },
        { status: 503 },
      );
    }),
  );
}

interface CapturedModelRequest {
  routerMetadataHeader: string | null;
  body: unknown;
  raw: string;
}

const card = Object.freeze({
  title: "Group unread email by urgency",
  rationale: "Seven inbox messages are unread.",
  label: "Make a triage list",
  prompt:
    "Group my seven unread inbox messages by urgency and list the next step for each. Do not send anything.",
});

type ModelCard = Readonly<Record<keyof typeof card, string>>;

function mockRecommendationModel(
  forYou?: ModelCard,
  fields?: Record<string, unknown>,
) {
  const captured: { latest?: CapturedModelRequest } = {};
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const raw = await request.text();
      captured.latest = {
        routerMetadataHeader: request.headers.get("x-openrouter-metadata"),
        body: JSON.parse(raw),
        raw,
      };
      return openRouterTextResponse(
        JSON.stringify({ ...expectedRecommendation(), ...fields, forYou }),
      );
    }),
  );
  return captured;
}

async function runGmailWithFailingGithubRecommendation({
  mcpOnly = false,
  fields,
  forYou,
  suggestions = true,
}: {
  mcpOnly?: boolean;
  fields?: Record<string, unknown>;
  forYou?: ModelCard;
  suggestions?: boolean;
} = {}) {
  mockGmailConnectorOAuth();
  mockGitHubConnectorOAuth();
  const admin = createBddApi(context).user();
  await Promise.all([connect(admin, "gmail"), connect(admin, "github")]);
  mockGmailInbox();
  let mailboxReads = 0;
  await createConnectorBddApi(context).updateFeatureSwitches(admin, {
    _googleOAuthRemediation: mcpOnly,
  });
  if (mcpOnly) {
    server.use(
      http.get("https://gmail.googleapis.com/*", () => {
        mailboxReads++;
        return HttpResponse.error();
      }),
    );
  }
  const captured = mockRecommendationModel(forYou, fields);
  createRouteMocks(context).clerk.session(
    admin.userId,
    admin.orgId,
    admin.orgRole,
  );
  if (!suggestions) {
    await accept(
      feed.updateSources({
        headers: authHeaders(),
        body: { suggestions: false },
      }),
      [200],
    );
  }
  const started = await accept(
    recommendations.start({
      headers: authHeaders(),
      body: { industry: "operations", locale: "en-US" },
    }),
    [202],
  );
  return { admin, started, captured, mailboxReads };
}

test("onboarding-recommendations-002 (1/2) returns the completed recommendation when GitHub fails and Gmail succeeds", async () => {
  const { started } = await runGmailWithFailingGithubRecommendation();

  const read = await accept(
    recommendations.get({
      headers: authHeaders(),
      params: { jobId: started.body.jobId },
    }),
    [200],
  );

  expect(read.body).toStrictEqual({
    jobId: started.body.jobId,
    status: "completed",
    recommendation: expectedRecommendation(),
  });
});

async function readGeneratedRecommendation(fields: Record<string, unknown>) {
  const { admin, started } = await runGmailWithFailingGithubRecommendation({
    fields,
    forYou: card,
  });
  const { jobId } = started.body;
  const read = await accept(
    recommendations.get({ headers: authHeaders(), params: { jobId } }),
    [200],
  );
  return { admin, jobId, body: read.body };
}

test("preserves a workflow exactly at the recommendation field limits", async () => {
  const recommendation = {
    kind: "workflow",
    title: "📧".repeat(120),
    outcome: "信".repeat(240),
    prompt: "Review my inbox now.".repeat(50),
  };
  const { jobId, body } = await readGeneratedRecommendation(recommendation);
  expect(body).toStrictEqual({ jobId, status: "completed", recommendation });
});

test.each([
  { field: "title", limit: 120, character: "📧" },
  { field: "outcome", limit: 240, character: "信" },
])(
  "keeps the first task when the model exceeds the $field limit",
  async ({ field, limit, character }) => {
    const { jobId, body } = await readGeneratedRecommendation({
      [field]: character.repeat(limit + 1),
    });
    expect(body).toStrictEqual({
      jobId,
      status: "completed",
      recommendation: {
        ...expectedRecommendation(),
        [field]: character.repeat(limit - 1) + "…",
      },
    });
  },
);

test("shows a preview of the task when the model omits usable display text", async () => {
  const prompt = "Review my inbox. ".repeat(58).trim();
  const { jobId, body } = await readGeneratedRecommendation({
    title: "   ",
    outcome: null,
    prompt,
  });
  expect(body).toStrictEqual({
    jobId,
    status: "completed",
    recommendation: {
      kind: "task",
      title: "Review my inbox. ".repeat(7).trimEnd() + "…",
      prompt,
    },
  });
});

test("a task without an outcome keeps its title and delivers the complementary card on completion", async () => {
  const { admin, jobId, body } = await readGeneratedRecommendation({
    outcome: "   ",
  });
  const { kind, title, prompt } = expectedRecommendation();
  expect(body).toStrictEqual({
    jobId,
    status: "completed",
    recommendation: { kind, title, prompt },
  });
  await expect(finish(admin, jobId)).resolves.toMatchObject([
    { type: "suggestion", content: { title: card.title } },
  ]);
});

test.each([
  { reason: "unsupported kind", fields: { kind: "unsupported" } },
  { reason: "empty prompt", fields: { prompt: "   " } },
  { reason: "oversized prompt", fields: { prompt: "x".repeat(1001) } },
])(
  "fails the job for an $reason even with a valid card",
  async ({ fields }) => {
    const { jobId, body } = await readGeneratedRecommendation(fields);
    expect(body).toStrictEqual({ jobId, status: "failed" });
  },
);

test("onboarding-recommendations-002 (2/2) sends redacted Gmail context and unavailable GitHub status without credentials", async () => {
  const { captured } = await runGmailWithFailingGithubRecommendation();

  const model = captured.latest;
  if (!model) {
    throw new Error("Expected recommendation model request");
  }
  const wire = openRouterTextRequest(model.body);
  expect(model.routerMetadataHeader).toBeNull();
  expect(wire.model).toBe("@preset/okou-flash");
  expect(wire.provider).toMatchObject({ zdr: true, require_parameters: true });
  expect(wire.response_format?.type).toBe("json_schema");
  expect(wire.response_format?.json_schema.schema.required).toStrictEqual([
    "kind",
    "title",
    "outcome",
    "prompt",
    "forYou",
  ]);
  const system = wire.messages.find((message) => {
    return message.role === "system";
  });
  expect(system?.content).toContain("title 120, outcome 240, prompt 1000");
  expect(system?.content).toContain(
    "forYou.title 120, forYou.rationale 200, forYou.label 80, forYou.prompt 1000",
  );
  const userMessage = wire.messages.find((message) => {
    return message.role === "user";
  });
  const parsedPayload = JSON.parse(userMessage?.content ?? "null") as {
    readonly connectedContext?: readonly unknown[];
  };
  expect(parsedPayload.connectedContext).toHaveLength(2);
  expect(parsedPayload).toStrictEqual({
    industry: "operations",
    selectedPositioning: expect.objectContaining({
      name: "Business & operations",
    }),
    connectedContext: expect.arrayContaining([
      {
        sourceSlug: "github",
        facts: [],
        capabilities: expect.arrayContaining([expect.any(String)]),
      },
      {
        sourceSlug: "gmail",
        facts: [
          "Inbox contains 120 messages, with 7 unread.",
          "Recent email subject: Reply to [email] about [link] (from client.example.com)",
        ],
        capabilities: expect.arrayContaining([expect.any(String)]),
      },
    ]),
    unavailableSourceSlugs: ["github"],
  });
  for (const secret of [
    "gmail-access-token",
    "gmail-refresh-token",
    "github-access-",
    "ceo@client.example.com",
    "https://deals.example.com",
  ]) {
    expect(model.raw).not.toContain(secret);
  }
});

test("keeps Gmail capability hints without mailbox reads under remediation", async () => {
  const { mailboxReads, captured } =
    await runGmailWithFailingGithubRecommendation({ mcpOnly: true });
  expect(mailboxReads).toBe(0);
  expect(captured.latest?.raw).toContain("gmail");
  expect(captured.latest?.raw).not.toContain("Recent email subject");
});

test.each([true, false])(
  "onboarding samples upcoming events only outside Calendar remediation (%s)",
  async (enabled) => {
    const actor = createBddApi(context).user();
    mockGoogleDriveConnectorOAuth();
    await connect(actor, "google-calendar");
    await createConnectorBddApi(context).updateFeatureSwitches(actor, {
      _googleCalendarOAuthRemediation: enabled,
      _googleOAuthRemediation: !enabled,
    });
    let reads = 0;
    server.use(
      http.get(
        "https://www.googleapis.com/calendar/v3/calendars/primary/events",
        () => {
          reads++;
          return HttpResponse.json({
            items: [{ summary: "Planning session" }],
          });
        },
      ),
    );
    const captured = mockRecommendationModel({
      title: "Prepare for planning",
      rationale: "Review upcoming meetings.",
      label: "Prepare",
      prompt: "Draft an agenda for my next meeting.",
    });
    await accept(
      recommendations.start({
        headers: authHeaders(),
        body: { industry: "operations", locale: "en-US" },
      }),
      [202],
    );
    expect(reads).toBe(enabled ? 0 : 1);
    expect(
      captured.latest?.raw.includes("Upcoming event: Planning session"),
    ).toBe(!enabled);
  },
);

test.each([
  ["google-drive", true, true],
  ["google-drive", false, false],
  ["google-drive", false, true],
  ["google-docs", true, true],
  ["google-sheets", true, true],
] as const)(
  "%s only samples recent files when permitted (remediation at collection %s and completion %s)",
  async (slug, enabled, enabledAtCompletion) => {
    const actor = createBddApi(context).user();
    await createConnectorBddApi(context).updateFeatureSwitches(actor, {
      _googleOAuthRemediation: enabled,
    });
    mockGoogleDriveConnectorOAuth();
    await connect(actor, slug);
    let reads = 0;
    mockGoogleDriveFilesList(() => {
      reads++;
      return { status: 200, files: [{ id: "plan", name: "Launch plan" }] };
    });
    const suggestion = {
      title: "Outline the launch timeline",
      rationale: "Launch plan is a recent Drive file.",
      label: "Draft timeline",
      prompt: "List milestones and deadlines in the launch plan.",
    };
    const captured = mockRecommendationModel(suggestion);
    const started = await accept(
      recommendations.start({
        headers: authHeaders(),
        body: { industry: "operations", locale: "en-US" },
      }),
      [202],
    );
    expect(reads).toBe(enabled ? 0 : 1);
    if (enabled) {
      expect(captured.latest?.raw).not.toContain("Launch plan");
      expect(captured.latest?.raw).toContain(slug);
    } else {
      expect(captured.latest?.raw).toContain("Recent Drive item: Launch plan");
    }
    if (enabled !== enabledAtCompletion) {
      await createConnectorBddApi(context).updateFeatureSwitches(actor, {
        _googleOAuthRemediation: enabledAtCompletion,
      });
    }
    if (enabledAtCompletion) {
      const cards = await finish(actor, started.body.jobId);
      expect(JSON.stringify(cards)).not.toContain(suggestion.title);
      return;
    }
    await expect(finish(actor, started.body.jobId)).resolves.toMatchObject([
      { content: { title: suggestion.title } },
    ]);
  },
);

test.each(["connector", "model"])(
  "fails the job and notifies the owner when the deadline expires during the %s request",
  async (stage) => {
    mockGitHubConnectorOAuth();
    const owner = createBddApi(context).user();
    await connect(owner, "github");
    const deadline = requestDeadline(20_000);
    let timedOutRequest: AbortSignal | undefined;
    server.use(
      http.get("https://api.github.com/user/repos", ({ request }) => {
        if (stage === "connector") {
          timedOutRequest = request.signal;
          deadline.expire();
        }
        return HttpResponse.json([]);
      }),
      http.post(OPENROUTER_URL, ({ request }) => {
        if (stage === "model") {
          timedOutRequest = request.signal;
          deadline.expire();
        }
        return openRouterTextResponse(JSON.stringify(expectedRecommendation()));
      }),
    );

    const started = await deadline.run(() => {
      return accept(
        recommendations.start({
          headers: authHeaders(),
          body: { industry: "software", locale: "en-US" },
        }),
        [202],
      );
    });
    const { jobId } = started.body;
    const read = await accept(
      recommendations.get({ headers: authHeaders(), params: { jobId } }),
      [200],
    );
    expect(read.body).toStrictEqual({ jobId, status: "failed" });
    expect(timedOutRequest?.reason).toBe(deadline.timeout);
    expect(
      channelsPublishedTo(context.mocks, "onboardingRecommendationChanged"),
    ).toStrictEqual([`user-org:${owner.userId}:${owner.orgId}:member`]);
  },
);

const feed = setupApp({ context, routes: feedRoutes })(feedContract);
const complete = setupApp({ context, routes: onboardingCompleteRoutes })(
  onboardingCompleteContract,
);

async function listCards() {
  return (await accept(feed.list({ headers: authHeaders(), query: {} }), [200]))
    .body.items;
}

async function finish(
  actor: ApiTestUser,
  recommendationJobId: string | null,
  edited = "",
  format = false,
) {
  const startingPromptDraft = format
    ? edited + "\n\nPrepare a report."
    : edited;
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  mockClerkUsers(context, [{ id: actor.userId, createdAt: now() }]);
  const headers = authHeaders();
  if (recommendationJobId) {
    await accept(
      setupApp({ context, routes: onboardingDraftRoutes })(
        onboardingDraftContract,
      ).save({
        headers,
        body: {
          revision: null,
          step: "ready",
          answers: {
            industry: "operations",
            provider: null,
            experienced: false,
            recommendationJobId,
            recommendationStartedAt: now(),
            startingPromptDraft,
            startingPromptKey: startingPromptDraft
              ? `recommendation:${recommendationJobId}`
              : "",
            startingPromptOutput: format
              ? {
                  format: "report",
                  start: edited.length,
                  end: startingPromptDraft.length,
                }
              : null,
          },
        },
      }),
      [200],
    );
  }
  await accept(
    complete.complete({
      headers,
      body: recommendationJobId ? { industry: "operations" } : {},
    }),
    [200],
  );
  return await listCards();
}

test("keeps the complementary card private until completion and publishes only to the recommendation owner", async () => {
  const { admin, started, captured } =
    await runGmailWithFailingGithubRecommendation({ forYou: card });
  const { jobId } = started.body;
  const status = await accept(
    recommendations.get({
      headers: authHeaders(),
      params: { jobId },
    }),
    [200],
  );
  expect(status.body).toStrictEqual({
    jobId,
    status: "completed",
    recommendation: expectedRecommendation(),
  });
  expect(
    openRouterTextRequest(captured.latest?.body).response_format?.json_schema
      .schema.required,
  ).toContain("forYou");
  await expect(listCards()).resolves.toHaveLength(0);

  const peer = createBddApi(context).user({
    orgId: admin.orgId,
    orgRole: "org:member",
  });
  await expect(finish(peer, jobId)).resolves.toMatchObject([
    {
      content: { title: "Draft a handover template for a recurring task" },
    },
  ]);
  await expect(finish(admin, jobId)).resolves.toMatchObject([
    {
      type: "suggestion",
      content: {
        title: card.title,
        rationale: card.rationale,
        options: [
          {
            label: card.label,
            threadId: null,
            draft: { draftUserMessage: { parts: [{ text: card.prompt }] } },
          },
        ],
        customOption: {
          draft: {
            draftUserMessage: {
              parts: [{ type: "feedback", quote: card.rationale, note: [] }],
            },
          },
        },
      },
    },
  ]);
});

test("a feed opt-out keeps the model request focused on the first task and suppresses delivery", async () => {
  const { admin, started, captured } =
    await runGmailWithFailingGithubRecommendation({
      forYou: card,
      suggestions: false,
    });
  const { jobId } = started.body;
  const request = openRouterTextRequest(captured.latest?.body);
  expect(request.response_format?.json_schema.schema.required).toStrictEqual([
    "kind",
    "title",
    "outcome",
    "prompt",
  ]);
  const status = await accept(
    recommendations.get({ headers: authHeaders(), params: { jobId } }),
    [200],
  );
  expect(status.body).toStrictEqual({
    jobId,
    status: "completed",
    recommendation: expectedRecommendation(),
  });
  await expect(finish(admin, jobId)).resolves.toHaveLength(0);
});

test("drops a generated suggestion if the member revokes its source before completion", async () => {
  const { admin, started } = await runGmailWithFailingGithubRecommendation({
    forYou: card,
  });
  const account = await createConnectorBddApi(
    context,
  ).readDefaultBuiltinAccount(admin, "gmail");
  await accept(
    setupApp({ context, routes: chatConnectorAccessRoutes })(
      chatConnectorAccessContract,
    ).updateAccountPolicy({
      headers: authHeaders(),
      params: { connectionId: account.id },
      body: {
        target: { kind: "builtin", connectorSlug: "gmail" },
        policy: "deny",
      },
    }),
    [200],
  );
  await expect(finish(admin, started.body.jobId)).resolves.toMatchObject([
    {
      content: { title: "Draft a handover template for a recurring task" },
    },
  ]);
});

test.each(["generated", "edited", "formatted"])(
  "avoids repeating the %s first task",
  async (kind) => {
    const prompt =
      kind === "generated" ? expectedRecommendation().prompt : card.prompt;
    const { admin, started } = await runGmailWithFailingGithubRecommendation({
      forYou: { ...card, prompt },
    });
    await expect(
      finish(
        admin,
        started.body.jobId,
        kind === "generated" ? "" : card.prompt.toUpperCase(),
        kind === "formatted",
      ),
    ).resolves.toMatchObject([
      {
        content: { title: "Draft a handover template for a recurring task" },
      },
    ]);
  },
);

test("keeps the first task usable when the extra card is invalid", async () => {
  const { admin, started } = await runGmailWithFailingGithubRecommendation({
    forYou: { ...card, label: "" },
  });
  const { jobId } = started.body;
  const status = await accept(
    recommendations.get({
      headers: authHeaders(),
      params: { jobId },
    }),
    [200],
  );
  expect(status.body).toStrictEqual({
    jobId,
    status: "completed",
    recommendation: expectedRecommendation(),
  });
  await expect(finish(admin, jobId)).resolves.toMatchObject([
    {
      content: { title: "Draft a handover template for a recurring task" },
    },
  ]);
});

test("uses only a preset if the model returns a card without readable evidence", async () => {
  const { admin, started, mailboxReads } =
    await runGmailWithFailingGithubRecommendation({
      mcpOnly: true,
      forYou: card,
    });
  expect(mailboxReads).toBe(0);
  await expect(finish(admin, started.body.jobId)).resolves.toMatchObject([
    {
      content: { title: "Draft a handover template for a recurring task" },
    },
  ]);
});

test("suggests a tool-specific exercise without inferring activity from a connection alone", async () => {
  mockGitHubConnectorOAuth();
  const actor = createBddApi(context).user();
  await connect(actor, "github");
  await expect(finish(actor, null)).resolves.toMatchObject([
    {
      content: { title: "Design a five-minute weekly review for GitHub" },
    },
  ]);
});

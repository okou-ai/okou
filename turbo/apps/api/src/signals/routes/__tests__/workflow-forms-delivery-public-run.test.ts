import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { webhookGoogleFormsContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { webhooksGoogleFormsRoutes } from "../webhooks-google-forms";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const workflowFixture = createWorkflowsBddApi(context);
const runs = createRunsApi(context);
const automations = setupApp({ context, routes: workflowAutomationsRoutes })(
  workflowAutomationsContract,
);
const workflows = setupApp({ context, routes: workflowsRoutes })(
  workflowsDetailContract,
);
const forms = setupApp({ context, routes: webhooksGoogleFormsRoutes })(
  webhookGoogleFormsContract,
);
const signer = generateKeyPairSync("rsa", { modulusLength: 2048 });
const topicName = "projects/forms-test/topics/workflow-responses";
const audience = "https://api.okou.test/api/webhooks/google-forms";
const senderEmail = "pubsub@forms-test.iam.gserviceaccount.com";
const keyId = "google-forms-fixture-key";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function signedPush(time: number) {
  const issuedAt = Math.floor(time / 1000);
  const header = Buffer.from(
    JSON.stringify({ alg: "RS256", kid: keyId, typ: "JWT" }),
  ).toString("base64url");
  const data = Buffer.from(
    JSON.stringify({
      iss: "https://accounts.google.com",
      aud: audience,
      sub: "forms-fixture",
      email: senderEmail,
      email_verified: true,
      iat: issuedAt,
      exp: issuedAt + 600,
    }),
  ).toString("base64url");
  const unsigned = `${header}.${data}`;
  return `${unsigned}.${sign("RSA-SHA256", Buffer.from(unsigned), signer.privateKey).toString("base64url")}`;
}

function mockGoogleIdentity(name: string) {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", "google-forms-test-client");
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "google-forms-test-secret");
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const params = new URLSearchParams(await request.text());
      if (params.get("grant_type") === "refresh_token") {
        return HttpResponse.json({ error: "invalid_grant" }, { status: 400 });
      }
      return HttpResponse.json({
        access_token: `${name}-forms-token`,
        refresh_token: `${name}-forms-refresh`,
        expires_in: 3600,
        token_type: "Bearer",
        scope:
          "https://www.googleapis.com/auth/forms.body.readonly https://www.googleapis.com/auth/forms.responses.readonly https://www.googleapis.com/auth/userinfo.email",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v2/userinfo", () => {
      return HttpResponse.json({
        id: `${name}-forms-owner`,
        email: `${name}@forms.test`,
        name: `Forms ${name}`,
      });
    }),
  );
}

function formResponse(
  responseId: string,
  lastSubmittedTime: string,
  respondentEmail?: string,
) {
  return {
    responseId,
    createTime: lastSubmittedTime,
    lastSubmittedTime,
    respondentEmail,
  };
}

type FormResponse = ReturnType<typeof formResponse>;
const originalBaseline = "2026-08-05T09:30:00.123456Z";

function formsProvider(time: number) {
  mockOptionalEnv("GOOGLE_FORMS_PUBSUB_TOPIC_NAME", topicName);
  mockOptionalEnv("GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE", audience);
  mockOptionalEnv(
    "GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
    senderEmail,
  );
  const formId = `survey-${randomUUID()}`;
  const formUrl = `https://docs.google.com/forms/d/${formId}/edit`;
  const api = `https://forms.googleapis.com/v1/forms/${formId}`;
  const created: {
    id: string;
    expireTime: string;
    eventType: "RESPONSES";
    authorization: string | null;
  }[] = [];
  const stopped = new Set<string>();
  const queries: {
    filter: string | null;
    fields: string | null;
    authorization: string | null;
  }[] = [];
  const responses: FormResponse[] = [
    formResponse("initial-baseline", originalBaseline),
  ];
  let replayResponse: FormResponse | undefined;
  server.use(
    http.get("https://www.googleapis.com/oauth2/v1/certs", () => {
      return HttpResponse.json({
        [keyId]: signer.publicKey.export({ format: "pem", type: "spki" }),
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v3/certs", () => {
      return HttpResponse.json({
        keys: [
          {
            ...signer.publicKey.export({ format: "jwk" }),
            kid: keyId,
            alg: "RS256",
            use: "sig",
          },
        ],
      });
    }),
    http.get(api, () => {
      return HttpResponse.json({
        formId,
        info: { title: "Customer survey" },
        responderUri: formUrl,
      });
    }),
    http.get(`${api}/responses`, ({ request }) => {
      const search = new URL(request.url).searchParams;
      const filter = search.get("filter");
      queries.push({
        filter,
        fields: search.get("fields"),
        authorization: request.headers.get("authorization"),
      });
      if (replayResponse) {
        const repeated = replayResponse;
        replayResponse = undefined;
        return HttpResponse.json({ responses: [repeated] });
      }
      const cursor = filter?.replace("timestamp > ", "");
      return HttpResponse.json({
        responses: cursor
          ? responses.filter((response) => {
              return response.lastSubmittedTime > cursor;
            })
          : responses,
      });
    }),
    http.get(`${api}/watches`, ({ request }) => {
      const authorization = request.headers.get("authorization");
      return HttpResponse.json({
        watches: created.filter((entry) => {
          return (
            entry.authorization === authorization && !stopped.has(entry.id)
          );
        }),
      });
    }),
    http.post(`${api}/watches`, ({ request }) => {
      const watch = {
        id: `watch-${randomUUID()}`,
        expireTime: new Date(time + 7 * 86_400_000).toISOString(),
        eventType: "RESPONSES" as const,
        authorization: request.headers.get("authorization"),
      };
      created.push(watch);
      return HttpResponse.json(watch);
    }),
    http.delete(`${api}/watches/:id`, ({ params }) => {
      stopped.add(String(params.id));
      return HttpResponse.json({});
    }),
  );
  const token = signedPush(time);
  async function push(watchId: string, messageId: string) {
    const result = await accept(
      forms.post({
        body: JSON.stringify({
          message: {
            messageId,
            attributes: { formId, watchId, eventType: "RESPONSES" },
          },
        }),
        extraHeaders: {
          authorization: `Bearer ${token}`,
          "content-type": "application/json",
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    return result.body;
  }
  function watchFor(name: string) {
    const match = created
      .filter((watch) => {
        return watch.authorization === `Bearer ${name}-forms-token`;
      })
      .at(-1);
    if (!match) {
      throw new Error(`Google Forms did not register the ${name} watch`);
    }
    return match.id;
  }
  return {
    formId,
    formUrl,
    responses,
    replayResponseOnce(response: FormResponse) {
      replayResponse = response;
    },
    created,
    stopped,
    queries,
    push,
    watchFor,
  };
}

async function ownerForms() {
  const time = now();
  const owner = await publicChatActor(context, {
    optionalEnvironmentNames: [
      "GOOGLE_OAUTH_CLIENT_ID",
      "GOOGLE_OAUTH_CLIENT_SECRET",
    ],
  });
  const actor = owner.actor;
  const provider = formsProvider(time);
  async function connect(name: string, user = actor) {
    await owner.run(() => {
      mockGoogleIdentity(name);
      return workflowFixture.connectConnector(user, "google-forms");
    });
  }
  async function create(user = actor) {
    const workflowId = await workflowFixture.createWorkflow(user, {
      name: `survey-${randomUUID().slice(0, 8)}`,
    });
    const created = await accept(
      automations.create({
        headers: session(user),
        params: { workflowId },
        body: {
          kind: "event",
          eventType: "google-forms-response-submitted",
          eventConfig: {
            provider: "google-forms",
            event: "response_submitted",
            formUrl: provider.formUrl,
          },
        },
      }),
      [201],
    );
    await flushWaitUntilForTest();
    return {
      id: created.body.id,
      workflowId,
      actor: user,
    };
  }
  async function next() {
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  }
  await connect("primary");
  return { ...provider, actor, time, owner, connect, create, next };
}

type FormsFlow = Awaited<ReturnType<typeof ownerForms>>;
type FormAutomation = Awaited<ReturnType<FormsFlow["create"]>>;

async function delivered(entry: FormAutomation, dispatchedThreadId?: string) {
  const headers = session(entry.actor);
  const threadId =
    dispatchedThreadId ??
    (
      await accept(
        workflows.chatThread({
          headers,
          params: { workflowId: entry.workflowId },
        }),
        [200],
      )
    ).body.chatThreadId;
  const events = await readProjectedChatEvents(context, { threadId, headers });
  const obsolete = revokedChatEventIds(events);
  return events.flatMap((event) => {
    if (
      obsolete.has(event.id) ||
      (event.eventType !== "input.prompt" &&
        event.eventType !== "input.automation")
    ) {
      return [];
    }
    return [
      {
        runId: event.runId,
        text: event.userMessage?.parts
          .flatMap((part) => {
            return part.type === "text" ? [part.text] : [];
          })
          .join(""),
      },
    ];
  });
}

function message(email: string) {
  return `A new response from ${email} was submitted to Google Form "Customer survey".`;
}

const dispatched = Object.freeze({
  success: true,
  watchStates: 1,
  dispatched: 1,
  duplicates: 0,
});

test(
  "webhooks-google-forms-010 sends metadata once even when the provider returns an already dispatched response",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await ownerForms();
    const entry = await flow.create();
    const watch = flow.watchFor("primary");
    const email = "reviewer@example.test";
    const submittedAt = "2026-08-05T09:45:00.123456Z";
    const privateAnswer = "Confidential survey answer";
    const response = {
      ...formResponse("metadata-only-response", submittedAt, email),
      answers: {
        question: { textAnswers: { answers: [{ value: privateAnswer }] } },
      },
    };
    flow.responses.push(response);
    await expect(flow.push(watch, "same-notification")).resolves.toStrictEqual(
      dispatched,
    );
    const execution = await flow.next();
    expect(flow.queries).toContainEqual({
      filter: `timestamp > ${originalBaseline}`,
      fields:
        "responses(responseId,createTime,lastSubmittedTime,respondentEmail),nextPageToken",
      authorization: "Bearer primary-forms-token",
    });
    expect(execution.prompt).toContain(
      JSON.stringify(
        {
          automationId: entry.id,
          formId: flow.formId,
          formTitle: "Customer survey",
          formUrl: flow.formUrl,
          responseId: response.responseId,
          changeType: "created",
          createTime: submittedAt,
          lastSubmittedTime: submittedAt,
          respondentEmail: email,
          previouslyDelivered: false,
        },
        null,
        2,
      ),
    );
    expect(execution.prompt).not.toContain(privateAnswer);
    expect(execution.appendSystemPrompt).toContain("# Identity");

    flow.replayResponseOnce(response);
    await expect(flow.push(watch, "same-notification")).resolves.toStrictEqual({
      success: true,
      watchStates: 1,
      dispatched: 0,
      duplicates: 1,
    });
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the signed Forms Run to identify its Chat");
    }
    await expect(delivered(entry, threadId)).resolves.toStrictEqual([
      { runId: execution.runId, text: message(email) },
    ]);
  },
);

test(
  "webhooks-google-forms-006 preserves pending responses when the member enables an already enabled watch",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await ownerForms();
    const entry = await flow.create();
    const watch = flow.watchFor("primary");
    const email = "pending@example.test";
    flow.responses.push(
      formResponse("response-pending", "2026-08-05T09:45:00.123456Z", email),
    );
    await accept(
      automations.enable({
        headers: session(flow.actor),
        params: { id: entry.id },
      }),
      [200],
    );
    await expect(flow.push(watch, "enable-retry")).resolves.toStrictEqual(
      dispatched,
    );
    const execution = await flow.next();
    expect(flow.queries).toContainEqual(
      expect.objectContaining({ filter: `timestamp > ${originalBaseline}` }),
    );
    await expect(delivered(entry)).resolves.toStrictEqual([
      { runId: execution.runId, text: message(email) },
    ]);
  },
);

test(
  "webhooks-google-forms-007 resumes with a new watch and excludes responses received while disabled",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await ownerForms();
    const entry = await flow.create();
    const previous = flow.watchFor("primary");
    const params = { id: entry.id };
    await accept(
      automations.disable({ headers: session(flow.actor), params }),
      [200],
    );
    await flushWaitUntilForTest();
    const disabledTime = "2026-08-05T10:15:00.123456Z";
    flow.responses.push(
      formResponse(
        "response-while-disabled",
        disabledTime,
        "while-disabled@example.test",
      ),
    );
    await accept(
      automations.enable({ headers: session(flow.actor), params }),
      [200],
    );
    await flushWaitUntilForTest();
    const restored = flow.watchFor("primary");
    expect(restored).not.toBe(previous);
    expect(flow.stopped.has(previous)).toBeTruthy();
    const email = "after-resume@example.test";
    flow.responses.push(
      formResponse(
        "response-after-resume",
        "2026-08-05T10:30:00.123456Z",
        email,
      ),
    );
    await expect(flow.push(restored, "resumed-watch")).resolves.toStrictEqual(
      dispatched,
    );
    const execution = await flow.next();
    expect(
      flow.queries
        .filter(({ filter }) => {
          return filter !== null;
        })
        .map(({ filter }) => {
          return filter;
        }),
    ).toStrictEqual([`timestamp > ${disabledTime}`]);
    await expect(delivered(entry)).resolves.toStrictEqual([
      { runId: execution.runId, text: message(email) },
    ]);
  },
);

test(
  "webhooks-google-forms-014 routes a shared form's watch to its member without fanout",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await ownerForms();
    const primary = await flow.create();
    const peer = bdd.user({ orgId: flow.actor.orgId });
    await bdd.completeOnboarding(peer);
    await flow.connect("peer", peer);
    const secondary = await flow.create(peer);
    const primaryWatch = flow.watchFor("primary");
    expect(flow.watchFor("peer")).not.toBe(primaryWatch);
    const email = "team@example.test";
    flow.responses.push(
      formResponse("team-survey", "2026-08-05T10:30:00.123456Z", email),
    );
    await expect(
      flow.push(primaryWatch, "primary-member-watch"),
    ).resolves.toStrictEqual(dispatched);
    const execution = await flow.next();
    await expect(delivered(primary)).resolves.toStrictEqual([
      { runId: execution.runId, text: message(email) },
    ]);
    await expect(delivered(secondary)).resolves.toStrictEqual([]);
  },
);

test(
  "webhooks-google-forms-013 acknowledges events without dispatching after Forms access becomes unavailable",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const realNowMs = now();
    mockNow(new Date(realNowMs));
    onTestFinished(() => {
      clearMockNow();
    });

    const actor = bdd.user();
    await bdd.provisionWorkspace(actor);
    const connectors = createConnectorBddApi(context);
    const provider = formsProvider(realNowMs);
    let refreshAttempts = 0;

    function mockFormsOauth(tokenName: string) {
      mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", "google-forms-test-client");
      mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "google-forms-test-secret");
      server.use(
        http.post(
          "https://oauth2.googleapis.com/token",
          async ({ request }) => {
            const params = new URLSearchParams(await request.text());
            if (params.get("grant_type") === "refresh_token") {
              refreshAttempts += 1;
              return HttpResponse.json(
                { error: "invalid_grant" },
                { status: 400 },
              );
            }
            return HttpResponse.json({
              access_token: `${tokenName}-forms-token`,
              refresh_token: `${tokenName}-forms-refresh`,
              expires_in: 3600,
              token_type: "Bearer",
              scope:
                "https://www.googleapis.com/auth/forms.body.readonly https://www.googleapis.com/auth/forms.responses.readonly https://www.googleapis.com/auth/userinfo.email",
            });
          },
        ),
        http.get("https://www.googleapis.com/oauth2/v2/userinfo", () => {
          return HttpResponse.json({
            id: "primary-forms-owner",
            email: "primary@forms.test",
            name: "Forms Primary",
          });
        }),
      );
    }

    mockFormsOauth("primary");
    await workflowFixture.connectConnector(actor, "google-forms");

    const workflowId = await workflowFixture.createWorkflow(actor, {
      name: `survey-expired-${randomUUID().slice(0, 8)}`,
    });
    const created = await accept(
      automations.create({
        headers: session(actor),
        params: { workflowId },
        body: {
          kind: "event",
          eventType: "google-forms-response-submitted",
          eventConfig: {
            provider: "google-forms",
            event: "response_submitted",
            formUrl: provider.formUrl,
          },
        },
      }),
      [201],
    );
    await flushWaitUntilForTest();
    const watchId = provider.watchFor("primary");

    mockNow(new Date(realNowMs + 2 * 3_600_000));
    const laterToken = signedPush(realNowMs);

    for (const messageId of ["expired-push-1", "expired-push-2"]) {
      const response = await accept(
        forms.post({
          body: JSON.stringify({
            message: {
              messageId,
              attributes: {
                formId: provider.formId,
                watchId,
                eventType: "RESPONSES",
              },
            },
          }),
          extraHeaders: {
            authorization: `Bearer ${laterToken}`,
            "content-type": "application/json",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(response.body).toStrictEqual({
        success: true,
        watchStates: 1,
        dispatched: 0,
        duplicates: 0,
      });
    }

    expect(refreshAttempts).toBe(1);

    const accounts = await connectors.listBuiltinConnectorAccounts(
      actor,
      "google-forms",
    );
    const defaultAccount = accounts.find((entry) => {
      return entry.isDefault;
    });
    expect(defaultAccount).toMatchObject({
      connectionStatus: "reconnect-required",
      reconnectReason: "authorization_expired_or_revoked",
    });

    mockFormsOauth("reconnected");
    await workflowFixture.connectConnector(actor, "google-forms");

    await accept(
      automations.delete({
        headers: session(actor),
        params: { id: created.body.id },
      }),
      [204],
    );
    await flushWaitUntilForTest();
  },
);

import { randomUUID } from "node:crypto";
import { emailSubscriptionContract } from "@okouai/api-contracts/contracts/email-subscription";
import {
  notificationsContract,
  type NotifyMailBody,
} from "@okouai/api-contracts/contracts/notifications";
import { expect, test } from "vitest";
import { array, object, string, union } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { emailSubscriptionRoutes } from "../email-subscription";
import { notificationsRoutes } from "../notifications";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const notifications = setupApp({ context, routes: notificationsRoutes })(
  notificationsContract,
);
const api = createRunsApi(context);

function configureEmail() {
  mockEnv("RESEND_API_KEY", "test-notification-transport");
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  mockOptionalEnv("EMAIL_OUTBOX_DRAIN_DELAY_MS", "0");
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

const outboundEmail = object({
  to: union([string(), array(string())]),
  subject: string(),
  text: string(),
  html: string().optional(),
});
function mailProvider() {
  const attempts: ReturnType<typeof outboundEmail.parse>[] = [];
  context.mocks.resend.send.mockImplementation((payload) => {
    attempts.push(outboundEmail.parse(payload));
    return Promise.resolve({ data: { id: randomUUID() }, error: null });
  });
  return attempts;
}

async function notificationRun() {
  configureEmail();
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const { runId } = await owner.sendChatRun(actor, {
    prompt: "Send me the meeting follow-up",
  });
  const execution = await owner.executionInput(runId);
  context.mocks.clerk.users.getUser.mockResolvedValue({
    id: actor.userId,
    primaryEmailAddressId: "primary",
    emailAddresses: [{ id: "primary", emailAddress: actor.email }],
  });
  return {
    actor,
    runId,
    authorization: {
      authorization: `Bearer ${okouTokenFromExecution(execution)}`,
    },
  };
}

function request(
  subject: string,
  text: string,
): Extract<NotifyMailBody, { kind: "notification" }> {
  return {
    to: "me",
    subject,
    text,
    kind: "notification",
    idempotencyKey: randomUUID(),
  };
}

async function receipt(actor: ApiTestUser, id: string) {
  return (
    await accept(
      notifications.get({ params: { id }, headers: session(actor) }),
      [200],
    )
  ).body;
}

test(
  "notifications-007 keeps one delivery receipt across concurrent submissions and Run cancellation",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const current = await notificationRun();
    const attempts = mailProvider();
    const body = request("One follow-up", "The meeting notes are ready.");
    const send = (value: NotifyMailBody) => {
      return notifications.mail({
        headers: current.authorization,
        body: value,
      });
    };
    const results = await Promise.all(
      Array.from({ length: 4 }, () => {
        return accept(send(body), [200]);
      }),
    );
    for (const result of results) {
      expect(result.body.notificationId).toBe(results[0]?.body.notificationId);
    }
    const admitted = results.filter(({ body: response }) => {
      return !response.deduplicated;
    });
    expect(admitted).toHaveLength(1);
    const [original] = admitted;
    if (!original) {
      throw new Error("Expected the original notification");
    }
    expect(original.body).toMatchObject({
      status: "sent",
      channel: "mail",
      recipient: "me",
      reason: null,
    });
    await accept(send({ ...body, text: "Different meeting notes." }), [409]);
    await flushApiTasksForTest();
    await api.requestCancelRun(current.actor, current.runId, [200]);
    await expect(
      receipt(current.actor, original.body.notificationId),
    ).resolves.toMatchObject({ status: "sent" });
    const replay = await accept(send(body), [200]);
    expect(replay.body).toMatchObject({
      notificationId: original.body.notificationId,
      status: "sent",
      deduplicated: true,
    });
    await accept(send({ ...body, idempotencyKey: randomUUID() }), [403]);
    expect(
      attempts.filter((attempt) => {
        return attempt.subject === body.subject;
      }),
    ).toHaveLength(1);
  },
);

test(
  "notifications-002 denies Morning Brief purpose in an ordinary Chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const current = await notificationRun();
    const attempts = mailProvider();
    const denied = await accept(
      notifications.mail({
        headers: current.authorization,
        body: {
          to: "me",
          subject: "Customer notes",
          text: "The review is ready.",
          kind: "morning-brief",
        },
      }),
      [403],
    );
    expect(denied.body).toMatchObject({
      error: {
        code: "FORBIDDEN",
        message: expect.stringMatching(/scheduled Morning Brief run/iu),
      },
    });
    await flushApiTasksForTest();
    expect(attempts).toStrictEqual([]);
  },
);

test(
  "notifications-010 retains an unsubscribed receipt after resubscription and delivers a new notification",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const current = await notificationRun();
    const attempts = mailProvider();
    const headers = session(current.actor);
    const preferences = setupApp({ context, routes: emailSubscriptionRoutes })(
      emailSubscriptionContract,
    );
    await accept(
      preferences.update({ headers, body: { subscribed: false } }),
      [200],
    );
    const first = request("Initial review", "The first version is ready.");
    const send = (body: NotifyMailBody) => {
      return notifications.mail({ headers: current.authorization, body });
    };
    const skipped = await accept(send(first), [200]);
    expect(skipped.body).toMatchObject({
      status: "skipped",
      reason: "unsubscribed",
      deduplicated: false,
    });
    await accept(
      preferences.update({ headers, body: { subscribed: true } }),
      [200],
    );
    const replay = await accept(send(first), [200]);
    expect(replay.body).toMatchObject({
      notificationId: skipped.body.notificationId,
      status: "skipped",
      reason: "unsubscribed",
      deduplicated: true,
    });
    const next = request("Revised review", "The revised version is ready.");
    const fresh = await accept(send(next), [200]);
    expect(fresh.body).toMatchObject({ status: "sent", deduplicated: false });
    await flushApiTasksForTest();
    expect(attempts).toMatchObject([
      { subject: next.subject, text: expect.stringContaining(next.text) },
    ]);
    await expect(
      receipt(current.actor, fresh.body.notificationId),
    ).resolves.toMatchObject({ status: "sent" });
  },
);

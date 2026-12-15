import { randomUUID } from "node:crypto";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { array, object, string, type infer as zInfer } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { integrationsWhatsappRoutes } from "../integrations-whatsapp";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  AGENTPHONE_BDD_PHONE_NUMBER,
  createAgentPhoneBddApi,
  uniqueConversationId,
  uniquePhoneHandle,
} from "./helpers/api-bdd-agentphone";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createConnectorBddApi } from "./helpers/api-bdd-connectors";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { deleteFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const phone = createAgentPhoneBddApi(context);
const callbacks = createWebhookCallbackApi(context);
const runners = createRunsApi(context);
const apiOrigin = "https://api.agentphone.test";
const answer = "Your meeting plan is ready.";

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function whatsappTask() {
  const integration = createBddIntegrationApi(context);
  const client = setupApp({ context, routes: integrationsWhatsappRoutes })(
    integrationsWhatsappContract,
  );
  const from = uniquePhoneHandle();
  const conversationId = uniqueConversationId();
  let time = now();
  let windowClosed = false;
  const typing: string[] = [];
  const providerMessage = object({
    channel: string().optional(),
    from_number: string().optional(),
    to_number: string(),
    body: string(),
    reply_to_message_id: string().optional(),
    template: object({
      name: string(),
      language: string(),
      variables: array(string()),
    }).optional(),
  });
  const sends: zInfer<typeof providerMessage>[] = [];
  function configure() {
    integration.configureAgentPhoneProvider();
    integration.configureAgentPhoneWebhook();
  }
  configure();
  const owner = await publicChatActor(context, {
    clockTime: () => {
      return time;
    },
    optionalEnvironmentNames: [
      "AGENTPHONE_API_BASE_URL",
      "AGENTPHONE_AGENT_ID",
      "AGENTPHONE_API_KEY",
      "AGENTPHONE_PHONE_NUMBER",
      "AGENTPHONE_WEBHOOK_SECRET",
    ],
    restoreEnvironment: configure,
    beforeWorkspaceCleanup: async (actor) => {
      await accept(client.unlink({ headers: session(actor) }), [204, 404]);
      if (actor.orgId) {
        await deleteFeatureSwitchesForUser(context, {
          ...actor,
          orgId: actor.orgId,
        });
      }
    },
  });
  server.use(
    http.get(`${apiOrigin}/v1/numbers`, () => {
      return HttpResponse.json({
        data: [
          { phoneNumber: AGENTPHONE_BDD_PHONE_NUMBER, whatsappEnabled: true },
        ],
        hasMore: false,
      });
    }),
    http.post(`${apiOrigin}/v1/conversations/:id/typing`, ({ params }) => {
      typing.push(String(params.id));
      return HttpResponse.json({ status: "typing indicator sent" });
    }),
    http.post(`${apiOrigin}/v1/messages`, async ({ request }) => {
      const message = providerMessage.parse(await request.json());
      sends.push(message);
      if (windowClosed && !message.template) {
        return HttpResponse.json(
          { error: { code: "131047", message: "Re-engagement message" } },
          { status: 422 },
        );
      }
      return HttpResponse.json({
        id: `whatsapp-${randomUUID()}`,
        status: "sent",
      });
    }),
  );
  await createConnectorBddApi(context).updateFeatureSwitches(owner.actor, {
    [FeatureSwitchKey.WhatsappIntegration]: true,
  });
  const code = await accept(
    client.createLinkCode({ headers: session(owner.actor) }),
    [200],
  );
  await phone.postAgentPhoneInboundMessage({
    channel: "whatsapp",
    from,
    conversationId,
    body: code.body.code,
  });
  const linked = await accept(
    client.getLinkStatus({ headers: session(owner.actor) }),
    [200],
  );
  expect(linked.body).toMatchObject({ linked: true, phoneHandle: from });
  await phone.postAgentPhoneInboundMessage({
    channel: "whatsapp",
    from,
    conversationId,
    body: "/help",
  });
  sends.length = 0;
  typing.length = 0;
  const original = await phone.postAgentPhoneInboundMessage({
    channel: "whatsapp",
    from,
    conversationId,
    body: "Help me plan a meeting",
    recentHistory: [
      {
        direction: "inbound",
        channel: "sms",
        content: "Private SMS history",
        from,
      },
      {
        direction: "inbound",
        channel: "whatsapp",
        content: "The meeting is on Tuesday.",
        from,
        at: new Date(time - 1000).toISOString(),
      },
    ],
  });
  const execution = await owner.run(() => {
    return runners.nextReceivedExecution(owner.runnerGroup);
  });
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  const { runId } = execution;
  const headers = { authorization: `Bearer ${execution.sandboxToken}` };
  const environment = executionEnvironment(execution);
  const threadId = environment.OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the WhatsApp Run to expose its chat");
  }
  async function assertTypingAndResult() {
    const intake = typing.length;
    expect(intake).toBeGreaterThan(0);
    expect(typing).toContain(conversationId);
    expect(environment.OKOU_CURRENT_INTEGRATION).toBe("whatsapp");
    const prompt = [
      execution.prompt,
      execution.appendSystemPrompt,
      environment.OKOU_RUN_CONTEXT,
    ].join("\n");
    expect(execution.prompt).toContain("# WhatsApp Message Context");
    expect(execution.prompt).toContain("/help");
    expect(environment.OKOU_RUN_CONTEXT).toContain(
      "currently running inside: WhatsApp",
    );
    expect(environment.OKOU_RUN_CONTEXT).not.toContain(
      "# WhatsApp Message Context",
    );
    expect(execution.appendSystemPrompt).toContain(", whatsapp");
    expect(execution.appendSystemPrompt).toContain("okou <channel> --help");
    expect(prompt).not.toContain("The meeting is on Tuesday.");
    expect(prompt).not.toContain("Private SMS history");
    const config = execution.integrationHeartbeat;
    if (!config) {
      throw new Error("Expected the Runner to receive a WhatsApp heartbeat");
    }
    expect(config).toStrictEqual({ type: "agentphone", intervalSeconds: 4 });
    for (let heartbeat = 1; heartbeat <= 8; heartbeat += 1) {
      time += config.intervalSeconds * 1000;
      mockNow(time);
      const receipt = await callbacks.requestIntegrationHeartbeat(
        config.type,
        { runId },
        headers,
        [200],
      );
      expect(receipt.body).toMatchObject({
        ok: true,
        active: true,
      });
      await flushWaitUntilForTest();
      expect(typing).toHaveLength(intake + heartbeat);
    }
    time += config.intervalSeconds * 1000;
    mockNow(time);
    await callbacks.requestAgentEvents(
      {
        runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: answer }] },
          },
        ],
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
    expect(typing).toHaveLength(intake + 8);
  }
  async function completed() {
    await callbacks.requestAgentComplete(
      {
        runId,
        exitCode: 0,
        lastEventSequence: 1,
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: `whatsapp-meeting-${runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
  }
  async function failed(reason: "insufficient_credits") {
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: owner.actor.orgId,
      name: "WhatsApp workspace",
      slug: "whatsapp-workspace",
    });
    await callbacks.requestAgentComplete(
      {
        runId,
        exitCode: 1,
        failureReason: reason,
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
  }
  async function assertTypingStopped() {
    const after = typing.length;
    time += 4000;
    mockNow(time);
    await callbacks.requestAgentHeartbeat({ runId }, headers, [404]);
    await flushWaitUntilForTest();
    expect(typing).toHaveLength(after);
  }
  return {
    owner,
    client,
    execution,
    threadId,
    original,
    from,
    sends,
    assertTypingAndResult,
    completed,
    failed,
    assertTypingStopped,
    closeWindow() {
      windowClosed = true;
    },
  };
}

test(
  "whatsapp-017 refreshes the WhatsApp typing indicator and replies to the original message",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const task = await whatsappTask();
    await task.assertTypingAndResult();
    await task.completed();
    await task.assertTypingStopped();
    expect(task.sends.at(-1)).toMatchObject({
      channel: "whatsapp",
      from_number: AGENTPHONE_BDD_PHONE_NUMBER,
      to_number: task.from,
      body: answer,
      reply_to_message_id: task.original,
    });
    const receipt = await accept(
      task.client.sendMessage({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(task.execution)}`,
        },
        body: { text: "The calendar link is ready too." },
      }),
      [200],
    );
    expect(receipt.body).toMatchObject({
      channel: "whatsapp",
      toNumber: task.from,
    });
  },
);

test(
  "whatsapp-019 stops a completion reply after the member unlinks WhatsApp",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const task = await whatsappTask();
    await task.assertTypingAndResult();
    await accept(
      task.client.unlink({ headers: session(task.owner.actor) }),
      [204],
    );
    await task.completed();
    await task.assertTypingStopped();
    expect(task.sends).toStrictEqual([]);
  },
);

test(
  "whatsapp-021 sends the approved completion template once when the WhatsApp window closes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const task = await whatsappTask();
    const chat = createChatFilesBddApi(context);
    await chat.requestRenameThread(
      task.owner.actor,
      task.threadId,
      "Meeting plan",
      [204],
    );
    await task.assertTypingAndResult();
    task.closeWindow();
    await task.completed();
    await task.assertTypingStopped();
    expect(task.sends).toHaveLength(2);
    expect(task.sends[0]).toMatchObject({
      body: answer,
      reply_to_message_id: task.original,
    });
    const followup = task.sends[1];
    const resultUrl = followup?.template?.variables[1];
    if (!resultUrl) {
      throw new Error("Expected the completion template to link to the result");
    }
    expect(new URL(resultUrl).pathname).toContain(task.threadId);
    expect(followup).toMatchObject({
      to_number: task.from,
      body: `Your requested Okou task "Meeting plan" is complete. Open ${resultUrl} to view the result.`,
      template: {
        name: "okou_task_completed",
        language: "en_US",
        variables: ["Meeting plan", resultUrl],
      },
    });
    await task.completed();
    expect(task.sends).toHaveLength(2);
  },
);

test(
  "whatsapp-031 offers a billing recovery link after the active Run runs out of credits",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const task = await whatsappTask();
    await task.failed("insufficient_credits");
    expect(task.sends.at(-1)).toMatchObject({
      channel: "whatsapp",
      to_number: task.from,
      body: expect.stringContaining("/?settings=billing"),
    });
    expect(task.sends.at(-1)?.body).toContain('workspace "WhatsApp workspace"');
  },
);

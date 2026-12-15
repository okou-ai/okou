import { randomUUID } from "node:crypto";
import {
  integrationsFeishuDownloadFileContract,
  integrationsLarkDownloadFileContract,
} from "@okouai/api-contracts/contracts/integrations";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { http, HttpResponse } from "msw";
import { expect } from "vitest";
import type { TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { server } from "../../../../mocks/server";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { settleIncludingAbort } from "../../../utils";
import { integrationsFeishuFileRoutes } from "../../integrations-feishu-files";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { createRunsApi } from "./api-bdd-runs";
import { createWebhookCallbackApi } from "./api-bdd-webhooks";
import { readProjectedChatEvents } from "./chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./chat-events-fixture";
import { createArtifactFeishuInstaller } from "./feishu-artifact-install";
import { deleteFeatureSwitchesForUser } from "./feature-switches";
import { publicChatActor } from "./public-chat-actor";
import { createRouteMocks } from "./route-test";

type Message = {
  type?: string;
  body?: object;
  group?: boolean;
  mention?: boolean;
  author?: string;
  root?: string;
  thread?: string;
};

export function feishuSession(context: TestContext, actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

export function feishuThread(execution: RunnerExecutionInput) {
  const id = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!id) {
    throw new Error("Expected a canonical conversation ID");
  }
  return id;
}

export function providerHistoryMessage(
  messageId: string,
  text: string,
  options: {
    readonly type?: string;
    readonly body?: object;
    readonly name?: string;
    readonly sender?: string;
    readonly root?: string;
    readonly order?: number;
  } = {},
) {
  return {
    message_id: messageId,
    msg_type: options.type ?? "text",
    create_time: String(options.order ?? 1_710_000_000_000),
    root_id: options.root,
    sender: {
      id: options.sender ?? "ou_earlier",
      sender_type: "user",
      sender_name: options.name ?? "Previous User",
    },
    body: { content: JSON.stringify(options.body ?? { text }) },
  };
}

export function feishuFileKey(text: string) {
  const key = /\[FILE_KEY\]\s+(feishu_file_[\w-]{22})/u.exec(text)?.[1];
  if (!key) {
    throw new Error("Expected the Run's opaque Feishu file reference");
  }
  return key;
}

export async function createFeishuPublicInbox(
  context: TestContext,
  platform: FeishuPlatform = "feishu",
  options: {
    readonly extraMembers?: readonly {
      readonly user: ApiTestUser;
      readonly openId: string;
    }[];
    readonly orgId?: string;
    readonly skipPersonalModel?: boolean;
  } = {},
) {
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const callbacks = createWebhookCallbackApi(context);
  const orgId = options.orgId ?? `org_feishu_public_${randomUUID()}`;
  const admin = { ...bdd.user({ orgId }), orgId };
  const factory = createArtifactFeishuInstaller(context);
  type Installation = Awaited<ReturnType<typeof factory.install>>;
  const fixture: { installation?: Installation } = {};
  const owner = await publicChatActor(context, {
    actor: admin,
    runner: { maxConcurrent: 2 },
    skipPersonalModel: options.skipPersonalModel,
    optionalEnvironmentNames: ["FEISHU_CALLBACK_BASE_URL"],
    beforeWorkspaceCleanup: async () => {
      const removed = await settleIncludingAbort(() => {
        return fixture.installation?.remove() ?? Promise.resolve();
      });
      await deleteFeatureSwitchesForUser(context, admin);
      if (!removed.ok) {
        throw removed.error;
      }
    },
  });
  const installation = await owner.run(() => {
    return factory.install(admin, platform, {
      botName: "Nova",
      ...(options.extraMembers ? { extraMembers: options.extraMembers } : {}),
    });
  });
  fixture.installation = installation;
  const chatId = `oc_public_${randomUUID()}`;
  const history = {
    chat: [] as ReturnType<typeof providerHistoryMessage>[],
    thread: [] as ReturnType<typeof providerHistoryMessage>[],
    errors: new Map<"chat" | "thread", Response>(),
    mode: "p2p" as "group" | "p2p",
    permitted: true,
  };
  const url = `${installation.apiOrigin}/open-apis/im/v1`;
  server.use(
    http.get(`${url}/messages`, ({ request }) => {
      const container =
        new URL(request.url).searchParams.get("container_id_type") === "thread"
          ? "thread"
          : "chat";
      const error = history.errors.get(container);
      if (error) {
        return error.clone();
      }
      return HttpResponse.json({
        code: 0,
        data: {
          items: history[container],
          has_more: false,
        },
      });
    }),
    http.get(`${url}/messages/:id`, ({ params }) => {
      const id = String(params.id);
      const previous = [...history.chat, ...history.thread].find((entry) => {
        return entry.message_id === id;
      });
      return HttpResponse.json({
        code: 0,
        data: { items: [{ ...previous, message_id: id, chat_id: chatId }] },
      });
    }),
    http.get(`${url}/chats/:id`, () => {
      return HttpResponse.json({
        code: 0,
        data: { chat_mode: history.mode, moderation_permission: "all_members" },
      });
    }),
    http.get(`${url}/chats/:id/members/is_in_chat`, () => {
      return HttpResponse.json({ code: 0, data: { is_in_chat: true } });
    }),
    http.get(`${url}/chats/:id/members`, () => {
      return HttpResponse.json({
        code: 0,
        data: {
          has_more: false,
          items: history.permitted
            ? [
                {
                  member_id: installation.ownerOpenId,
                  member_id_type: "open_id",
                },
                ...(options.extraMembers ?? []).map((entry) => {
                  return {
                    member_id: entry.openId,
                    member_id_type: "open_id",
                  };
                }),
              ]
            : [],
        },
      });
    }),
  );

  function message(text: string, input: Message = {}) {
    const messageId = `om_${randomUUID()}`;
    const eventId = randomUUID();
    const mention = input.mention === true;
    return {
      messageId,
      async deliver() {
        history.mode = input.group ? "group" : "p2p";
        await installation.event(
          "im.message.receive_v1",
          {
            sender: {
              sender_id: { open_id: input.author ?? installation.ownerOpenId },
              sender_type: "user",
            },
            message: {
              message_id: messageId,
              chat_id: chatId,
              chat_type: history.mode,
              root_id: input.root,
              thread_id: input.thread,
              message_type: input.type ?? "text",
              content: JSON.stringify(
                input.body ?? {
                  text: mention ? `@_user_1 ${text}`.trim() : text,
                },
              ),
              ...(mention
                ? {
                    mentions: [
                      {
                        key: "@_user_1",
                        name: "Nova",
                        id: { open_id: installation.botOpenId },
                      },
                    ],
                  }
                : {}),
            },
          },
          eventId,
        );
        await flushWaitUntilForTest();
      },
    };
  }

  async function next() {
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  }

  async function finish(execution: RunnerExecutionInput, answer?: string) {
    const headers = { authorization: `Bearer ${execution.sandboxToken}` };
    if (answer) {
      await callbacks.requestAgentEvents(
        {
          runId: execution.runId,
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
    }
    const cliAgentType = execution.cliAgentType ?? "claude-code";
    const sessionId =
      cliAgentType === "pi"
        ? feishuThread(execution)
        : `feishu-native-${execution.runId}`;
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 0,
        completion: {
          cliAgentType,
          cliAgentSessionId: sessionId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
        ...(answer ? { lastEventSequence: 1 } : {}),
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
    return sessionId;
  }

  return {
    admin,
    owner,
    installation,
    url,
    chatId,
    history,
    message,
    next,
    finish,
    async receive(event: ReturnType<typeof message>) {
      return await owner.run(async () => {
        await event.deliver();
        return await next();
      });
    },
    async projected(
      execution: RunnerExecutionInput,
      actor: ApiTestUser = admin,
    ) {
      return await readProjectedChatEvents(context, {
        threadId: feishuThread(execution),
        headers: feishuSession(context, actor),
      });
    },
    /** Runs dispatched to this inbox's Runner, filtered by integration platform. */
    async listed(source: FeishuPlatform = platform) {
      await flushWaitUntilForTest();
      const integration = source === "lark" ? "Lark" : "Feishu";
      return runs
        .receivedDispatches(owner.runnerGroup)
        .filter((dispatch) => {
          return (
            dispatch.executionContext.platformEnvironment.OKOU_RUN_CONTEXT?.includes(
              `You are currently running inside: ${integration}`,
            ) ?? false
          );
        })
        .map((dispatch) => {
          return {
            id: dispatch.executionContext.runId,
            triggerSource: source,
          };
        });
    },
    download(
      execution: RunnerExecutionInput,
      fileKey: string,
      messageId: string,
      type: "file" | "image",
    ) {
      const client = setupApp({
        context,
        routes: integrationsFeishuFileRoutes,
      });
      const contract =
        platform === "feishu"
          ? client(integrationsFeishuDownloadFileContract)
          : client(integrationsLarkDownloadFileContract);
      return contract.download({
        headers: {
          authorization: `Bearer ${okouTokenFromExecution(execution)}`,
        },
        query: { message_id: messageId, file_key: fileKey, type },
      });
    },
  };
}

export async function expectFeishuFile(body: unknown, source: string) {
  if (!(body instanceof Blob)) {
    throw new Error("Expected binary bytes from the public Feishu download");
  }
  await expect(body.text()).resolves.toBe(source);
}

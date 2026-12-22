import { randomBytes, randomUUID } from "node:crypto";

import { integrationsWechatContract } from "@okouai/api-contracts/contracts/integrations-wechat";
import { integrationsWechatMessagesContract } from "@okouai/api-contracts/contracts/integrations-wechat-messages";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsWechatRoutes } from "../integrations-wechat";
import { integrationsWechatMessagesRoutes } from "../integrations-wechat-messages";
import { createBddApi } from "./helpers/api-bdd";
import { requireOrgId } from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const TENCENT = "https://ilinkai.weixin.qq.com";
const GATEWAY = "https://gateway.wechat.test";

async function wechatMember(failFirstWelcome = false) {
  const actor = createBddApi(context).user();
  const orgId = requireOrgId(actor);
  const scanner = `scanner-${randomUUID()}`;
  const workspaceName = "Customer Success";
  mockEnv("WECHAT_GATEWAY_URL", GATEWAY);
  mockEnv("WECHAT_GATEWAY_SECRET", randomBytes(32).toString("hex"));
  mockEnv("WECHAT_GATEWAY_CONTROL_SECRET", randomBytes(32).toString("hex"));
  context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
    id: orgId,
    name: workspaceName,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: [{ publicUserData: { userId: actor.userId }, role: "org:admin" }],
      totalCount: 1,
    },
  );
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId },
    {
      [FeatureSwitchKey.WechatIntegration]: true,
    },
  );
  createRouteMocks(context).clerk.session(actor.userId, orgId, actor.orgRole);
  const headers = { authorization: "Bearer clerk-session" };
  const deliveredTo: string[] = [];
  const providerMessage = object({ msg: object({ to_user_id: string() }) });
  server.use(
    http.post(`${GATEWAY}/start`, () => {
      return HttpResponse.json({});
    }),
    http.post(`${GATEWAY}/stop`, () => {
      return HttpResponse.json({});
    }),
    http.post(`${TENCENT}/ilink/bot/get_bot_qrcode`, () => {
      return HttpResponse.json({
        qrcode: `qr-${randomUUID()}`,
        qrcode_img_content: "https://weixin.qq.com/test-qr",
      });
    }),
    http.get(`${TENCENT}/ilink/bot/get_qrcode_status`, () => {
      return HttpResponse.json({
        status: "confirmed",
        bot_token: `fixture-token-${scanner}`,
        ilink_bot_id: `bot-${scanner}`,
        ilink_user_id: scanner,
        baseurl: TENCENT,
      });
    }),
    http.post(`${TENCENT}/ilink/bot/sendmessage`, async ({ request }) => {
      deliveredTo.push(
        providerMessage.parse(await request.json()).msg.to_user_id,
      );
      if (failFirstWelcome && deliveredTo.length === 1) {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }
      return HttpResponse.json({
        ret: 0,
        message_id: `welcome-${deliveredTo.length}`,
      });
    }),
  );

  const bindings = setupApp({ context, routes: integrationsWechatRoutes })(
    integrationsWechatContract,
  );
  const messages = setupApp({
    context,
    routes: integrationsWechatMessagesRoutes,
  })(integrationsWechatMessagesContract);
  async function connect() {
    const qr = await accept(bindings.connect({ headers }), [200]);
    const attemptId = qr.body.id;
    const confirmation = await accept(
      bindings.poll({ headers, body: { id: attemptId } }),
      [200],
    );
    expect(confirmation.body.status).toBe("connected");
    await flushApiTasksForTest();
    const available = await accept(messages.listChannels({ headers }), [200]);
    const channel = available.body.channels[0];
    if (!channel) {
      throw new Error(
        "Expected the owner to see the verified WeChat conversation",
      );
    }
    expect(channel.binding).toMatchObject({
      accountId: scanner,
      workspace: { id: orgId, name: workspaceName },
    });
    return { attemptId, channelId: channel.id };
  }
  return { bindings, messages, headers, connect, scanner, deliveredTo };
}

describe("WeChat binding and history through member settings", () => {
  it("integrations-wechat-042 records an uncertain welcome once and welcomes a fresh verified binding", async () => {
    const { bindings, messages, headers, connect, scanner, deliveredTo } =
      await wechatMember(true);
    const first = await connect();
    const initialHistory = await accept(
      messages.history({ headers, query: { channelId: first.channelId } }),
      [200],
    );
    expect(initialHistory.body.messages).toHaveLength(1);
    expect(initialHistory.body.messages[0]).toMatchObject({
      direction: "outbound",
      status: "unknown",
      content: expect.stringContaining("You're connected"),
    });
    const retry = await accept(
      bindings.poll({ headers, body: { id: first.attemptId } }),
      [200],
    );
    expect(retry.body.status).toBe("expired");
    expect(deliveredTo).toStrictEqual([scanner]);

    await accept(bindings.disconnect({ headers, body: undefined }), [204]);
    await accept(
      messages.history({ headers, query: { channelId: first.channelId } }),
      [404],
    );
    const renewed = await connect();
    expect(renewed.channelId).not.toBe(first.channelId);
    const history = await accept(
      messages.history({ headers, query: { channelId: renewed.channelId } }),
      [200],
    );
    expect(history.body.messages).toHaveLength(1);
    expect(history.body.messages[0]).toMatchObject({
      direction: "outbound",
      status: "sent",
    });
    expect(deliveredTo).toStrictEqual([scanner, scanner]);
  });

  it("integrations-wechat-046 applies the same history bounds with a cursor and rejects inverted dates", async () => {
    const { messages, headers, connect } = await wechatMember();
    const { channelId } = await connect();
    const original = await accept(
      messages.history({ headers, query: { channelId } }),
      [200],
    );
    const welcome = original.body.messages[0];
    if (!welcome) {
      throw new Error("Expected the recorded WeChat welcome");
    }
    const at = new Date(welcome.timestamp).getTime();
    const before = new Date(at - 1000).toISOString();
    const after = new Date(at + 1000).toISOString();
    const bounded = {
      channelId,
      oldest: welcome.timestamp,
      latest: after,
      limit: 1,
    };
    const page = await accept(
      messages.history({ headers, query: bounded }),
      [200],
    );
    expect(
      page.body.messages.map(({ id }) => {
        return id;
      }),
    ).toStrictEqual([welcome.id]);
    const next = await accept(
      messages.history({
        headers,
        query: { ...bounded, before: welcome.id },
      }),
      [200],
    );
    expect(next.body).toMatchObject({ messages: [], nextBefore: null });
    const excluded = await accept(
      messages.history({
        headers,
        query: { channelId, oldest: before, latest: welcome.timestamp },
      }),
      [200],
    );
    expect(excluded.body.messages).toStrictEqual([]);
    await accept(
      messages.history({
        headers,
        query: { channelId, oldest: after, latest: before },
      }),
      [400],
    );
  });
});

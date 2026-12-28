import { randomUUID } from "node:crypto";
import {
  getWechatUpdates,
  sendWechatText,
  WECHAT_ORIGIN,
  WechatSessionExpiredError,
} from "@okouai/core/wechat-client";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";

const context = testContext();

test("wechat-client-001 keeps a uint64 message ID whole and the message text unchanged", async () => {
  const token = `wechat-session-${randomUUID()}`;
  server.use(
    http.post(`${WECHAT_ORIGIN}/ilink/bot/getupdates`, ({ request }) => {
      if (request.headers.get("authorization") !== `Bearer ${token}`) {
        return HttpResponse.json({ ret: -14 });
      }
      // Raw provider bytes: the numeric ID exceeds Number.MAX_SAFE_INTEGER.
      return new HttpResponse(
        '{"ret":0,"get_updates_buf":"next","msgs":[{"message_id":18446744073709551615,"from_user_id":"user@im.wechat","message_type":1,"item_list":[{"type":1,"text_item":{"text":"message_id: 123"}}]}]}',
        { headers: { "content-type": "application/json" } },
      );
    }),
  );

  const updates = await getWechatUpdates(
    WECHAT_ORIGIN,
    token,
    "",
    context.signal,
  );

  expect(updates?.msgs).toStrictEqual([
    expect.objectContaining({
      message_id: "18446744073709551615",
      item_list: [{ type: 1, text_item: { text: "message_id: 123" } }],
    }),
  ]);
});

test("wechat-client-002 preserves the provider explanation when WeChat refuses a send with HTTP 200", async () => {
  server.use(
    http.post(`${WECHAT_ORIGIN}/ilink/bot/sendmessage`, () => {
      return HttpResponse.json({ ret: -2, errmsg: "context token is expired" });
    }),
  );

  const sent = sendWechatText(
    {
      baseUrl: WECHAT_ORIGIN,
      token: `wechat-session-${randomUUID()}`,
      senderId: "recipient@im.wechat",
      contextToken: `context-${randomUUID()}`,
      clientId: randomUUID(),
      text: "Hello",
    },
    context.signal,
  );

  await expect(sent).rejects.toMatchObject({
    name: "WechatRequestError",
    message: "WeChat rejected the request (ret=-2, errcode=0)",
    statusCode: 200,
    ret: -2,
    errmsg: "context token is expired",
  });
});

test("wechat-client-003 reports an expired WeChat session distinctly", async () => {
  server.use(
    http.post(`${WECHAT_ORIGIN}/ilink/bot/getupdates`, () => {
      return HttpResponse.json({ ret: -14 });
    }),
  );

  const polled = getWechatUpdates(
    WECHAT_ORIGIN,
    `wechat-session-${randomUUID()}`,
    "",
    context.signal,
  );

  await expect(polled).rejects.toBeInstanceOf(WechatSessionExpiredError);
});

test("wechat-client-004 returns null when getWechatUpdates hits its own 40-second idle deadline", async () => {
  const deadline = new AbortController();
  let pending: Request | undefined;
  server.use(
    http.post(`${WECHAT_ORIGIN}/ilink/bot/getupdates`, ({ request }) => {
      pending = request;
      deadline.abort(new DOMException("Idle poll", "TimeoutError"));
      return HttpResponse.json({ ret: 0, msgs: [] });
    }),
  );

  await expect(
    getWechatUpdates(
      WECHAT_ORIGIN,
      `wechat-session-${randomUUID()}`,
      "cursor-1",
      context.signal,
      (milliseconds) => {
        expect(milliseconds).toBe(40_000);
        return deadline.signal;
      },
    ),
  ).resolves.toBeNull();
  expect(pending?.signal.reason).toBe(deadline.signal.reason);
});

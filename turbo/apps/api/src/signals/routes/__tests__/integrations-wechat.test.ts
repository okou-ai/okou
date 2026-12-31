import {
  createDecipheriv,
  createHash,
  createHmac,
  randomBytes,
  randomUUID,
} from "node:crypto";

import {
  integrationsWechatContract,
  wechatReceiverContract,
} from "@okouai/api-contracts/contracts/integrations-wechat";
import {
  integrationsWechatUploadInitContract,
  integrationsWechatUploadCompleteContract,
} from "@okouai/api-contracts/contracts/integrations-wechat-files";
import { integrationsWechatMessagesContract } from "@okouai/api-contracts/contracts/integrations-wechat-messages";
import {
  wechatMessageSchema,
  type WechatMessage,
} from "@okouai/api-contracts/contracts/wechat-protocol";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createStore } from "ccstate";
import { getResponse, HttpResponse, http, HttpHandler } from "msw";
import {
  assert,
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  test,
} from "vitest";
import { object } from "zod";

import {
  compileTestWorker,
  type TestWorkerFactory,
} from "../../../../scripts/worker-test-runtime.mjs";
import { requestDeadline } from "../../../__tests__/deadline";
import { accept, testContext } from "../../../__tests__/test-context";
import { apiTestEnvironment } from "../../../__tests__/test-environment";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { integrationsWechatRoutes } from "../integrations-wechat";
import { integrationsWechatFileRoutes } from "../integrations-wechat-files";
import { integrationsWechatMessagesRoutes } from "../integrations-wechat-messages";
import { wechatReceiverRoutes } from "../wechat-receiver";
import { createBddApi } from "./helpers/api-bdd";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { installHostedUploadTransport } from "./helpers/api-bdd-host-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import { useClerkMembershipHttp } from "./helpers/clerk-http";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import {
  deleteOrgMembership$,
  seedOrgMembership$,
} from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { completePublicClaudeRun } from "./helpers/public-native-run";
import { createRouteMocks } from "./helpers/route-test";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";

import { publishedChannelMessages } from "./helpers/realtime-publications";

const context = testContext();
const runs = createRunExecutionCredentials(context);
const directory = createStore();

const TENCENT = "https://ilinkai.weixin.qq.com";
const GATEWAY = "https://wechat-gateway.okou.test";
const APP_URL = "https://app.okou.test";
const WORKSPACE_NAME = "WeChat test workspace";
const AUTH = Object.freeze({ authorization: "Bearer clerk-session" });

interface Actor {
  readonly userId: string;
  readonly orgId: string;
}

interface QrStatusReply {
  readonly status: string;
  readonly bot_token?: string;
  readonly ilink_bot_id?: string;
  readonly ilink_user_id?: string;
  readonly baseurl?: string;
}

interface ReceiverStart {
  readonly connectionId: string;
  readonly generation: string;
}

interface SentText {
  readonly to: string;
  readonly contextToken: string | undefined;
  readonly text: string;
}

interface Tencent {
  readonly starts: ReceiverStart[];
  readonly sent: SentText[];
  /** Typing statuses sent while a Run is active (1 on, 2 off). */
  readonly typing: number[];
  readonly verifyCodes: (string | null)[];
  qrRequests: number;
  sendStatus: number;
  qrStatus: (verifyCode: string | null) => QrStatusReply;
}

function confirmed(scanner: string): QrStatusReply {
  return {
    status: "confirmed",
    bot_token: `private-bot-token-${scanner}`,
    ilink_bot_id: `bot-${scanner}`,
    ilink_user_id: scanner,
    baseurl: TENCENT,
  };
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function readSentText(body: unknown): SentText {
  if (!isRecord(body) || !isRecord(body.msg)) {
    throw new Error("Unexpected WeChat sendmessage body");
  }
  const msg = body.msg;
  const items = Array.isArray(msg.item_list) ? msg.item_list : [];
  const first: unknown = items[0];
  const text =
    isRecord(first) &&
    isRecord(first.text_item) &&
    typeof first.text_item.text === "string"
      ? first.text_item.text
      : "";
  return {
    to: typeof msg.to_user_id === "string" ? msg.to_user_id : "",
    contextToken:
      typeof msg.context_token === "string" ? msg.context_token : undefined,
    text,
  };
}

function readStart(body: unknown): ReceiverStart {
  if (
    !isRecord(body) ||
    typeof body.connectionId !== "string" ||
    typeof body.generation !== "string"
  ) {
    throw new Error("Unexpected receiver start body");
  }
  return { connectionId: body.connectionId, generation: body.generation };
}

function installWechat(): Tencent {
  mockEnv("WECHAT_GATEWAY_URL", GATEWAY);
  mockEnv("WECHAT_GATEWAY_SECRET", randomBytes(32).toString("hex"));
  mockEnv("WECHAT_GATEWAY_CONTROL_SECRET", randomBytes(32).toString("hex"));
  mockEnv("APP_URL", APP_URL);
  const tencent: Tencent = {
    starts: [],
    sent: [],
    typing: [],
    verifyCodes: [],
    qrRequests: 0,
    sendStatus: 200,
    qrStatus: () => {
      return { status: "wait" };
    },
  };
  server.use(
    http.post(`${GATEWAY}/start`, async ({ request }) => {
      tencent.starts.push(readStart(await request.json()));
      return HttpResponse.json({});
    }),
    http.post(`${GATEWAY}/stop`, () => {
      return HttpResponse.json({});
    }),
    http.post(`${TENCENT}/ilink/bot/get_bot_qrcode`, () => {
      tencent.qrRequests += 1;
      return HttpResponse.json({
        qrcode: `qr-${randomUUID()}`,
        qrcode_img_content: "https://weixin.qq.com/test-qr",
      });
    }),
    http.get(`${TENCENT}/ilink/bot/get_qrcode_status`, ({ request }) => {
      const verifyCode = new URL(request.url).searchParams.get("verify_code");
      tencent.verifyCodes.push(verifyCode);
      return HttpResponse.json(tencent.qrStatus(verifyCode));
    }),
    http.post(`${TENCENT}/ilink/bot/sendmessage`, async ({ request }) => {
      tencent.sent.push(readSentText(await request.json()));
      if (tencent.sendStatus !== 200) {
        return new HttpResponse(null, { status: tencent.sendStatus });
      }
      return HttpResponse.json({ ret: 0, message_id: `sent-${randomUUID()}` });
    }),
    // Typing during a Run: a per-conversation ticket, then on/off statuses.
    http.post(`${TENCENT}/ilink/bot/getconfig`, () => {
      return HttpResponse.json({ ret: 0, typing_ticket: "typing-ticket" });
    }),
    http.post(`${TENCENT}/ilink/bot/sendtyping`, async ({ request }) => {
      const body: unknown = await request.json();
      if (isRecord(body) && typeof body.status === "number") {
        tencent.typing.push(body.status);
      }
      return HttpResponse.json({ ret: 0 });
    }),
  );
  return tencent;
}

async function newMember(
  options: { readonly orgId?: string; readonly wechat?: boolean } = {},
): Promise<Actor> {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: options.orgId ?? `org_${randomUUID()}`,
  };
  await joinWorkspace(actor);
  if (options.wechat !== false) {
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.WechatIntegration]: true,
    });
  }
  return actor;
}

async function joinWorkspace(actor: Actor): Promise<void> {
  await directory.set(
    seedOrgMembership$,
    { ...actor, name: WORKSPACE_NAME, membershipId: `orgmem_${randomUUID()}` },
    context.signal,
  );
}

function signIn(actor: Actor): typeof AUTH {
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  return AUTH;
}

function waitForProviderRequestAbort(request: Request): Promise<void> {
  if (request.signal.aborted) {
    return Promise.resolve();
  }
  const aborted = createDeferredPromise<void>(context.signal);
  request.signal.addEventListener(
    "abort",
    () => {
      aborted.resolve();
    },
    { once: true },
  );
  return aborted.promise;
}

function wechatApi() {
  return setupApp({ context, routes: integrationsWechatRoutes })(
    integrationsWechatContract,
  );
}

function messagesApi() {
  return setupApp({ context, routes: integrationsWechatMessagesRoutes })(
    integrationsWechatMessagesContract,
  );
}

async function expectNoNativeAccess(actor: Actor, channelId: string) {
  await expect(
    accept(messagesApi().listChannels({ headers: signIn(actor) }), [200]),
  ).resolves.toMatchObject({ body: { channels: [] } });
  await accept(
    messagesApi().history({ headers: signIn(actor), query: { channelId } }),
    [404],
  );
  await accept(
    messagesApi().sendMessage({
      headers: signIn(actor),
      body: { channelId, operationId: randomUUID(), text: "Hello" },
    }),
    [404],
  );
}

function receiverApi() {
  return setupApp({ context, routes: wechatReceiverRoutes })(
    wechatReceiverContract,
  );
}

function gatewayHeaders(body: unknown) {
  const timestamp = String(Math.floor(now() / 1000));
  const signature = createHmac("sha256", env("WECHAT_GATEWAY_SECRET") ?? "")
    .update(`${timestamp}.${JSON.stringify(body)}`)
    .digest("hex");
  return {
    "x-wechat-timestamp": timestamp,
    "x-wechat-signature": signature,
  };
}

async function startAttempt(actor: Actor): Promise<string> {
  const attempt = await accept(
    wechatApi().connect({ headers: signIn(actor) }),
    [200],
  );
  return attempt.body.id;
}

async function poll(actor: Actor, id: string, verifyCode?: string) {
  return await accept(
    wechatApi().poll({
      headers: signIn(actor),
      body: verifyCode ? { id, verifyCode } : { id },
    }),
    [200, 409],
  );
}

async function connectByQr(
  tencent: Tencent,
  actor: Actor,
  scanner: string,
): Promise<ReceiverStart> {
  const id = await startAttempt(actor);
  tencent.qrStatus = () => {
    return confirmed(scanner);
  };
  const polled = await poll(actor, id);
  expect(polled.body).toStrictEqual({ status: "connected" });
  const start = tencent.starts.at(-1);
  if (!start) {
    throw new Error("No receiver started");
  }
  return start;
}

async function disconnect(
  tencent: Tencent,
  actor: Actor,
): Promise<ReceiverStart> {
  await accept(
    wechatApi().disconnect({ headers: signIn(actor), body: undefined }),
    [204],
  );
  const start = tencent.starts.at(-1);
  if (!start) {
    throw new Error("No receiver refreshed");
  }
  return start;
}

async function status(actor: Actor) {
  return (await accept(wechatApi().status({ headers: signIn(actor) }), [200]))
    .body;
}

async function bootstrap(connectionId: string, generation?: string) {
  const body = generation ? { connectionId, generation } : { connectionId };
  return (
    await accept(
      receiverApi().bootstrap({ headers: gatewayHeaders(body), body }),
      [200],
    )
  ).body;
}

function ownerMessage(scanner: string, messageId: string): WechatMessage {
  return {
    message_id: messageId,
    from_user_id: scanner,
    to_user_id: `bot-${scanner}`,
    message_type: 1,
    create_time_ms: now(),
    context_token: `context-${messageId}`,
    item_list: [{ type: 1, text_item: { text: "A private incoming message" } }],
  };
}

async function deliver(
  receiver: ReceiverStart,
  messages: readonly WechatMessage[],
) {
  const body = {
    connectionId: receiver.connectionId,
    generation: receiver.generation,
    updates: { get_updates_buf: `cursor-${randomUUID()}`, msgs: [...messages] },
  };
  return (
    await accept(
      receiverApi().deliver({ headers: gatewayHeaders(body), body }),
      [200],
    )
  ).body;
}

function reconnectToken(text: string): string {
  const link = text.split(/\s+/u).find((word) => {
    return URL.canParse(word) && new URL(word).pathname === "/settings/wechat";
  });
  const token = link ? new URL(link).searchParams.get("token") : null;
  if (!token) {
    throw new Error("No reconnect link in the notice");
  }
  return token;
}

async function connectedThenDisconnected(tencent: Tencent, actor: Actor) {
  const scanner = `scanner-${actor.userId}`;
  const first = await connectByQr(tencent, actor, scanner);
  const detached = await disconnect(tencent, actor);
  return { scanner, first, detached };
}

async function receiveReconnectLink(
  tencent: Tencent,
  scanner: string,
  detached: ReceiverStart,
): Promise<string> {
  await deliver(detached, [ownerMessage(scanner, `message-${randomUUID()}`)]);
  const notice = tencent.sent.at(-1);
  if (!notice) {
    throw new Error("No reconnect notice sent");
  }
  return reconnectToken(notice.text);
}

describe("WeChat QR owner binding", () => {
  it("integrations-wechat-027 refuses to start a QR when the WeChat switch is off", async () => {
    const tencent = installWechat();
    const member = await newMember({ wechat: false });

    await accept(wechatApi().connect({ headers: signIn(member) }), [403]);
    expect(tencent.qrRequests).toBe(0);
  });

  it("integrations-wechat-023 handles verification and publishes only a sanitized connection status", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const scanner = `scanner-${member.userId}`;

    const attempt = await accept(
      wechatApi().connect({ headers: signIn(member) }),
      [200],
    );
    expect(attempt.body.qrContent).toBe("https://weixin.qq.com/test-qr");
    expect(JSON.stringify(attempt.body)).not.toContain("private-bot-token");

    tencent.qrStatus = (verifyCode) => {
      return verifyCode === "123456"
        ? confirmed(scanner)
        : { status: "need_verifycode" };
    };
    await expect(poll(member, attempt.body.id)).resolves.toMatchObject({
      body: { status: "verification_required" },
    });
    expect(
      publishedChannelMessages(context.mocks, "wechat:changed"),
    ).toStrictEqual([]);
    await expect(
      poll(member, attempt.body.id, "123456"),
    ).resolves.toMatchObject({ body: { status: "connected" } });
    expect(
      publishedChannelMessages(context.mocks, "wechat:changed"),
    ).toStrictEqual([
      {
        channel: `user-org:${member.userId}:${member.orgId}:member`,
        payload: null,
      },
    ]);
    expect(tencent.verifyCodes).toStrictEqual([null, "123456"]);
    expect(tencent.starts).toHaveLength(1);

    await expect(status(member)).resolves.toStrictEqual({
      status: "active",
      configured: true,
      binding: {
        workspace: { id: member.orgId, name: WORKSPACE_NAME },
        accountId: scanner,
      },
    });

    await accept(
      wechatApi().disconnect({ headers: signIn(member), body: undefined }),
      [204],
    );
    await expect(status(member)).resolves.toMatchObject({
      status: "disconnected",
    });
  });

  it("integrations-wechat-024 a replacement attempt makes an older QR unable to bind", async () => {
    const tencent = installWechat();
    const member = await newMember();
    tencent.qrStatus = () => {
      return confirmed(`scanner-${member.userId}`);
    };

    const first = await startAttempt(member);
    const second = await startAttempt(member);

    await expect(poll(member, first)).resolves.toMatchObject({
      body: { status: "expired" },
    });
    expect(tencent.starts).toHaveLength(0);
    await expect(poll(member, second)).resolves.toMatchObject({
      body: { status: "connected" },
    });
  });

  it("integrations-wechat-025 cancellation prevents late confirmation and does not start a receiver", async () => {
    const tencent = installWechat();
    const member = await newMember();

    const id = await startAttempt(member);
    await accept(
      wechatApi().cancel({ headers: signIn(member), body: { id } }),
      [204],
    );
    tencent.qrStatus = () => {
      return confirmed(`scanner-${member.userId}`);
    };

    await expect(poll(member, id)).resolves.toMatchObject({
      body: { status: "expired" },
    });
    expect(tencent.starts).toHaveLength(0);
  });

  it("integrations-wechat-026 another owner cannot poll or cancel the original owner's QR", async () => {
    const tencent = installWechat();
    const owner = await newMember();
    const other = await newMember({ orgId: owner.orgId });
    const id = await startAttempt(owner);

    await expect(poll(other, id)).resolves.toMatchObject({
      body: { status: "expired" },
    });
    await accept(
      wechatApi().cancel({ headers: signIn(other), body: { id } }),
      [204],
    );

    tencent.qrStatus = () => {
      return confirmed(`scanner-${owner.userId}`);
    };
    await expect(poll(owner, id)).resolves.toMatchObject({
      body: { status: "connected" },
    });
    expect(tencent.starts).toHaveLength(1);
  });

  it("integrations-wechat-029 does not replace the existing owner when the same scanner connects elsewhere", async () => {
    const tencent = installWechat();
    const first = await newMember();
    const scanner = `scanner-${first.userId}`;
    await connectByQr(tencent, first, scanner);
    const startsBefore = tencent.starts.length;
    const second = await newMember();

    const id = await startAttempt(second);
    tencent.qrStatus = () => {
      return confirmed(scanner);
    };
    const polled = await poll(second, id);

    expect(polled.status).toBe(409);
    expect(tencent.starts).toHaveLength(startsBefore);
    await expect(status(second)).resolves.toMatchObject({
      status: "disconnected",
    });
  });

  it("integrations-wechat-054 keeps polling after an idle 40-second QR status deadline and binds on confirmation", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const scanner = `scanner-${member.userId}`;
    const id = await startAttempt(member);
    const deadline = requestDeadline(40_000);

    server.use(
      http.get(
        `${TENCENT}/ilink/bot/get_qrcode_status`,
        async ({ request }) => {
          deadline.expire();
          await waitForProviderRequestAbort(request);
          return HttpResponse.json(confirmed(scanner));
        },
      ),
    );

    await expect(
      deadline.run(() => {
        return poll(member, id);
      }),
    ).resolves.toMatchObject({
      status: 200,
      body: { status: "waiting" },
    });
    expect(tencent.starts).toHaveLength(0);

    server.use(
      http.get(`${TENCENT}/ilink/bot/get_qrcode_status`, () => {
        return HttpResponse.json(confirmed(scanner));
      }),
    );

    await expect(poll(member, id)).resolves.toMatchObject({
      status: 200,
      body: { status: "connected" },
    });
    expect(tencent.starts).toHaveLength(1);
    await expect(status(member)).resolves.toMatchObject({
      status: "active",
      binding: { accountId: scanner },
    });
  });

  it("integrations-wechat-055 completes an in-flight idle QR poll as waiting after cancellation without starting a receiver", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const id = await startAttempt(member);
    const deadline = requestDeadline(40_000);
    const pollEntered = createDeferredPromise<void>(context.signal);

    server.use(
      http.get(
        `${TENCENT}/ilink/bot/get_qrcode_status`,
        async ({ request }) => {
          pollEntered.resolve();
          await waitForProviderRequestAbort(request);
          return HttpResponse.json(confirmed(`scanner-${member.userId}`));
        },
      ),
    );

    const pendingPoll = deadline.run(() => {
      return poll(member, id);
    });
    await pollEntered.promise;
    await accept(
      wechatApi().cancel({ headers: signIn(member), body: { id } }),
      [204],
    );
    deadline.expire();

    await expect(pendingPoll).resolves.toMatchObject({
      status: 200,
      body: { status: "waiting" },
    });
    expect(tencent.starts).toHaveLength(0);
    await expect(poll(member, id)).resolves.toMatchObject({
      status: 200,
      body: { status: "expired" },
    });
  });

  it("integrations-wechat-056 keeps verify-code timeouts and provider failures visible instead of reporting waiting", async () => {
    installWechat();
    const member = await newMember();
    const id = await startAttempt(member);
    const deadline = requestDeadline(40_000);

    server.use(
      http.get(
        `${TENCENT}/ilink/bot/get_qrcode_status`,
        async ({ request }) => {
          deadline.expire();
          await waitForProviderRequestAbort(request);
          return HttpResponse.json({ status: "wait" });
        },
      ),
    );

    await expect(
      deadline.run(() => {
        return wechatApi().poll({
          headers: signIn(member),
          body: { id, verifyCode: "123456" },
        });
      }),
    ).rejects.toThrow("Unknown response status 500");

    for (const response of [
      () => {
        return new HttpResponse(null, { status: 504 });
      },
      () => {
        return HttpResponse.json({ ret: -1 });
      },
      () => {
        return HttpResponse.error();
      },
    ]) {
      server.use(http.get(`${TENCENT}/ilink/bot/get_qrcode_status`, response));
      await expect(
        wechatApi().poll({ headers: signIn(member), body: { id } }),
      ).rejects.toThrow("Unknown response status 500");
    }
  });

  it.each(["AbortError", "TimeoutError"])(
    "integrations-wechat-057 propagates a caller-owned %s during QR polling instead of reporting waiting",
    async (name) => {
      installWechat();
      const member = await newMember();
      const id = await startAttempt(member);
      const entered = createDeferredPromise<void>(context.signal);
      const controller = new AbortController();
      const signal = AbortSignal.any([context.signal, controller.signal]);

      server.use(
        http.get(
          `${TENCENT}/ilink/bot/get_qrcode_status`,
          async ({ request }) => {
            entered.resolve();
            await waitForProviderRequestAbort(request);
            return HttpResponse.json({ status: "wait" });
          },
        ),
      );

      const app = setupApp({
        context,
        routes: integrationsWechatRoutes,
        signal,
        rethrowErrors: true,
      })(integrationsWechatContract);
      const reason = new DOMException("Instance stopped", name);
      const pending = settleIncludingAbort(
        app.poll({ headers: signIn(member), body: { id } }),
      );
      await entered.promise;
      controller.abort(reason);

      await expect(pending).resolves.toStrictEqual({
        ok: false,
        error: reason,
      });
    },
  );

  it("integrations-wechat-030 stops authenticated receiver requests for missing bindings and rejects forged requests", async () => {
    installWechat();
    const body = { connectionId: randomUUID() };

    const valid = await bootstrap(body.connectionId);
    expect(valid).toStrictEqual({ active: false });

    await accept(
      receiverApi().bootstrap({
        headers: {
          ...gatewayHeaders(body),
          "x-wechat-signature": "0".repeat(64),
        },
        body,
      }),
      [401],
    );
  });
});

test("sends the original WeChat note in one message at the provider limit", async () => {
  const tencent = installWechat();
  const owner = await newMember();
  const scanner = `scanner-${owner.userId}`;
  const receiver = await connectByQr(tencent, owner, scanner);
  await deliver(receiver, [ownerMessage(scanner, "request-notes")]);
  const token = await runs.okouToken(owner);
  const text = "字".repeat(2000);
  const sent = await accept(
    messagesApi().sendMessage({
      headers: { authorization: `Bearer ${token}` },
      body: {
        channelId: receiver.connectionId,
        operationId: randomUUID(),
        text,
      },
    }),
    [200],
  );
  expect(sent.body.messages).toHaveLength(1);
  expect(tencent.sent.at(-1)).toMatchObject({ to: scanner, text });
});

test("integrations-wechat-033 native WeChat commands isolate users and workspaces and honor live revocation", async () => {
  const tencent = installWechat();
  const owner = await newMember();
  const receiver = await connectByQr(tencent, owner, `scanner-${owner.userId}`);
  const colleague = await newMember({ orgId: owner.orgId });
  const ownerElsewhere = { userId: owner.userId, orgId: `org_${randomUUID()}` };
  await joinWorkspace(ownerElsewhere);
  await updateFeatureSwitchesForUser(context, ownerElsewhere, {
    [FeatureSwitchKey.WechatIntegration]: true,
  });

  await expectNoNativeAccess(colleague, receiver.connectionId);
  await expectNoNativeAccess(ownerElsewhere, receiver.connectionId);

  const query = { channelId: receiver.connectionId };
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WechatIntegration]: false,
  });
  await expect(
    accept(messagesApi().history({ headers: signIn(owner), query }), [403]),
  ).resolves.toMatchObject({ status: 403 });
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.WechatIntegration]: true,
  });
  await directory.set(deleteOrgMembership$, owner, context.signal);
  await expect(
    accept(messagesApi().history({ headers: signIn(owner), query }), [403]),
  ).resolves.toMatchObject({ status: 403 });
});

function installWechatFileStorage() {
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const r2 = `${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`;
  server.use(
    http.put(
      `https://${env("R2_HOSTED_SITES_BUCKET_NAME")}.${r2}/artifact-references/*`,
      async ({ request }) => {
        const bytes = await request.arrayBuffer();
        const url = new URL(request.url);
        server.use(
          http.get(url.origin + url.pathname, () => {
            return new HttpResponse(bytes, { headers: { ETag: '"v1"' } });
          }),
        );
        return new HttpResponse(null);
      },
    ),
  );
  installHostedUploadTransport(context, {
    addObject({ bucket, key, body, size }) {
      const url = `https://${bucket}.${r2}/${key}`;
      server.use(
        http.head(url, () => {
          return new HttpResponse(null, {
            headers: { "Content-Length": String(size) },
          });
        }),
        http.get(url, () => {
          return new HttpResponse(body);
        }),
      );
    },
  });
}

describe("WeChat attachment delivery in workerd", () => {
  let createWorker: TestWorkerFactory;
  let runtime: ReturnType<TestWorkerFactory>;

  beforeAll(async () => {
    createWorker = await compileTestWorker(`
      import { createAppWithRoutes } from "./src/app-factory-core";
      import { integrationsWechatFileRoutes } from "./src/signals/routes/integrations-wechat-files";
      import { mockEnv } from "./src/lib/env";
      import { setSecretKmsClientForTests } from "./src/lib/secret-kms-client";
      import { createApiTestKmsClient } from "./src/__tests__/secret-kms";
      setSecretKmsClientForTests(createApiTestKmsClient());
      export default {
        fetch(request, bindings) {
          mockEnv("DATABASE_URL", bindings.HYPERDRIVE.connectionString);
          const app = createAppWithRoutes({
            routes: integrationsWechatFileRoutes,
            signal: request.signal,
          });
          return app.fetch(request);
        },
      };
    `);
  });

  beforeEach(() => {
    // Miniflare requires a password even for the CI PostgreSQL service with trust auth.
    const database = new URL(env("DATABASE_URL"));
    database.password ||= "postgres";
    runtime = createWorker({
      name: "wechat-outbound",
      hyperdrives: { HYPERDRIVE: database.href },
      bindings: {
        API_VALIDATED_ENV: JSON.stringify({
          ...apiTestEnvironment,
          APP_URL,
          AXIOM_TOKEN_TELEMETRY: undefined,
          SECRETS_KMS_KEY_ID: env("SECRETS_KMS_KEY_ID"),
        }),
      },
      async outboundService(request) {
        const response = await getResponse(
          server.listHandlers().filter((handler) => {
            return handler instanceof HttpHandler;
          }),
          request,
        );
        if (!response) {
          throw new Error(
            `Unhandled Worker request to ${new URL(request.url).origin}`,
          );
        }
        return response;
      },
    });
    return () => {
      return runtime.dispose();
    };
  });

  it("delivers a WeChat file that the recipient can decrypt", async () => {
    useClerkMembershipHttp();
    const tencent = installWechat();
    const member = await newMember();
    const auth = createAuthOrgBddApi(context);
    const { token } = await auth.createCliToken(auth.user(member));
    const scanner = `scanner-${randomUUID()}`;
    const receiver = await connectByQr(tencent, member, scanner);
    const incoming = ownerMessage(scanner, randomUUID());
    await expect(deliver(receiver, [incoming])).resolves.toStrictEqual({
      active: true,
    });

    const file = Buffer.from("WeChat attachment with a partial final block.");
    const channelId = receiver.connectionId;
    const headers = { authorization: `Bearer ${token}` };
    installWechatFileStorage();
    const uploads = setupApp({ context, routes: integrationsWechatFileRoutes })(
      integrationsWechatUploadInitContract,
    );
    const contentType = "text/plain";
    const { body: upload } = await accept(
      uploads.init({
        headers,
        body: {
          channelId,
          filename: "notes.txt",
          contentType,
          length: file.length,
          checksumSha256: createHash("sha256").update(file).digest("hex"),
        },
      }),
      [200],
    );
    const put = await fetch(upload.uploadUrl, {
      method: "PUT",
      headers: { ...upload.uploadHeaders, "Content-Type": contentType },
      body: file,
    });
    expect(put.status).toBe(200);

    const download = randomUUID();
    let encrypted: Buffer | undefined;
    let sent: unknown;
    server.use(
      http.post(`${TENCENT}/ilink/bot/getuploadurl`, () => {
        return HttpResponse.json({ ret: 0, upload_param: "upload" });
      }),
      http.post(
        "https://novac2c.cdn.weixin.qq.com/c2c/upload",
        async ({ request }) => {
          encrypted = Buffer.from(await request.arrayBuffer());
          return new HttpResponse(null, {
            headers: { "x-encrypted-param": download },
          });
        },
      ),
      http.post(`${TENCENT}/ilink/bot/sendmessage`, async ({ request }) => {
        sent = await request.json();
        return HttpResponse.json({ ret: 0, message_id: "123" });
      }),
    );

    const { complete } = integrationsWechatUploadCompleteContract;
    const response = await runtime.dispatchFetch(
      `https://api.test${complete.path}`,
      {
        method: complete.method,
        headers: { ...headers, "Content-Type": "application/json" },
        body: JSON.stringify({ assetId: upload.assetId, channelId }),
      },
    );
    const result: unknown = await response.json();
    expect(response.status, JSON.stringify(result)).toBe(200);
    const completed = complete.responses[200].parse(result);
    expect(completed).toMatchObject({
      assetId: upload.assetId,
      url: upload.url,
    });
    const { delivery } = completed;
    assert(delivery.status === "delivered", "WeChat did not confirm delivery");
    expect(delivery.channelId).toBe(channelId);
    const history = await accept(
      messagesApi().history({ headers, query: { channelId } }),
      [200],
    );
    expect(history.body.messages).toContainEqual(
      expect.objectContaining({
        id: delivery.messageId,
        status: "sent",
        direction: "outbound",
        providerMessageId: "123",
      }),
    );

    const { msg } = object({
      msg: wechatMessageSchema.omit({ message_id: true }),
    }).parse(sent);
    expect(msg).toMatchObject({
      to_user_id: scanner,
      context_token: incoming.context_token,
      item_list: [
        {
          type: 4,
          file_item: {
            file_name: "notes.txt",
            media: { encrypt_query_param: download },
          },
        },
      ],
    });
    const key = msg.item_list?.[0]?.file_item?.media?.aes_key;
    assert(
      key && encrypted,
      "Expected the recipient key and the uploaded ciphertext",
    );
    const hex = Buffer.from(key, "base64").toString("ascii");
    const decipher = createDecipheriv(
      "aes-128-ecb",
      Buffer.from(hex, "hex"),
      null,
    );
    expect(
      Buffer.concat([decipher.update(encrypted), decipher.final()]),
    ).toStrictEqual(file);
  });
});

describe("WeChat system notices", () => {
  it.each([200, 503])(
    "notifies the WeChat sender once and delivers the result after a queue notice returns HTTP %i",
    async (noticeStatus) => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      const tencent = installWechat();
      const member = await newMember();
      const actor = createBddApi(context).user(member);
      const owner = await publicChatActor(context, { actor });
      const scanner = `scanner-${member.userId}`;
      const receiver = await connectByQr(tencent, member, scanner);
      const blocking = await owner.sendChatRun(actor, {
        prompt: "Occupy the only computer",
      });
      const { sandboxHeaders } = await owner.runExecution(blocking.runId);
      const message = ownerMessage(scanner, "waiting");
      const sentBefore = tencent.sent.length;
      tencent.sendStatus = noticeStatus;
      await expect(deliver(receiver, [message])).resolves.toStrictEqual({
        active: true,
      });
      tencent.sendStatus = 200;
      await deliver(receiver, [message]);
      expect(tencent.sent.slice(sentBefore)).toMatchObject([
        {
          to: scanner,
          contextToken: message.context_token,
          text: expect.stringContaining(
            `View computers: ${APP_URL}/?pnl_type=queue`,
          ),
        },
      ]);

      await completePublicClaudeRun(
        context,
        blocking,
        sandboxHeaders,
        "Finished",
      );
      const queued = await createRunsApi(context).nextReceivedExecution(
        owner.runnerGroup,
      );
      owner.rememberExecution(queued.runId, queued.sandboxToken);
      const threadId = executionEnvironment(queued).OKOU_CHAT_THREAD_ID;
      assert.isDefined(threadId);
      await completePublicClaudeRun(
        context,
        { runId: queued.runId, threadId },
        { authorization: `Bearer ${queued.sandboxToken}` },
        "Here is your requested report",
      );
      expect(tencent.sent.slice(sentBefore)).toMatchObject([
        { text: expect.stringContaining("Your task is queued") },
        {
          to: scanner,
          contextToken: message.context_token,
          text: expect.stringContaining("Here is your requested report"),
        },
      ]);
    },
  );

  it("integrations-wechat-034 keeps only reconnect replies after disconnect, deduplicates retries and revokes native access", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { scanner, first, detached } = await connectedThenDisconnected(
      tencent,
      member,
    );
    const sentBefore = tencent.sent.length;
    const message = ownerMessage(scanner, "owner-message-1");

    await expect(deliver(detached, [message])).resolves.toStrictEqual({
      active: true,
    });
    expect(tencent.sent).toHaveLength(sentBefore + 1);
    const reply = tencent.sent.at(-1);
    expect(reply?.to).toBe(scanner);
    expect(reply?.contextToken).toBe("context-owner-message-1");
    expect(reply?.text).toContain(
      "https://app.okou.test/settings/wechat?token=",
    );
    expect(reply?.text).not.toContain("A private incoming message");

    await disconnect(tencent, member);
    await deliver(detached, [message]);
    expect(tencent.sent).toHaveLength(sentBefore + 1);
    await deliver(detached, [ownerMessage(scanner, "owner-message-2")]);
    expect(tencent.sent).toHaveLength(sentBefore + 2);

    await expectNoNativeAccess(member, first.connectionId);
    expect(tencent.sent).toHaveLength(sentBefore + 2);

    const renewed = await connectByQr(tencent, member, scanner);
    expect(renewed.connectionId).not.toBe(first.connectionId);
    await expect(bootstrap(first.connectionId)).resolves.toStrictEqual({
      active: false,
    });
    const history = await accept(
      messagesApi().history({
        headers: signIn(member),
        query: { channelId: renewed.connectionId },
      }),
      [200],
    );
    expect(history.body.messages).toHaveLength(1);
    expect(history.body.messages[0]).toMatchObject({ direction: "outbound" });
    expect(history.body.messages[0]?.content).toContain("You're connected");
  });

  it("integrations-wechat-038 allows a verified scanner to move to a new owner only after disconnect", async () => {
    const tencent = installWechat();
    const first = await newMember();
    const { scanner, first: old } = await connectedThenDisconnected(
      tencent,
      first,
    );
    const startsBefore = tencent.starts.length;
    const second = await newMember();

    const id = await startAttempt(second);
    tencent.qrStatus = () => {
      return confirmed(scanner);
    };
    const polled = await poll(second, id);

    expect(polled.status).toBe(200);
    expect(tencent.starts).toHaveLength(startsBefore + 1);
    expect(tencent.starts.at(-1)?.connectionId).not.toBe(old.connectionId);
    await expect(bootstrap(old.connectionId)).resolves.toStrictEqual({
      active: false,
    });
  });

  it("integrations-wechat-040 can bind a different scanner after disconnect", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { first } = await connectedThenDisconnected(tencent, member);

    const id = await startAttempt(member);
    tencent.qrStatus = () => {
      return confirmed(`other-scanner-${member.userId}`);
    };
    const polled = await poll(member, id);

    expect(polled.status).toBe(200);
    expect(tencent.starts.at(-1)?.connectionId).not.toBe(first.connectionId);
    await expect(bootstrap(first.connectionId)).resolves.toStrictEqual({
      active: false,
    });
  });

  it("integrations-wechat-041 stops the detached receiver when membership is revoked or Tencent expires the session", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { detached } = await connectedThenDisconnected(tencent, member);

    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.WechatIntegration]: false,
    });
    await expect(bootstrap(detached.connectionId)).resolves.toStrictEqual({
      active: false,
    });
    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.WechatIntegration]: true,
    });
    await directory.set(deleteOrgMembership$, member, context.signal);
    await expect(bootstrap(detached.connectionId)).resolves.toStrictEqual({
      active: false,
    });
    await joinWorkspace(member);

    const session = await bootstrap(detached.connectionId);
    if (!session.active) {
      throw new Error("Restored receiver was not active");
    }
    const expired = {
      connectionId: detached.connectionId,
      generation: session.generation,
    };
    await expect(
      accept(
        receiverApi().expire({
          headers: gatewayHeaders(expired),
          body: expired,
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { active: false } });
    await expect(bootstrap(detached.connectionId)).resolves.toStrictEqual({
      active: false,
    });
    await expect(status(member)).resolves.toMatchObject({
      status: "disconnected",
    });
  });
});

describe("WeChat reconnect links", () => {
  it("integrations-wechat-047 requires confirmation, restores without a new QR, and consumes concurrent and old links", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { scanner, first, detached } = await connectedThenDisconnected(
      tencent,
      member,
    );
    const token = await receiveReconnectLink(tencent, scanner, detached);
    const linkPayload = Buffer.from(
      token.split(".")[0] ?? "",
      "base64url",
    ).toString("utf8");
    expect(linkPayload).not.toContain("private-bot-token");
    expect(linkPayload).not.toContain("context-message-");
    expect(linkPayload).not.toContain(scanner);
    expect(tencent.sent).toHaveLength(2);
    const qrRequestsBefore = tencent.qrRequests;

    await expect(
      accept(
        wechatApi().reconnectStatus({
          headers: signIn(member),
          query: { token },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { available: true } });
    await expect(status(member)).resolves.toMatchObject({
      status: "disconnected",
    });

    const startsBefore = tencent.starts.length;
    const headers = signIn(member);
    const results = await Promise.all([
      accept(wechatApi().reconnect({ headers, body: { token } }), [204, 409]),
      accept(wechatApi().reconnect({ headers, body: { token } }), [204, 409]),
    ]);
    expect(
      results
        .map((result) => {
          return result.status;
        })
        .sort(),
    ).toStrictEqual([204, 409]);
    expect(tencent.qrRequests).toBe(qrRequestsBefore);
    expect(tencent.starts).toHaveLength(startsBefore + 1);
    expect(tencent.starts.at(-1)?.connectionId).toBe(first.connectionId);
    await expect(status(member)).resolves.toMatchObject({ status: "active" });
    expect(tencent.sent).toHaveLength(3);
    expect(tencent.sent[2]?.text).toContain("You're connected");
    expect(tencent.sent[2]?.contextToken).toBeUndefined();

    await disconnect(tencent, member);
    await expect(
      accept(
        wechatApi().reconnectStatus({
          headers: signIn(member),
          query: { token },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { available: false } });
    await accept(
      wechatApi().reconnect({ headers: signIn(member), body: { token } }),
      [409],
    );
  });

  it("integrations-wechat-048 rejects a different owner or workspace without exposing the binding", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { scanner, detached } = await connectedThenDisconnected(
      tencent,
      member,
    );
    const token = await receiveReconnectLink(tencent, scanner, detached);
    const other = await newMember();
    const sameUserElsewhere = { userId: member.userId, orgId: other.orgId };
    await joinWorkspace(sameUserElsewhere);
    await updateFeatureSwitchesForUser(context, sameUserElsewhere, {
      [FeatureSwitchKey.WechatIntegration]: true,
    });

    for (const actor of [other, sameUserElsewhere]) {
      await expect(
        accept(
          wechatApi().reconnectStatus({
            headers: signIn(actor),
            query: { token },
          }),
          [200],
        ),
      ).resolves.toMatchObject({ body: { available: false } });
      await accept(
        wechatApi().reconnect({ headers: signIn(actor), body: { token } }),
        [409],
      );
    }
  });

  it("integrations-wechat-049 rejects forged and expired links and accepts a newly issued link", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const { scanner, detached } = await connectedThenDisconnected(
      tencent,
      member,
    );
    const token = await receiveReconnectLink(tencent, scanner, detached);
    const [payload, signature] = token.split(".");
    const tampered = `${payload}x.${signature}`;

    await expect(
      accept(
        wechatApi().reconnectStatus({
          headers: signIn(member),
          query: { token: tampered },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { available: false } });
    await accept(
      wechatApi().reconnect({
        headers: signIn(member),
        body: { token: tampered },
      }),
      [409],
    );

    mockNow(now() + 10 * 60_000);
    await expect(
      accept(
        wechatApi().reconnectStatus({
          headers: signIn(member),
          query: { token },
        }),
        [200],
      ),
    ).resolves.toMatchObject({ body: { available: false } });
    await accept(
      wechatApi().reconnect({ headers: signIn(member), body: { token } }),
      [409],
    );

    const fresh = await receiveReconnectLink(tencent, scanner, detached);
    await accept(
      wechatApi().reconnect({
        headers: signIn(member),
        body: { token: fresh },
      }),
      [204],
    );
  });
});

describe("WeChat Workflow receiver", () => {
  it("integrations-wechat-053 bootstraps a receiver and renews without exposing credentials again", async () => {
    const tencent = installWechat();
    const member = await newMember();
    const scanner = `scanner-${member.userId}`;
    const receiver = await connectByQr(tencent, member, scanner);
    const body = { connectionId: receiver.connectionId };

    await accept(
      receiverApi().bootstrap({
        headers: {
          ...gatewayHeaders(body),
          "x-wechat-signature": "f".repeat(64),
        },
        body,
      }),
      [401],
    );

    const session = await bootstrap(receiver.connectionId);
    if (!session.active) {
      throw new Error("Receiver bootstrap was not active");
    }
    expect(session.session).toMatchObject({
      token: `private-bot-token-${scanner}`,
      cursor: "",
    });

    await expect(
      bootstrap(receiver.connectionId, session.generation),
    ).resolves.toStrictEqual({ active: true, generation: session.generation });
    await expect(status(member)).resolves.toStrictEqual({
      configured: true,
      status: "active",
      binding: {
        workspace: { id: member.orgId, name: WORKSPACE_NAME },
        accountId: scanner,
      },
    });
  });
});

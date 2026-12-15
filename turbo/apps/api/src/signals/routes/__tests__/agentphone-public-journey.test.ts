import { randomUUID } from "node:crypto";
import { integrationsPhoneDownloadFileContract } from "@okouai/api-contracts/contracts/integrations";
import { personalModelProvidersByTypeContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { server } from "../../../mocks/server";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { integrationsPhoneDownloadFileRoutes } from "../integrations-phone-download-file";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import {
  AGENTPHONE_BDD_AGENT_ID,
  bddGroupId,
  createAgentPhoneBddApi,
  uniqueConversationId,
  uniquePhoneHandle,
  type AgentPhoneProviderSend,
} from "./helpers/api-bdd-agentphone";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const integrations = createBddIntegrationApi(context);
const runners = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);

function byLink(message: AgentPhoneProviderSend) {
  return message.body?.split(/\s+/u).find((word) => {
    return (
      URL.canParse(word) && new URL(word).pathname === "/settings/agentphone"
    );
  });
}

function threadID(execution: RunnerExecutionInput) {
  const id = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!id) {
    throw new Error("Expected a public conversation thread");
  }
  return id;
}

async function phoneJourney(
  options: {
    readonly handle?: string;
    readonly rejectSend?: (
      message: AgentPhoneProviderSend,
    ) => string | undefined;
  } = {},
) {
  const handle = options.handle ?? uniquePhoneHandle();
  const phone = createAgentPhoneBddApi(context);
  const configure = () => {
    integrations.configureAgentPhoneProvider();
    integrations.configureAgentPhoneWebhook();
  };
  configure();
  const owner = await publicChatActor(context, {
    optionalEnvironmentNames: [
      "AGENTPHONE_API_BASE_URL",
      "AGENTPHONE_AGENT_ID",
      "AGENTPHONE_API_KEY",
      "AGENTPHONE_PHONE_NUMBER",
      "AGENTPHONE_WEBHOOK_SECRET",
    ],
    restoreEnvironment: configure,
    beforeWorkspaceCleanup: async (actor) => {
      await integrations.requestUnlinkAgentPhone(actor, [204, 404]);
    },
  });
  const capture = phone.captureAgentPhoneSends(options.rejectSend);
  phone.captureAgentPhoneReactions();
  const conversationId = uniqueConversationId();
  const groupId = bddGroupId(conversationId);
  function group(text: string, replyToMessageId?: string) {
    return phone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: handle,
      body: text,
      isGroup: true,
      conversationId,
      groupId,
      replyToMessageId,
    });
  }
  function direct(text: string, channel: "sms" | "imessage" = "imessage") {
    return phone.postAgentPhoneInboundMessage({
      channel,
      from: handle,
      body: text,
    });
  }
  async function redeem(link: string | undefined) {
    if (!link) {
      throw new Error("Expected the sender's private connection link");
    }
    const values = new URL(link).searchParams;
    await integrations.requestConnectAgentPhone(
      owner.actor,
      {
        phoneHandle: values.get("handle") ?? "",
        agentphoneAgentId: values.get("agent") ?? "",
        timestamp: Number(values.get("ts")),
        signature: values.get("sig") ?? "",
        channel: values.get("channel") ?? undefined,
      },
      [200],
    );
    await expect(
      integrations.getAgentPhoneLinkStatus(owner.actor),
    ).resolves.toMatchObject({
      linked: true,
      phoneHandle: handle,
    });
  }
  async function next() {
    const execution = await owner.run(() => {
      return runners.nextReceivedExecution(owner.runnerGroup);
    });
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  }
  return {
    handle,
    phone,
    owner,
    capture,
    groupId,
    group,
    direct,
    redeem,
    next,
  };
}

async function complete(execution: RunnerExecutionInput, answer?: string) {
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
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      completion: {
        cliAgentType:
          execution.cliAgentType === "codex" ? "codex" : "claude-code",
        cliAgentSessionId: `phone-${execution.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
      ...(answer ? { lastEventSequence: 1 } : {}),
    },
    headers,
    [200],
  );
  await flushWaitUntilForTest();
}

const voiceMemoConflict =
  "An audio attachment on an iMessage number is sent as a voice memo, which can't be combined with text or other attachments. Send the audio with an empty body, then send the text as a separate message.";

async function phoneUploadFromRun(
  filename: string,
  contentType: string,
  iMessageHandle?: string,
) {
  const journey = await phoneJourney({ handle: iMessageHandle });
  const { phone, owner, capture, handle } = journey;
  await owner.run(async () => {
    if (!iMessageHandle) {
      await phone.linkViaWebhookConnectPrompt(owner.actor, handle, capture);
      return;
    }
    const { body } = await integrations.requestCreateAgentPhoneLinkCode(
      owner.actor,
      [200],
    );
    await journey.direct(body.code);
    await expect(
      integrations.getAgentPhoneLinkStatus(owner.actor),
    ).resolves.toMatchObject({
      linked: true,
      phoneHandle: iMessageHandle,
    });
  });
  const { runId } = await owner.sendChatRun(owner.actor, {
    prompt: "Send the meeting notes to my connected phone",
    model: owner.model,
  });
  const { execution } = await owner.runExecution(runId);
  const token = okouTokenFromExecution(execution);
  const storage = phone.acceptAgentPhoneObjectStorage();
  const size = 1024;
  const { body } = await phone.requestPhoneUploadInitWithToken(
    token,
    { filename, contentType, length: size },
    [200],
  );
  expect(body.contentType).toBe(contentType);
  storage.addArtifactObject({ uploadId: body.uploadId, filename, size });
  return { ...journey, token, uploadId: body.uploadId };
}

test(
  "pf-255 delivers a voice memo and its unchanged caption separately to the same iMessage account",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const handle = `voice-${randomUUID()}@example.test`;
    const { phone, token, uploadId } = await phoneUploadFromRun(
      "briefing.m4a",
      "audio/mp4",
      handle,
    );
    const audioId = `apmsg_${randomUUID()}`;
    const captionId = `apmsg_${randomUUID()}`;
    const caption = "  The original briefing caption.  ";
    const requests: unknown[] = [];
    server.use(
      http.post(
        "https://api.agentphone.test/v1/messages",
        async ({ request }) => {
          requests.push(await request.json());
          return HttpResponse.json({
            id: requests.length === 1 ? audioId : captionId,
            channel: "imessage",
          });
        },
      ),
    );
    const { body } = await phone.requestPhoneUploadCompleteWithToken(
      token,
      { uploadId, caption, agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID },
      [200],
    );
    expect(body).toMatchObject({
      messageId: audioId,
      captionMessageId: captionId,
      toNumber: handle,
    });
    expect(requests).toStrictEqual([
      expect.objectContaining({
        to_number: handle,
        body: "",
        media_url: expect.any(String),
      }),
      { agent_id: AGENTPHONE_BDD_AGENT_ID, to_number: handle, body: caption },
    ]);
    const download = await phone.downloadPhoneFileRaw(token, audioId);
    expect(download.status).toBe(302);
    expect(download.headers.get("x-file-name")).toBe("briefing.m4a");
  },
);

test(
  "pf-266 retains the delivered voice memo receipt when the separate caption is rejected",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const handle = `voice-${randomUUID()}@example.test`;
    const { phone, token, uploadId } = await phoneUploadFromRun(
      "recap.m4a",
      "audio/mp4",
      handle,
    );
    const audioId = `apmsg_${randomUUID()}`;
    const caption = "Meeting recap";
    const requests: unknown[] = [];
    server.use(
      http.post(
        "https://api.agentphone.test/v1/messages",
        async ({ request }) => {
          requests.push(await request.json());
          return requests.length === 1
            ? HttpResponse.json({ id: audioId, channel: "imessage" })
            : HttpResponse.json(
                { detail: "Caption rejected" },
                { status: 422 },
              );
        },
      ),
    );
    const { body } = await phone.requestPhoneUploadCompleteWithToken(
      token,
      { uploadId, caption, agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID },
      [400],
    );
    expect(body).toMatchObject({
      delivery: "failed",
      acceptedMessages: [{ id: audioId }],
      error: { message: expect.stringContaining("Do not resend the audio.") },
    });
    expect(requests).toStrictEqual([
      expect.objectContaining({
        to_number: handle,
        body: "",
        media_url: expect.any(String),
      }),
      { agent_id: AGENTPHONE_BDD_AGENT_ID, to_number: handle, body: caption },
    ]);
  },
);

test(
  "pf-258 stops the replacement voice memo after the member disconnects their phone",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, phone, token, uploadId, handle } = await phoneUploadFromRun(
      "notes.m4a",
      "audio/mp4",
    );
    const posts: unknown[] = [];
    const caption = "Audio from the meeting";
    server.use(
      http.post(
        "https://api.agentphone.test/v1/messages",
        async ({ request }) => {
          posts.push(await request.json());
          if (posts.length === 1) {
            await integrations.requestUnlinkAgentPhone(owner.actor, [204]);
          }
          return HttpResponse.json(
            { detail: voiceMemoConflict },
            { status: 400 },
          );
        },
      ),
    );
    const { body } = await phone.requestPhoneUploadCompleteWithToken(
      token,
      { uploadId, caption, agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID },
      [502],
    );
    expect(body).toMatchObject({ delivery: "not_sent", acceptedMessages: [] });
    await expect(
      integrations.getAgentPhoneLinkStatus(owner.actor),
    ).resolves.toMatchObject({
      linked: false,
    });
    expect(posts).toStrictEqual([
      expect.objectContaining({
        to_number: handle,
        body: caption,
        media_url: expect.any(String),
      }),
    ]);
  },
);

test(
  "pf-259 leaves an ordinary PDF rejected after a voice memo transport error",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { phone, token, uploadId, handle } = await phoneUploadFromRun(
      "notes.pdf",
      "application/pdf",
    );
    const posts: unknown[] = [];
    const caption = "PDF meeting notes";
    server.use(
      http.post(
        "https://api.agentphone.test/v1/messages",
        async ({ request }) => {
          posts.push(await request.json());
          return HttpResponse.json(
            { detail: voiceMemoConflict },
            { status: 400 },
          );
        },
      ),
    );
    const { body } = await phone.requestPhoneUploadCompleteWithToken(
      token,
      { uploadId, caption, agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID },
      [400],
    );
    expect(body).toMatchObject({ delivery: "failed", acceptedMessages: [] });
    expect(posts).toStrictEqual([
      expect.objectContaining({
        to_number: handle,
        body: expect.stringContaining(caption),
        media_url: expect.any(String),
      }),
    ]);
  },
);

async function privateGroupLink(command: string, handle: string) {
  const flow = await phoneJourney({ handle });
  const original = await flow.group(command);
  const direct = flow.capture.messages.find((message) => {
    return message.toNumber === handle && byLink(message);
  });
  const notice = flow.capture.messages.find((message) => {
    return (
      message.toNumber === flow.groupId && message.replyToMessageId === original
    );
  });
  expect(direct?.replyToMessageId).toBeUndefined();
  expect(notice?.body).toContain("I've sent you a private connection link");
  expect(notice?.body).not.toContain("/settings/agentphone?");
  await flow.redeem(direct && byLink(direct));
  const followup = await flow.group("@Okou help me now");
  const run = await flow.next();
  expect(run.prompt.split("# Current message\n")).toStrictEqual([
    expect.stringContaining(original),
    "@Okou help me now",
  ]);
  expect(run.prompt).not.toContain("/settings/agentphone?");
  await complete(run, "Task completed successfully.");
  expect(flow.capture.messages).toContainEqual(
    expect.objectContaining({
      toNumber: flow.groupId,
      replyToMessageId: followup,
      body: expect.stringContaining("Task completed successfully."),
    }),
  );
}

test(
  "agentphone.bdd-060 keeps a phone connection link private before handling a group task",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      privateGroupLink("@Okou hello", uniquePhoneHandle()),
    ).resolves.toBeUndefined();
  },
);

test(
  "agentphone.bdd-061 sends an email handle its link privately before it can start group work",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(
      privateGroupLink("/connect @Okou", `person-${randomUUID()}@example.test`),
    ).resolves.toBeUndefined();
  },
);

test(
  "agentphone.bdd-062 gives a first-contact recipient a private reply path to link their phone",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const handle = uniquePhoneHandle();
    let contactEstablished = false;
    const flow = await phoneJourney({
      handle,
      rejectSend(message) {
        return !contactEstablished &&
          message.toNumber === handle &&
          byLink(message)
          ? "CONVERSATION_CONTENT_RESTRICTED"
          : undefined;
      },
    });
    const original = await flow.group("@Okou hello");
    expect(flow.capture.messages).toContainEqual(
      expect.objectContaining({
        toNumber: handle,
        replyToMessageId: undefined,
        body: expect.stringContaining("Reply here and I'll send you the link"),
      }),
    );
    const notice = flow.capture.messages.find((message) => {
      return message.replyToMessageId === original;
    });
    expect(notice?.body).toContain("Please reply there");
    expect(notice?.body).not.toContain("/settings/agentphone?");
    await expect(
      integrations.getAgentPhoneLinkStatus(flow.owner.actor),
    ).resolves.toMatchObject({ linked: false });
    contactEstablished = true;
    const privateMessage = await flow.direct("hi");
    const privateLink = flow.capture.messages.find((message) => {
      return (
        message.toNumber === handle &&
        message.replyToMessageId === privateMessage
      );
    });
    await flow.redeem(privateLink && byLink(privateLink));
    const followup = await flow.group("@Okou help me now");
    const run = await flow.next();
    expect(run.prompt.split("# Current message\n")).toStrictEqual([
      expect.stringContaining(original),
      "@Okou help me now",
    ]);
    expect(run.prompt).not.toContain("/settings/agentphone?");
    await complete(run, "Task completed successfully.");
    expect(flow.capture.messages).toContainEqual(
      expect.objectContaining({
        toNumber: flow.groupId,
        replyToMessageId: followup,
        body: expect.stringContaining("Task completed successfully."),
      }),
    );
  },
);

async function phoneCodexJourney() {
  const flow = await phoneJourney();
  const { actor } = flow.owner;
  async function connect() {
    mockCodexDeviceAuthProvider();
    const auth = createAuthDeviceApiActions(context);
    const started = await auth.requestCodexStart(actor, "personal", [200], {
      mode: "add",
    });
    if (started.status !== 200) {
      throw new Error("Expected the public Codex device flow");
    }
    await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
  }
  await Promise.all([
    flow.phone.linkViaWebhookConnectPrompt(actor, flow.handle, flow.capture),
    connect(),
  ]);
  return flow;
}

test(
  "agentphone.bdd-090 keeps an old SMS thread pinned and rejects a new message after its subscription is removed",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await phoneCodexJourney();
    const { actor, runnerGroup } = flow.owner;
    const choice = "gpt-6-astra";
    await integrations.updateUserModelPreference(actor, choice);
    await flow.direct("Review the release notes", "sms");
    const first = await flow.next();
    expect(executionEnvironment(first).OPENAI_MODEL).toBe(choice);
    await complete(first);

    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const headers = { authorization: "Bearer clerk-session" };
    await accept(
      setupApp({ context, routes: meModelProvidersDeleteRoutes })(
        personalModelProvidersByTypeContract,
      ).delete({
        headers,
        params: { type: "codex-oauth-token" },
      }),
      [204],
    );
    const prompt = "Use the system default for the follow-up";
    await flow.direct(prompt, "sms");
    await runners.heartbeatRunner(runnerGroup);
    await flushWaitUntilForTest();
    expect(runners.unobservedDispatches(runnerGroup)).toStrictEqual([]);

    const threadId = threadID(first);
    const [preference, metadata, events] = await Promise.all([
      integrations.readUserModelPreference(actor),
      createChatFilesBddApi(context).readThreadMetadata(actor, threadId),
      readProjectedChatEvents(context, { threadId, headers }),
    ]);
    expect(preference.selectedModel).toBe("auto");
    expect(metadata.selectedModel).toBe(choice);
    const rejections = events.filter(({ eventType }) => {
      return eventType === "input.rejected";
    });
    expect(rejections).toHaveLength(1);
    expect(rejections[0]).not.toHaveProperty("runId");
    expect(JSON.stringify(events)).toContain(prompt);
  },
);

test(
  "agentphone.bdd-091 preserves an SMS thread's captured service tier after the member clears the default",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await phoneCodexJourney();
    await integrations.updateUserModelPreference(
      flow.owner.actor,
      "gpt-6-astra",
      "priority",
    );
    await flow.direct("Start the release review", "sms");
    const first = await flow.next();
    await complete(first);
    await integrations.updateUserModelPreference(
      flow.owner.actor,
      "gpt-6-astra",
    );
    await flow.direct("Continue the release review", "sms");
    const next = await flow.next();
    expect(threadID(next)).toBe(threadID(first));
    for (const execution of [first, next]) {
      expect(executionEnvironment(execution)).toMatchObject({
        OPENAI_MODEL: "gpt-6-astra",
        OKOU_CODEX_SERVICE_TIER: "fast",
      });
    }
  },
);

test(
  "agentphone.bdd-096 rejects a pending SMS after the member unlinks the phone",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await phoneJourney();
    const { actor, runnerGroup } = flow.owner;
    await flow.phone.linkViaWebhookConnectPrompt(
      actor,
      flow.handle,
      flow.capture,
    );
    await flow.direct("Start the original task", "sms");
    const first = await flow.next();
    const pending = "Do not run this queued request after unlinking";
    const messageId = await flow.direct(pending, "sms");
    const { input } = await runners.nextSteerableInput(
      first.sandboxToken,
      first.runId,
    );
    expect(input?.prompt).toContain(pending);
    expect(input?.prompt).toContain(`Message ID: ${messageId}`);
    expect(input?.prompt).toContain(`User phone handle: ${flow.handle}`);
    expect(runners.unobservedDispatches(runnerGroup)).toStrictEqual([]);
    await integrations.requestUnlinkAgentPhone(actor, [204]);
    const sent = flow.capture.messages.length;
    await complete(first);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const events = await readProjectedChatEvents(context, {
      threadId: threadID(first),
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "input.rejected",
        error: "conflict",
      }),
    );
    expect(JSON.stringify(events)).toContain(pending);
    expect(runners.unobservedDispatches(runnerGroup)).toStrictEqual([]);
    expect(flow.capture.messages).toHaveLength(sent);
  },
);

async function phoneMedia(group: boolean) {
  const flow = await phoneJourney();
  await flow.phone.linkViaWebhookConnectPrompt(
    flow.owner.actor,
    flow.handle,
    flow.capture,
  );
  if (group) {
    await flow.group("Chart for the release");
  }
  const storage = flow.phone.acceptAgentPhoneObjectStorage();
  const current = await flow.owner.sendChatRun(flow.owner.actor, {
    prompt: "Send the release chart",
  });
  const execution = await flow.owner.executionInput(current.runId);
  const token = okouTokenFromExecution(execution);
  const prepared = await flow.phone.requestPhoneUploadInitWithToken(
    token,
    {
      filename: "release chart.png",
      contentType: "image/png",
      length: 123,
    },
    [200],
  );
  expect(prepared.body).toMatchObject({
    filename: "release_chart.png",
    contentType: "image/png",
    size: 123,
  });
  const file = new URL(prepared.body.fileUrl);
  expect(file.pathname).toMatch(/^\/artifacts\/[a-z0-9]{10}\.png$/u);
  storage.addArtifactObject({
    uploadId: prepared.body.uploadId,
    filename: prepared.body.filename,
    size: 123,
  });
  const delivery = await flow.phone.requestPhoneUploadCompleteWithToken(
    token,
    {
      uploadId: prepared.body.uploadId,
      caption: "Latest chart",
      agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID,
      ...(group ? { groupId: flow.groupId } : {}),
    },
    [200],
  );
  expect(delivery.body).toMatchObject({
    toNumber: group ? flow.groupId : flow.handle,
    mimetype: "image/png",
    size: 123,
  });
  expect(flow.capture.messages).toContainEqual(
    expect.objectContaining({
      toNumber: delivery.body.toNumber,
      body: expect.stringContaining("Latest chart"),
    }),
  );
  const download = setupApp({
    context,
    routes: integrationsPhoneDownloadFileRoutes,
  })(integrationsPhoneDownloadFileContract);
  const query = { file_id: delivery.body.messageId };
  const read = await accept(
    download.download({ headers: { authorization: `Bearer ${token}` }, query }),
    [302],
  );
  expect(read.headers.get("x-file-mimetype")).toBe("image/png");
  const destination = read.headers.get("location");
  expect(destination).toBeTruthy();
  await accept(download.download({ headers: {}, query }), [401]);
  return delivery.body;
}

test(
  "agentphone.bdd-142 sends and retrieves private phone media using the actual Web Run credential",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const delivery = await phoneMedia(false);
    expect(delivery.messageId).toBeTruthy();
  },
);

test(
  "agentphone.bdd-143 delivers private media to the linked member's iMessage group",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const delivery = await phoneMedia(true);
    expect(delivery.messageId).toBeTruthy();
  },
);

test(
  "agentphone.bdd-128 scopes a group reply anchor to the original iMessage conversation",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const flow = await phoneJourney();
    await flow.phone.linkViaWebhookConnectPrompt(
      flow.owner.actor,
      flow.handle,
      flow.capture,
    );
    const root = await flow.group("@Okou review the proposed release");
    const original = await flow.next();
    await complete(original, "The release looks ready.");
    const otherConversation = uniqueConversationId();
    await flow.phone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: flow.handle,
      body: "@Okou review the new release",
      isGroup: true,
      groupId: bddGroupId(otherConversation),
      conversationId: otherConversation,
      replyToMessageId: root,
    });
    const other = await flow.next();
    expect(threadID(other)).not.toBe(threadID(original));
    expect(other.nativeContinuation?.sessionId).toBeFalsy();
  },
);

import { mockClerkUsers } from "./clerk-users";
import { createHash, createHmac, randomInt, randomUUID } from "node:crypto";

import {
  integrationsPhoneUploadCompleteContract,
  integrationsPhoneUploadInitContract,
  type PhoneUploadCompleteBody,
  type PhoneUploadInitBody,
} from "@okouai/api-contracts/contracts/integrations";
import { integrationsAgentPhoneContract } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";
import { HttpResponse, http } from "msw";
import { HeadObjectCommand } from "@aws-sdk/client-s3";

import { createApp } from "../../../../app-factory";
import { env } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { server } from "../../../../mocks/server";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import type { ApiTestUser } from "./api-bdd";
import {
  agentPhoneBddWebhookSecret,
  createBddIntegrationApi,
} from "./api-bdd-integrations";
import { sessionHistoryBlobBodyForKey } from "./api-bdd-session-history";
import { installArtifactReferenceStorage } from "./artifact-reference-storage";
import { createRouteMocks } from "./route-test";
import { integrationsPhoneUploadCompleteRoutes } from "../../integrations-phone-upload-complete";
import { integrationsPhoneUploadInitRoutes } from "../../integrations-phone-upload-init";
import { integrationsPhoneDownloadFileRoutes } from "../../integrations-phone-download-file";
import { logsRoutes } from "../../logs";
import { integrationsAgentPhoneRoutes } from "../../integrations-agentphone";

const TEST_APP_ROUTES = Object.freeze([
  ...integrationsPhoneDownloadFileRoutes,
  ...integrationsPhoneUploadCompleteRoutes,
  ...integrationsPhoneUploadInitRoutes,
  ...logsRoutes,
]);

export const AGENTPHONE_BDD_AGENT_ID = "agt-bdd-agentphone";
export const AGENTPHONE_BDD_PHONE_NUMBER = "+19039853128";
const AGENTPHONE_API_BASE_URL = "https://api.agentphone.test";

export interface AgentPhoneProviderSend {
  readonly messageId: string;
  readonly agentId: string | undefined;
  readonly toNumber: string | undefined;
  readonly conversationId: string | undefined;
  readonly replyToMessageId: string | undefined;
  readonly body: string | undefined;
  readonly mediaUrl: string | undefined;
  readonly mediaUrls: readonly string[];
}

export interface AgentPhoneSendCapture {
  readonly messages: readonly AgentPhoneProviderSend[];
  readonly typing: readonly string[];
}

interface AgentPhoneInboundMessage {
  readonly channel: "imessage" | "sms" | "mms" | "whatsapp";
  readonly from: string;
  readonly body: string;
  readonly messageId?: string | null;
  readonly replyToMessageId?: string;
  readonly webhookId?: string | null;
  readonly conversationId?: string;
  readonly isGroup?: boolean;
  readonly groupId?: string | null;
  readonly participants?: readonly {
    readonly identifier: string;
    readonly name?: string | null;
  }[];
  readonly senderIdentifier?: string | null;
  readonly receivedAt?: string | null;
  readonly mediaUrl?: string;
  readonly mentions?: readonly Readonly<Record<string, unknown>>[];
  readonly recentHistory?: readonly Readonly<Record<string, unknown>>[];
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function commandInput(command: unknown): Record<string, unknown> {
  if (
    typeof command === "object" &&
    command !== null &&
    "input" in command &&
    typeof command.input === "object" &&
    command.input !== null
  ) {
    return command.input as Record<string, unknown>;
  }
  return {};
}

function stringField(
  record: Record<string, unknown>,
  key: string,
): string | undefined {
  const value = record[key];
  return typeof value === "string" ? value : undefined;
}

function agentPhoneWebhookHeaders(
  body: string,
  webhookId: string | null,
): {
  readonly "x-webhook-signature": string;
  readonly "x-webhook-timestamp": string;
  readonly "x-webhook-event": string;
  readonly "x-webhook-id"?: string;
} {
  const timestamp = String(Math.floor(now() / 1000));
  return {
    "x-webhook-signature": `sha256=${createHmac(
      "sha256",
      agentPhoneBddWebhookSecret(),
    )
      .update(`${timestamp}.${body}`)
      .digest("hex")}`,
    "x-webhook-timestamp": timestamp,
    "x-webhook-event": "agent.message",
    ...(webhookId === null ? {} : { "x-webhook-id": webhookId }),
  };
}

export function uniquePhoneHandle(): string {
  // Links outlive each test in shared PostgreSQL; use the full E.164 length.
  return `+1${randomInt(10_000_000_000_000, 100_000_000_000_000)}`;
}

export function uniqueConversationId(): string {
  return `conv-bdd-${randomUUID().slice(0, 13)}`;
}

export function bddGroupId(conversationId: string): string {
  return `grp_bdd_${createHash("sha256")
    .update(conversationId)
    .digest("hex")
    .slice(0, 16)}`;
}

function buildAgentPhoneInboundWebhookBody(args: {
  readonly message: AgentPhoneInboundMessage;
  readonly messageId: string | undefined;
  readonly groupId: string | null;
  readonly receivedAt: string | undefined;
}): string {
  const { message, messageId, groupId, receivedAt } = args;
  const senderIdentifier =
    message.senderIdentifier === null
      ? undefined
      : (message.senderIdentifier ??
        (message.isGroup ? message.from : undefined));
  return JSON.stringify({
    event: "agent.message",
    channel: message.channel,
    agentId: AGENTPHONE_BDD_AGENT_ID,
    ...(message.recentHistory ? { recentHistory: message.recentHistory } : {}),
    data: {
      ...(messageId === undefined ? {} : { messageId }),
      ...(message.replyToMessageId
        ? { replyTo: { messageId: message.replyToMessageId } }
        : {}),
      from: message.from,
      to: AGENTPHONE_BDD_PHONE_NUMBER,
      message: message.body,
      ...(receivedAt ? { receivedAt } : {}),
      ...(message.conversationId
        ? { conversationId: message.conversationId }
        : {}),
      ...(message.isGroup
        ? {
            group: {
              isGroup: true,
              ...(groupId === null ? {} : { groupId }),
              ...(message.participants === undefined
                ? {}
                : { participants: message.participants }),
            },
            ...(senderIdentifier === undefined ? {} : { senderIdentifier }),
          }
        : {}),
      ...(message.mediaUrl ? { mediaUrl: message.mediaUrl } : {}),
      ...(message.mentions ? { mentions: message.mentions } : {}),
    },
  });
}

function authenticate(
  context: TestContext,
  actor: ApiTestUser,
): { readonly authorization: string } {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const emailId = `email_${actor.userId}`;
  mockClerkUsers(context, [
    {
      id: actor.userId,
      emailAddresses: [{ id: emailId, emailAddress: actor.email }],
      primaryEmailAddressId: emailId,
      firstName: "BDD",
      lastName: "AgentPhone",
    },
  ]);
  return { authorization: "Bearer clerk-session" };
}

export function createAgentPhoneBddApi(context: TestContext) {
  const integrations = createBddIntegrationApi(context);
  const conversationParticipants = new Map<string, readonly string[]>();

  function harvestConnectBody(capture: AgentPhoneSendCapture): {
    readonly phoneHandle: string;
    readonly agentphoneAgentId: string;
    readonly timestamp: number;
    readonly signature: string;
    readonly channel: string | undefined;
  } {
    const prompt = [...capture.messages].reverse().find((message) => {
      return message.body?.includes("/settings/agentphone?") ?? false;
    });
    const url = prompt?.body?.match(/https?:\/\/\S+/u)?.[0];
    if (!url) {
      throw new Error(
        "Expected a captured AgentPhone connect prompt with a connect URL",
        { cause: [...capture.messages] },
      );
    }
    const params = new URL(url).searchParams;
    const timestamp = Number(params.get("ts") ?? "");
    if (!Number.isFinite(timestamp)) {
      throw new Error("Expected the AgentPhone connect URL to carry ts");
    }
    return {
      phoneHandle: params.get("handle") ?? "",
      agentphoneAgentId: params.get("agent") ?? "",
      timestamp,
      signature: params.get("sig") ?? "",
      channel: params.get("channel") ?? undefined,
    };
  }

  async function postRawAgentPhoneInboundWebhook(
    rawBody: string,
    statuses: readonly (200 | 400 | 401 | 404 | 500)[] = [200],
    webhookId: string | null = `evt-bdd-agentphone-${randomUUID()}`,
  ) {
    const client = setupApp({ context, routes: integrationsAgentPhoneRoutes })(
      integrationsAgentPhoneContract,
    );
    const response = await accept(
      client.webhook({
        body: rawBody,
        extraHeaders: {
          "content-type": "application/json",
          ...agentPhoneWebhookHeaders(rawBody, webhookId),
        },
      }),
      statuses,
    );
    if (response.status === 200) {
      await flushWaitUntilForTest();
    }
    return response;
  }

  async function postAgentPhoneInboundMessage(
    message: AgentPhoneInboundMessage,
    statuses: readonly (200 | 400 | 401 | 404 | 500)[] = [200],
  ): Promise<string> {
    const messageId = message.messageId ?? `ap-msg-${randomUUID()}`;
    const providerMessageId =
      message.messageId === null ? undefined : messageId;
    const groupId =
      message.isGroup && message.groupId !== null
        ? (message.groupId ?? bddGroupId(message.conversationId ?? messageId))
        : null;
    const providerRoster = message.participants ?? [
      { identifier: message.senderIdentifier ?? message.from },
    ];
    const receivedAt =
      message.receivedAt === null
        ? undefined
        : (message.receivedAt ??
          (message.isGroup ? new Date(now()).toISOString() : undefined));
    if (groupId && message.conversationId) {
      conversationParticipants.set(
        message.conversationId,
        providerRoster.map((participant) => {
          return participant.identifier;
        }),
      );
    }
    const rawBody = buildAgentPhoneInboundWebhookBody({
      message,
      messageId: providerMessageId,
      groupId,
      receivedAt,
    });
    await postRawAgentPhoneInboundWebhook(rawBody, statuses, message.webhookId);
    return messageId;
  }

  return {
    postAgentPhoneInboundMessage,
    postRawAgentPhoneInboundWebhook,

    async requestConnectLink(
      phone: string,
      capture: AgentPhoneSendCapture,
      channel: "sms" | "imessage" = "sms",
    ) {
      await postAgentPhoneInboundMessage({
        channel,
        from: phone,
        body: "/connect",
      });
      return harvestConnectBody(capture);
    },

    captureAgentPhoneReactions() {
      const reactions: { messageId: string; reaction: string | undefined }[] =
        [];
      server.use(
        http.post(
          `${AGENTPHONE_API_BASE_URL}/v1/messages/:messageId/reactions`,
          async ({ request, params }) => {
            const body: unknown = await request.json();
            const record = isRecord(body) ? body : {};
            const reaction = {
              messageId:
                typeof params.messageId === "string" ? params.messageId : "",
              reaction: stringField(record, "reaction"),
            };
            reactions.push(reaction);
            return HttpResponse.json({
              id: `rxn_${randomUUID()}`,
              message_id: reaction.messageId,
              reaction_type: reaction.reaction,
              channel: "imessage",
            });
          },
        ),
      );
      return reactions;
    },

    captureAgentPhoneSends(
      rejectSend?: (message: AgentPhoneProviderSend) => string | undefined,
    ): AgentPhoneSendCapture {
      const messages: AgentPhoneProviderSend[] = [];
      const typing: string[] = [];
      server.use(
        http.post(
          `${AGENTPHONE_API_BASE_URL}/v1/messages`,
          async ({ request }) => {
            const raw: unknown = await request.json();
            const record = isRecord(raw) ? raw : {};
            const send: AgentPhoneProviderSend = {
              messageId: `apmsg_${randomUUID()}`,
              agentId: stringField(record, "agent_id"),
              toNumber: stringField(record, "to_number"),
              conversationId: stringField(record, "conversation_id"),
              replyToMessageId: stringField(record, "reply_to_message_id"),
              body: stringField(record, "body"),
              mediaUrl: stringField(record, "media_url"),
              mediaUrls: Array.isArray(record.media_urls)
                ? record.media_urls.filter((url): url is string => {
                    return typeof url === "string";
                  })
                : [],
            };
            if (!send.toNumber) {
              return HttpResponse.json(
                { detail: "Provide to_number or recipients" },
                { status: 422 },
              );
            }
            const rejection = rejectSend?.(send);
            if (rejection) {
              return HttpResponse.json(
                { error: { code: rejection } },
                { status: 422 },
              );
            }
            messages.push(send);
            return HttpResponse.json({
              id: send.messageId,
              status: "sent",
              channel: send.toNumber.startsWith("grp_") ? "imessage" : "sms",
              from_number: AGENTPHONE_BDD_PHONE_NUMBER,
              to_number: send.toNumber ?? null,
              media_urls: send.mediaUrl ? [send.mediaUrl] : send.mediaUrls,
            });
          },
        ),
        http.post(
          `${AGENTPHONE_API_BASE_URL}/v1/conversations/:id/typing`,
          ({ params }) => {
            typing.push(typeof params.id === "string" ? params.id : "");
            return HttpResponse.json({ status: "typing indicator sent" });
          },
        ),
        http.get(
          `${AGENTPHONE_API_BASE_URL}/v1/conversations/:id`,
          ({ params }) => {
            const conversationId =
              typeof params.id === "string" ? params.id : "";
            return HttpResponse.json({
              participants: (
                conversationParticipants.get(conversationId) ?? []
              ).map((identifier) => {
                return { identifier, name: null };
              }),
            });
          },
        ),
      );
      return { messages, typing };
    },

    async linkViaWebhookConnectPrompt(
      actor: ApiTestUser,
      phone: string,
      capture: AgentPhoneSendCapture,
    ): Promise<void> {
      await postAgentPhoneInboundMessage({
        channel: "sms",
        from: phone,
        body: "hi",
      });
      const connectBody = harvestConnectBody(capture);
      await integrations.requestConnectAgentPhone(actor, connectBody, [200]);
      const welcome = capture.messages.at(-1);
      if (
        welcome?.toNumber !== phone ||
        welcome.agentId !== AGENTPHONE_BDD_AGENT_ID
      ) {
        throw new Error(
          "Expected the AgentPhone connect welcome text to reach the linked phone",
        );
      }
      const status = await integrations.getAgentPhoneLinkStatus(actor);
      if (!status.linked || status.phoneHandle !== phone) {
        throw new Error(
          `Expected AgentPhone link status to show ${phone} as linked`,
        );
      }
    },

    async requestPhoneUploadInitWithToken<Status extends 200 | 400 | 401 | 403>(
      token: string,
      body: PhoneUploadInitBody,
      statuses: readonly Status[],
    ) {
      const client = setupApp({
        context,
        routes: integrationsPhoneUploadInitRoutes,
      })(integrationsPhoneUploadInitContract);
      return await accept(
        client.init({
          headers: { authorization: `Bearer ${token}` },
          body,
        }),
        statuses,
      );
    },

    async requestPhoneUploadCompleteWithToken<
      Status extends 200 | 400 | 401 | 403 | 404 | 502,
    >(
      token: string,
      body: PhoneUploadCompleteBody & { groupId?: string },
      statuses: readonly Status[],
    ) {
      const client = setupApp({
        context,
        routes: integrationsPhoneUploadCompleteRoutes,
      })(integrationsPhoneUploadCompleteContract);
      const headers = { authorization: `Bearer ${token}` };
      return await accept(
        body.groupId
          ? client.completeGroup({
              headers,
              body: { ...body, groupId: body.groupId },
            })
          : client.complete({ headers, body }),
        statuses,
      );
    },

    /**
     * Read a run's agent session id through the public activity-detail API
     * (GET /api/logs/:id) — the public session projection for activity details.
     */
    async readRunSessionId(actor: ApiTestUser, runId: string): Promise<string> {
      const client = setupApp({ context, routes: logsRoutes })(
        logsByIdContract,
      );
      const response = await accept(
        client.getById({
          headers: authenticate(context, actor),
          params: { id: runId },
        }),
        [200],
      );
      if (!response.body.sessionId) {
        throw new Error(`Expected run ${runId} to expose a session id`);
      }
      return response.body.sessionId;
    },

    async downloadPhoneFileRaw(
      token: string,
      fileId: string,
    ): Promise<{
      readonly status: number;
      readonly headers: Headers;
      readonly text: string;
    }> {
      const response = await createApp({
        signal: context.signal,
        routes: TEST_APP_ROUTES,
      }).request(
        `/api/integrations/phone/download-file?file_id=${encodeURIComponent(fileId)}`,
        {
          method: "GET",
          headers: { authorization: `Bearer ${token}` },
        },
      );
      return {
        status: response.status,
        headers: response.headers,
        text: await response.text(),
      };
    },

    /**
     * Object-storage fake for AgentPhone chains: session-history blobs
     * download with deterministic content (so persisted sessions resume
     * end to end), registered upload objects appear in prefix listings
     * (phone upload-complete), and every other command acks like the plain
     * storage-write mock.
     */
    acceptAgentPhoneObjectStorage(): {
      addArtifactObject(object: {
        readonly uploadId: string;
        readonly filename: string;
        readonly size: number;
      }): void;
    } {
      const objects: {
        readonly bucket: string;
        readonly key: string;
        readonly size: number;
      }[] = [];
      context.mocks.s3.send.mockImplementation((...args: unknown[]) => {
        const input = commandInput(args[0]);
        const key = typeof input.Key === "string" ? input.Key : "";
        if (key.startsWith("blobs/") && key.endsWith(".blob")) {
          const body = sessionHistoryBlobBodyForKey(context, key);
          return Promise.resolve({
            Body: {
              async *[Symbol.asyncIterator](): AsyncGenerator<Uint8Array> {
                if (body) {
                  yield body;
                }
              },
            },
          });
        }
        const bucket = typeof input.Bucket === "string" ? input.Bucket : "";
        const prefix = typeof input.Prefix === "string" ? input.Prefix : "";
        if (args[0] instanceof HeadObjectCommand) {
          const object = objects.find((candidate) => {
            return candidate.bucket === bucket && candidate.key === key;
          });
          if (!object) {
            return Promise.reject(
              Object.assign(new Error("Artifact not found"), {
                name: "NotFound",
              }),
            );
          }
          return Promise.resolve({ ContentLength: object.size });
        }
        if (prefix !== "") {
          const contents = objects
            .filter((object) => {
              return object.bucket === bucket && object.key.startsWith(prefix);
            })
            .map((object) => {
              return {
                Key: object.key,
                Size: object.size,
                LastModified: new Date("2026-01-01T00:00:00.000Z"),
              };
            });
          return Promise.resolve({ Contents: contents });
        }
        return Promise.resolve({});
      });
      installArtifactReferenceStorage(context);
      return {
        addArtifactObject(object): void {
          const bucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
          if (!bucket) {
            throw new Error(
              "Expected the phone artifact bucket to be configured",
            );
          }
          objects.push({
            bucket,
            key: `private-artifacts/${object.uploadId}/${object.filename}`,
            size: object.size,
          });
        },
      };
    },
  };
}

import { randomUUID } from "node:crypto";
import { foregroundChannelName } from "@okouai/api-contracts/contracts/realtime";
import { MsgPack } from "ably/modular";
import { http, HttpResponse } from "msw";
import { array, object, string, unknown as zUnknown } from "zod";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { server } from "../../../../mocks/server";

export const ABLY_TEST_PUBLISH_KEY = "publish.key:test-provider-secret";

interface CapturedAblyPublication {
  readonly channel: string;
  readonly name: string;
  readonly data?: unknown;
}

interface CapturedAblyBatchMessage {
  readonly name: string;
  readonly data?: unknown;
  readonly encoding?: string;
}

interface CapturedAblyBatchPublication {
  readonly channels: readonly string[];
  readonly messages: readonly CapturedAblyBatchMessage[];
}

const ablyMessageSchema = object({
  name: string(),
  data: zUnknown().optional(),
  encoding: string().optional(),
});

const ablyBatchRequestSchema = array(
  object({
    channels: array(string()),
    messages: array(ablyMessageSchema),
  }),
);

function decodeAblyMsgPack(body: ArrayBuffer): unknown {
  if (
    typeof MsgPack !== "object" ||
    MsgPack === null ||
    !("decode" in MsgPack) ||
    typeof MsgPack.decode !== "function"
  ) {
    throw new Error("Expected native Ably MessagePack codec");
  }
  return MsgPack.decode(body);
}

function encodeAblyMsgPack(value: unknown): ArrayBuffer {
  if (
    typeof MsgPack !== "object" ||
    MsgPack === null ||
    !("encode" in MsgPack) ||
    typeof MsgPack.encode !== "function"
  ) {
    throw new Error("Expected native Ably MessagePack encoder");
  }
  const encoded: unknown = MsgPack.encode(value);
  if (!(encoded instanceof ArrayBuffer)) {
    throw new Error("Expected a MessagePack response buffer");
  }
  return encoded;
}

function decodeAblyMessageData(
  data: unknown,
  encoding: string | undefined,
): unknown {
  if (encoding === "json" && typeof data === "string") {
    const parsed: unknown = JSON.parse(data);
    return parsed;
  }
  return data;
}

export function captureAblyPublications(
  context: TestContext,
  options: {
    readonly onPublish?: (
      publication: CapturedAblyPublication,
    ) => void | Promise<void>;
    readonly reject?: boolean;
  } = {},
) {
  mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
  context.mocks.ably.useRealPublish.mockReturnValue(true);
  const publications: CapturedAblyPublication[] = [];
  server.use(
    http.post(
      "https://main.realtime.ably.net/channels/:channelName/messages",
      async ({ request, params }) => {
        const messages = array(ablyMessageSchema).parse(
          decodeAblyMsgPack(await request.arrayBuffer()),
        );
        for (const message of messages) {
          const publication = {
            channel: String(params.channelName),
            name: message.name,
            ...(message.data === undefined
              ? {}
              : {
                  data: decodeAblyMessageData(message.data, message.encoding),
                }),
          };
          publications.push(publication);
          await options.onPublish?.(publication);
        }
        if (options.reject) {
          return HttpResponse.json(
            {
              error: {
                statusCode: 400,
                code: 40_000,
                message: "Publish not accepted",
              },
            },
            { status: 400 },
          );
        }
        return HttpResponse.arrayBuffer(
          encodeAblyMsgPack({ serials: [null] }),
          {
            status: 201,
            headers: { "content-type": "application/x-msgpack" },
          },
        );
      },
    ),
  );
  return publications;
}

export function serveAblyPresence(
  context: TestContext,
  channel: string,
  clientId: string,
) {
  // The same REST client also publishes access changes on this connection.
  captureAblyPublications(context);
  const lookups: string[] = [];
  const member = {
    action: 1,
    clientId,
    connectionId: randomUUID(),
    timestamp: now(),
  };
  server.use(
    http.get(
      `https://main.realtime.ably.net/channels/${encodeURIComponent(channel)}/presence`,
      ({ request }) => {
        const query = new URL(request.url).searchParams;
        const requested = query.get("clientId") ?? "";
        lookups.push(requested);
        const members = requested === clientId ? [member] : [];
        return HttpResponse.arrayBuffer(encodeAblyMsgPack(members), {
          headers: { "content-type": "application/x-msgpack" },
        });
      },
    ),
  );
  return lookups;
}

export function serveBackgroundMember(userId: string, orgId: string) {
  const channel = foregroundChannelName(userId, orgId);
  server.use(
    http.get(
      `https://main.realtime.ably.net/channels/${encodeURIComponent(channel)}/presence`,
      ({ request }) => {
        const query = new URL(request.url).searchParams;
        if (query.get("clientId") !== userId || query.get("limit") !== "1") {
          return new HttpResponse(null, { status: 400 });
        }
        return HttpResponse.arrayBuffer(encodeAblyMsgPack([]), {
          headers: { "content-type": "application/x-msgpack" },
        });
      },
    ),
  );
}

export function captureAblyBatchPublications(context: TestContext) {
  mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
  context.mocks.ably.useRealBatchPublish.mockReturnValue(true);
  const batches: CapturedAblyBatchPublication[] = [];
  server.use(
    http.post(
      "https://main.realtime.ably.net/messages",
      async ({ request }) => {
        const specs = ablyBatchRequestSchema.parse(
          decodeAblyMsgPack(await request.arrayBuffer()),
        );
        for (const spec of specs) {
          batches.push({
            channels: spec.channels,
            messages: spec.messages.map((message) => {
              return {
                name: message.name,
                ...(message.encoding === undefined
                  ? {}
                  : { encoding: message.encoding }),
                ...(message.data === undefined
                  ? {}
                  : {
                      data: decodeAblyMessageData(
                        message.data,
                        message.encoding,
                      ),
                    }),
              };
            }),
          });
        }
        const responses = specs.map((spec) => {
          return {
            successCount: spec.channels.length,
            failureCount: 0,
            results: spec.channels.map((channel) => {
              return { channel, messageId: `msg-${randomUUID()}` };
            }),
          };
        });
        return HttpResponse.arrayBuffer(encodeAblyMsgPack(responses), {
          status: 201,
          headers: { "content-type": "application/x-msgpack" },
        });
      },
    ),
  );
  return batches;
}

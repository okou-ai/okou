import { MsgPack } from "ably/modular";
import { http, HttpResponse } from "msw";
import { array, object, string, unknown as zUnknown } from "zod";
import type { TestContext } from "../../../../__tests__/test-context";
import { mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";

export const ABLY_TEST_PUBLISH_KEY = "publish.key:test-provider-secret";

interface CapturedAblyPublication {
  readonly channel: string;
  readonly name: string;
  readonly data?: unknown;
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
  rejectFirst = false,
) {
  mockEnv("ABLY_API_KEY", ABLY_TEST_PUBLISH_KEY);
  context.mocks.ably.useRealPublish.mockReturnValue(true);
  const publications: CapturedAblyPublication[] = [];
  let reject = rejectFirst;
  server.use(
    http.post(
      "https://main.realtime.ably.net/channels/:channelName/messages",
      async ({ request, params }) => {
        if (
          typeof MsgPack !== "object" ||
          MsgPack === null ||
          !("decode" in MsgPack) ||
          typeof MsgPack.decode !== "function"
        ) {
          throw new Error("Expected native Ably MessagePack codec");
        }
        const messages = array(
          object({
            name: string(),
            data: zUnknown().optional(),
            encoding: string().optional(),
          }),
        ).parse(MsgPack.decode(await request.arrayBuffer()));
        if (reject) {
          reject = false;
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
        for (const message of messages) {
          publications.push({
            channel: String(params.channelName),
            name: message.name,
            ...(message.data === undefined
              ? {}
              : {
                  data: decodeAblyMessageData(message.data, message.encoding),
                }),
          });
        }
        if (!("encode" in MsgPack) || typeof MsgPack.encode !== "function") {
          throw new Error("Expected native Ably MessagePack encoder");
        }
        const encoded: unknown = MsgPack.encode({ serials: [null] });
        if (!(encoded instanceof ArrayBuffer)) {
          throw new Error("Expected a MessagePack response buffer");
        }
        return HttpResponse.arrayBuffer(encoded, {
          status: 201,
          headers: { "content-type": "application/x-msgpack" },
        });
      },
    ),
  );
  return publications;
}

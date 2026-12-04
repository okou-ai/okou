import { Buffer } from "node:buffer";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { MsgPack } from "ably/modular";
import { http, HttpResponse } from "msw";
import { expect } from "vitest";
import { array, discriminatedUnion, literal, object } from "zod";

import type { TestContext } from "../../../../__tests__/test-context";
import { env, mockEnv } from "../../../../lib/env";
import { server } from "../../../../mocks/server";
import { flushWaitUntilForTest } from "../../../context/wait-until";
import { settleIncludingAbort } from "../../../utils";
import type { ApiTestUser } from "./api-bdd";

const ablyKey = "externalcode.key:external-code-synthetic-secret";
const connectorChanged = Object.freeze({
  name: "connector:changed",
  data: JSON.stringify({ connectorSlug: "aws" }),
  encoding: "json",
});
const wireMessages = array(
  discriminatedUnion("name", [
    object({
      name: literal(connectorChanged.name),
      data: literal(connectorChanged.data),
      encoding: literal(connectorChanged.encoding),
    }),
    object({
      name: literal(GET_STARTED_REWARDS_CHANGED_EVENT),
      data: literal(null).optional(),
    }),
  ]),
);

function decodeMessages(body: ArrayBuffer): unknown {
  if (
    typeof MsgPack !== "object" ||
    MsgPack === null ||
    !("decode" in MsgPack) ||
    typeof MsgPack.decode !== "function"
  ) {
    throw new Error("Expected the Ably MessagePack codec");
  }
  return MsgPack.decode(body);
}

/** Exercise native SDK transports through the centralized provider registry. */
export function createExternalCodeProviderFixture(
  context: TestContext,
  actor: ApiTestUser,
) {
  const channel = `user:${actor.userId}`;
  const publications: unknown[] = [];
  const invalidRequests: unknown[] = [];

  async function readPublication(request: Request, channelName: unknown) {
    const messages = wireMessages.parse(
      decodeMessages(await request.arrayBuffer()),
    );
    if (
      channelName !== channel ||
      request.headers.get("authorization") !==
        `Basic ${Buffer.from(ablyKey).toString("base64")}` ||
      !request.headers.get("content-type")?.startsWith("application/x-msgpack")
    ) {
      throw new Error("Invalid Ably publication channel or authentication");
    }
    return messages.map((message) => {
      return { channel: channelName, ...message };
    });
  }

  const publishHandler = http.post(
    "https://main.realtime.ably.net/channels/:channelName/messages",
    async ({ request, params }) => {
      const received = await settleIncludingAbort(
        readPublication(request, params.channelName),
      );
      if (!received.ok) {
        invalidRequests.push(received.error);
        return HttpResponse.json(
          {
            error: {
              code: 40_000,
              statusCode: 400,
              message: "Invalid publication",
            },
          },
          { status: 400 },
        );
      }
      publications.push(...received.value);
      return HttpResponse.json({ serials: [null] }, { status: 201 });
    },
  );

  const previousAblyKey = env("ABLY_API_KEY");
  const previousPublishMode = context.mocks.ably.useRealPublish();
  mockEnv("ABLY_API_KEY", ablyKey);
  context.mocks.ably.useRealPublish.mockReturnValue(true);
  server.use(publishHandler);

  return {
    async expectConnectorChanged(): Promise<unknown[]> {
      await flushWaitUntilForTest();
      expect(invalidRequests).toStrictEqual([]);
      const received = publications.splice(0);
      expect(received).toContainEqual({
        channel,
        ...connectorChanged,
      });
      return received;
    },

    async restore(): Promise<void> {
      await flushWaitUntilForTest().finally(() => {
        mockEnv("ABLY_API_KEY", previousAblyKey);
        context.mocks.ably.useRealPublish.mockReturnValue(previousPublishMode);
        server.resetHandlers(
          ...server.listHandlers().filter((handler) => {
            return handler !== publishHandler;
          }),
        );
      });
      expect(invalidRequests).toStrictEqual([]);
    },
  };
}

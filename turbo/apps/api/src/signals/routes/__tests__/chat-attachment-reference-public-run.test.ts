import { HeadObjectCommand } from "@aws-sdk/client-s3";
import { presentationPreferenceContextPart } from "@okouai/api-contracts/contracts/presentation-preference-context";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

test(
  "chat-events-attachment-lookups-001 looks up each distinct image once when a reference is repeated",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const { actor } = owner;
    const fixture = createChatEventsFixture(context);
    const storage = fixture.chatCallbacks.acceptChatObjectStorage();
    const bucket = env("R2_PRIVATE_ARTIFACTS_BUCKET_NAME");
    if (!bucket) {
      throw new Error("Expected a private upload bucket");
    }
    async function upload(filename: string, storageBucket: string) {
      const contentType = "image/png";
      const body = Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2n8sAAAAASUVORK5CYII=",
        "base64",
      );
      const prepared = await fixture.chat.prepareUpload(actor, {
        filename,
        contentType,
        size: body.length,
      });
      const key = `private-artifacts/${prepared.id}/${filename}`;
      storage.addObject({
        bucket: storageBucket,
        key,
        contentType,
        size: body.length,
        body,
      });
      return { id: prepared.id, filename, contentType, key };
    }
    const [original, detail] = await Promise.all([
      upload("diagram.png", bucket),
      upload("diagram-detail.png", bucket),
    ]);
    const base = {
      type: "file" as const,
      fileId: original.id,
      filenameSnapshot: original.filename,
      contentType: original.contentType,
    };
    const detailPart = {
      type: "file" as const,
      fileId: detail.id,
      filenameSnapshot: detail.filename,
      contentType: detail.contentType,
    };
    const before = context.mocks.s3.send.mock.calls.length;
    const sent = await owner.sendChatRun(actor, {
      prompt: "Compare the selected area with the diagram",
      userMessage: {
        version: 1,
        parts: [
          detailPart,
          base,
          base,
          { type: "text", text: "Compare the selected area with the diagram" },
        ],
      },
    });
    const input = await owner.executionInput(sent.runId);
    expect(input.prompt).toContain(original.id);
    expect(input.prompt).toContain(detail.id);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const history = await readProjectedChatEvents(context, {
      threadId: sent.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const event = history.find(({ eventType, runId }) => {
      return eventType === "input.prompt" && runId === sent.runId;
    });
    if (event?.eventType !== "input.prompt") {
      throw new Error(
        "Expected the input in the thread's public event history",
      );
    }
    expect(event.userMessage.parts).toStrictEqual([
      detailPart,
      base,
      base,
      { type: "text", text: "Compare the selected area with the diagram" },
      presentationPreferenceContextPart({ format: null }),
      { type: "model", selectedModel: owner.model },
    ]);
    const metadata = context.mocks.s3.send.mock.calls
      .slice(before)
      .flatMap(([command]) => {
        return command instanceof HeadObjectCommand ? [command.input.Key] : [];
      });
    expect(
      metadata.filter((key) => {
        return key === original.key;
      }),
    ).toHaveLength(1);
    expect(
      metadata.filter((key) => {
        return key === detail.key;
      }),
    ).toHaveLength(1);
  },
);

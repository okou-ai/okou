import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import {
  createAgentPhoneBddApi,
  uniquePhoneHandle,
} from "./helpers/api-bdd-agentphone";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { publicChatActor } from "./helpers/public-chat-actor";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();

function shortWaveform() {
  const bytes = Buffer.alloc(48);
  bytes.write("RIFF", 0, "ascii");
  bytes.writeUInt32LE(bytes.length - 8, 4);
  bytes.write("WAVEfmt ", 8, "ascii");
  bytes.writeUInt32LE(16, 16);
  bytes.writeUInt16LE(1, 20);
  bytes.writeUInt16LE(1, 22);
  bytes.writeUInt32LE(8000, 24);
  bytes.writeUInt32LE(16_000, 28);
  bytes.writeUInt16LE(2, 32);
  bytes.writeUInt16LE(16, 34);
  bytes.write("data", 36, "ascii");
  bytes.writeUInt32LE(bytes.length - 44, 40);
  return Uint8Array.from(bytes);
}

test(
  "pf-260 delivers the WAV attachment and its caption together to the linked phone",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const phone = createAgentPhoneBddApi(context);
    const integrations = createBddIntegrationApi(context);
    integrations.configureAgentPhoneProvider();
    integrations.configureAgentPhoneWebhook();
    const handle = uniquePhoneHandle();
    const delivery = phone.captureAgentPhoneSends();
    const link = await phone.requestConnectLink(handle, delivery, "sms");
    await integrations.requestConnectAgentPhone(owner.actor, link, [200]);
    const agentphoneAgentId = delivery.messages.at(-1)?.agentId;
    if (!agentphoneAgentId) {
      throw new Error(
        "Expected the phone connection welcome to identify its agent",
      );
    }
    const before = delivery.messages.length;
    const run = await owner.sendChatRun(owner.actor, {
      prompt: "Send the captioned recording to my phone",
    });
    const execution = await owner.executionInput(run.runId);
    const token = execution.platformEnvironment.OKOU_TOKEN;
    if (!token) {
      throw new Error("Expected the Run's issued phone capability");
    }

    installSharedThreadStorage(context);
    const caption = "Voice note from the weekly review";
    const waveform = shortWaveform();
    const filename = "weekly-review.wav";
    const prepared = await phone.requestPhoneUploadInitWithToken(
      token,
      {
        filename,
        contentType: "audio/wav",
        length: waveform.length,
      },
      [200],
    );
    const upload = await fetch(prepared.body.uploadUrl, {
      method: "PUT",
      headers: prepared.body.uploadHeaders,
      body: waveform,
    });
    expect(upload.status).toBe(200);
    const completed = await phone.requestPhoneUploadCompleteWithToken(
      token,
      {
        uploadId: prepared.body.uploadId,
        agentphoneAgentId,
        contentType: "audio/wav",
        caption,
      },
      [200],
    );
    expect(completed.body).toMatchObject({
      toNumber: handle,
      channel: "sms",
      filename,
      mimetype: "audio/wav",
      size: waveform.length,
    });
    expect(completed.body).not.toHaveProperty("captionMessageId");
    const outbound = delivery.messages.slice(before);
    expect(outbound).toStrictEqual([
      expect.objectContaining({
        toNumber: handle,
        body: caption,
        messageId: completed.body.messageId,
        mediaUrl: expect.any(String),
      }),
    ]);
    const media = outbound[0]?.mediaUrl;
    if (!media) {
      throw new Error("Expected the provider to receive a downloadable WAV");
    }
    const downloaded = await fetch(media);
    expect(downloaded.status).toBe(200);
    expect(new Uint8Array(await downloaded.arrayBuffer())).toStrictEqual(
      waveform,
    );
  },
);

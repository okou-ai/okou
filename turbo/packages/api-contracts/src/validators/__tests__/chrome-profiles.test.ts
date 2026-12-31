import { expect, it } from "vitest";
import {
  composerDraftSchema,
  readStoredDraftMessage,
  remoteDeviceMentionSchema,
} from "../chat-threads";

const deviceId = "00112233-0000-4000-8000-000000000001";
const device = { type: "remote_device", deviceId, nameSnapshot: "My Mac" };
const chromeProfiles = [
  { profileId: "11223300-0000-4000-8000-000000000001", name: "Work" },
  { profileId: "44556600-0000-4000-8000-000000000002", name: "Work" },
];

it("preserves selected profiles through a draft without changing unscoped mentions", () => {
  const { draftUserMessage } = readStoredDraftMessage({
    version: 1,
    parts: [device, { ...device, chromeProfiles }],
  });
  const draft = composerDraftSchema.parse({
    draftUserMessage,
    draftAttachments: null,
  });
  const span = { type: "text", text: "@My Mac", remoteDeviceId: deviceId };
  expect(draft.draftUserMessage?.parts).toStrictEqual([
    span,
    { ...span, chromeProfiles },
  ]);
});

it("rejects an empty selection, aliases in place of IDs and profiles on unrelated text", () => {
  expect(
    remoteDeviceMentionSchema.safeParse({ ...device, chromeProfiles: [] })
      .success,
  ).toBe(false);
  expect(
    remoteDeviceMentionSchema.safeParse({
      ...device,
      chromeProfiles: [{ profileId: "Work", name: "Work" }],
    }).success,
  ).toBe(false);
  expect(
    composerDraftSchema.safeParse({
      draftUserMessage: {
        version: 1,
        parts: [{ type: "text", text: "@My Mac", chromeProfiles }],
      },
      draftAttachments: null,
    }).success,
  ).toBe(false);
});

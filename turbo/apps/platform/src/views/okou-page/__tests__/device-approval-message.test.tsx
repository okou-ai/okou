import { screen, waitFor } from "@testing-library/react";
import { expect, test } from "vitest";
import {
  chatActionInputId,
  deviceReceiptText,
  type DeviceReceipt,
} from "@okouai/api-contracts/validators/chat-action-input";
import { mockDeviceDirectory } from "../../../__tests__/computer-directory-fixture.ts";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  mockAttachmentChat,
  ATTACHMENT_THREAD_ID,
  ATTACHMENT_RUN_ID,
} from "./chat-attachment-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { findEnabledButton } from "./chat-run-test-fixtures.ts";

const context = testContext();
const deviceId = "b0000000-0000-4000-8000-000000000001";
const other = "b0000000-0000-4000-8000-000000000002";
const path = "/chats/" + ATTACHMENT_THREAD_ID;

function input(
  results: DeviceReceipt["results"],
  duration: DeviceReceipt["duration"] = "1h",
) {
  const actionId = crypto.randomUUID();
  const text = deviceReceiptText("Continue the private inspection", {
    actionId,
    duration,
    results,
  });
  return {
    id: chatActionInputId(actionId),
    eventType: "input.prompt",
    createdAt: "2026-12-31T08:33:20Z",
    content: null,
    userMessage: { version: 1, parts: [{ type: "additional_info", text }] },
  } satisfies MockChatEventInput;
}

test("a delivered approval replaces its queued input and copies only the visible grant", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  mockDeviceDirectory(context, () => {
    return {
      devices: [
        {
          id: deviceId,
          displayName: "Studio Mac",
          accessAllowed: false,
          accessExpiresAt: null,
          connections: [],
        },
      ],
    };
  });
  const queued = input([{ deviceId, service: "control", status: "granted" }]);
  mockAttachmentChat(context, {
    chatEvents: [
      queued,
      {
        ...queued,
        id: ATTACHMENT_RUN_ID,
        revokesEventId: queued.id,
        runId: ATTACHMENT_RUN_ID,
        userMessage: {
          version: 1,
          parts: [
            ...queued.userMessage.parts,
            { type: "model", selectedModel: "gpt-6-luna" },
          ],
        },
      },
      { ...queued, id: crypto.randomUUID() },
    ],
  });
  await setupPage({ context, path });
  const label = await screen.findByText("Allowed control of Studio Mac");
  const row = label.closest('[data-role="user"]')!;
  expect(row).toHaveTextContent("Allowed control of Studio Mac · 1 hour");
  expect(document.querySelectorAll('[data-role="user"]')).toHaveLength(1);
  expect(screen.queryByText(/Continue the private inspection/u)).toBeNull();
  click(await findEnabledButton("Copy message", row));
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([
      "Allowed control of Studio Mac · 1 hour",
    ]);
  });
});

test("batch approval counts devices once and distinguishes offline devices from grants", async () => {
  mockAttachmentChat(context, {
    chatEvents: [
      input(
        [
          { deviceId, service: "control", status: "granted" },
          { deviceId, service: "network", status: "granted" },
          { deviceId: other, service: "network", status: "offline" },
        ],
        "24h",
      ),
      input([{ deviceId, service: "network", status: "offline" }], "always"),
    ],
  });
  await setupPage({ context, path });
  const partial = await screen.findByText(
    "Allowed access to 1 of 2 devices · Others offline",
  );
  expect(partial.parentElement).toHaveTextContent("24 hours");
  expect(screen.getByText("No access granted · Offline")).toBeInTheDocument();
  expect(screen.queryByText(/· Always/u)).toBeNull();
});

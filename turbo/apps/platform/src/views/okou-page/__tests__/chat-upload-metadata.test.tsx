import { test, expect } from "vitest";
import { screen, within } from "@testing-library/react";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";
import {
  attachment,
  conversation,
  fileParts,
  serveUploaded,
  uploadedArtifact,
  userRow,
} from "./attachment-preview-boundaries.ts";

const context = testContext();

test("chat-upload-metadata-001 the sidebar opens the current file when the message snapshot has an outdated type", async () => {
  const file = attachment("report.pdf", "application/pdf");
  serveUploaded(context, [file]);
  await conversation(context, {
    chatEvents: [
      userRow(
        fileParts([
          { ...file, filename: "notes.txt", contentType: "text/plain" },
        ]),
      ),
    ],
    artifacts: [uploadedArtifact(file)],
  });
  click(await findAction("button", "Open text preview for notes.txt"));
  const side = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(side).findByTitle("report.pdf preview"),
  ).resolves.toBeVisible();
  expect(queryAction("button", "Share artifact", side)).toBeNull();
});

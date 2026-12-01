import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { screen, waitFor, within } from "@testing-library/react";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedLink,
  mockAttachmentChat,
} from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";

const context = testContext();
const documentReference = "whiteprd01.md";
const imageReference = "layoutref1.png";
const documentUrl = "https://media.example.test/whiteboard-prd.md";
const imageUrl =
  "https://media.example.test/private/split-layout.png?signature=preview";
const imageId = "70000000-0000-4000-8000-000000000023";
const externalUrl = "https://images.example.test/external-layout.png";

function mockDocument(source: string, imageAvailable = true) {
  context.mocks.http.get(documentUrl, () => {
    return HttpResponse.text(source);
  });
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      if (params.reference === documentReference) {
        return respond(200, {
          target: { kind: "file", id: "70000000-0000-4000-8000-000000000022" },
          filename: "Whiteboard PRD.md",
          contentType: "text/markdown",
          url: documentUrl,
          downloadUrl: documentUrl,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      if (params.reference === imageReference && imageAvailable) {
        return respond(200, {
          target: { kind: "file", id: imageId },
          filename: "split-layout.png",
          contentType: "image/png",
          url: imageUrl,
          downloadUrl: imageUrl,
          expiresAt: "2099-01-01T00:00:00Z",
        });
      }
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Artifact unavailable" },
      });
    },
  );
}

test.each([
  {
    kind: "absolute artifact",
    source: `https://app.okou.ai/artifacts/${imageReference}`,
  },
  { kind: "relative artifact", source: `/artifacts/${imageReference}` },
  {
    kind: "authenticated attachment",
    source: `/api/web/file-url?file_id=${imageId}`,
  },
])(
  "Markdown documents resolve $kind images while preserving their links",
  async ({ source }) => {
    const destination = "https://docs.example.test/whiteboard";
    mockDocument(
      `## Layout reference\n\n[![Split layout](${source} "Recommended layout")](${destination})\n\n![External layout](${externalUrl})\n\n## Editing and recovery`,
    );
    context.mocks.api(webFilesContract.fileUrl, ({ respond }) => {
      return respond(200, {
        url: imageUrl,
        downloadUrl: imageUrl,
        expiresAt: "2099-01-01T00:00:00Z",
        publicUrl: null,
      });
    });
    await setupPage({
      context,
      path: `/artifacts/${documentReference}`,
      host: "app.okou.ai",
    });
    const document = within(await screen.findByRole("document"));
    const image = await document.findByRole("img", { name: "Split layout" });
    await waitFor(() => {
      expect(image).toHaveAttribute("src", imageUrl);
    });
    expect(image.closest("a")).toHaveAttribute("href", destination);
    expect(
      document.getByRole("img", { name: "External layout" }),
    ).toHaveAttribute("src", externalUrl);
    expect(
      document.getByRole("heading", { name: "Editing and recovery" }),
    ).toBeInTheDocument();
  },
);

test("The chat sidebar resolves embedded artifact images at document size", async () => {
  const url = `https://app.okou.ai/artifacts/${documentReference}`;
  mockDocument(
    `## Layout reference\n\n![Split layout](/artifacts/${imageReference})`,
  );
  mockAttachmentChat(context, {
    chatEvents: [
      {
        id: "markdown-image-message",
        role: "assistant",
        content: `[Whiteboard PRD](${url})`,
        runId: ATTACHMENT_RUN_ID,
        runEventId: "markdown-image-event",
        sequenceNumber: 1,
        createdAt: "2026-03-10T00:00:01Z",
      },
    ],
    artifacts: [
      artifactFile("Whiteboard PRD.md", { url, contentType: "text/markdown" }),
    ],
  });
  await setupPage({
    context,
    path: `/chats/${ATTACHMENT_THREAD_ID}`,
    host: "app.okou.ai",
  });
  click(await findNamedLink("Whiteboard PRD"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const image = await within(sidebar).findByRole("img", {
    name: "Split layout",
  });
  await waitFor(() => {
    expect(image).toHaveAttribute("src", imageUrl);
  });
});

test("An inaccessible embedded image leaves the Markdown document readable and shows its access error", async () => {
  mockDocument(
    `## Layout reference\n\n![Split layout](/artifacts/${imageReference})\n\nThe draft is still editable.`,
    false,
  );
  await setupPage({
    context,
    path: `/artifacts/${documentReference}`,
    host: "app.okou.ai",
  });
  const document = within(await screen.findByRole("document"));
  await expect(document.findByRole("status")).resolves.toHaveTextContent(
    "You can’t view this artifact",
  );
  expect(
    document.getByRole("heading", { name: "Layout reference" }),
  ).toBeInTheDocument();
  expect(
    document.getByText("The draft is still editable."),
  ).toBeInTheDocument();
});

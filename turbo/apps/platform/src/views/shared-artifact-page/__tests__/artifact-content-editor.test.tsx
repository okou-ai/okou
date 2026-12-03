import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { screen } from "@testing-library/react";
import { expect, test } from "vitest";
import { setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const artifactId = "00000000-0000-4000-8000-000000000031";
const initial = "00000000-0000-4000-8000-000000000032";

test.each([
  { filename: "brief.md", contentType: "text/markdown", extension: ".md" },
  {
    filename: "Shared image (final).png",
    contentType: "image/png",
    extension: ".png",
  },
])(
  "opens $filename in the editor's own chat with the original and version pinned",
  async ({ filename, contentType, extension }) => {
    context.mocks.api(
      artifactAccessContract.getEditableContent,
      ({ respond }) => {
        return respond(200, {
          artifactId,
          title: filename,
          revision: initial,
          kind: "file",
          filename,
          contentType,
          viewUrl: "https://app.okou.ai/artifacts/abc123def4",
        });
      },
    );
    context.mocks.api(artifactAccessContract.visitEditorLink, ({ respond }) => {
      return respond(200, {});
    });
    await setupPage({
      context,
      path: `/artifacts/${artifactId}/edit`,
      host: "app.okou.ai",
    });
    const draft = await screen.findByText(/okou artifact download/, {
      selector: "[contenteditable=true] p",
    });
    const composer = draft.closest("[contenteditable=true]");
    expect(composer).toHaveTextContent(
      `okou artifact download ${artifactId} --for-edit -o ./original${extension}`,
    );
    expect(composer).toHaveTextContent(
      `okou web upload-file -f ./original${extension} --replace ${artifactId} --base-revision ${initial}`,
    );
  },
);

test("shows when the original can no longer be edited", async () => {
  context.mocks.api(
    artifactAccessContract.getEditableContent,
    ({ respond }) => {
      return respond(404, {
        error: {
          code: "NOT_FOUND",
          message: "Artifact editing is unavailable",
        },
      });
    },
  );
  await setupPage({
    context,
    path: `/artifacts/${artifactId}/edit`,
    host: "app.okou.ai",
  });
  await expect(
    screen.findByRole("heading", {
      name: "Editing is unavailable for this artifact.",
    }),
  ).resolves.toBeVisible();
});

test("editing a website opens the recipient's own chat with the original publication", async () => {
  context.mocks.api(
    artifactAccessContract.getEditableContent,
    ({ respond }) => {
      return respond(200, {
        artifactId,
        title: "Shared site",
        kind: "site",
        publicSlug: "shared-site",
        revision: initial,
        viewUrl: "https://shared-site.okou.app/",
      });
    },
  );
  context.mocks.api(artifactAccessContract.visitEditorLink, ({ respond }) => {
    return respond(200, {});
  });
  await setupPage({
    context,
    path: `/artifacts/${artifactId}/edit`,
    host: "app.okou.ai",
  });
  const draft = await screen.findByText(/okou host clone shared-site/, {
    selector: "[contenteditable=true] p",
  });
  expect(draft.closest("[contenteditable=true]")).toHaveTextContent(
    `--site shared-site --base-deployment ${initial}`,
  );
});

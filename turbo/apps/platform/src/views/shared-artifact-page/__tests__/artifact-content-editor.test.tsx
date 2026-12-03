import { getButtonByName } from "../../artifacts-page/__tests__/artifact-catalog-test-helpers.ts";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, fill, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";

const context = testContext();
const artifactId = "00000000-0000-4000-8000-000000000031";
const initial = "00000000-0000-4000-8000-000000000032";
const updated = "00000000-0000-4000-8000-000000000033";
const source = "https://content.example.test/source";
const upload = "https://storage.example.test/upload";

function original() {
  return {
    artifactId,
    title: "Shared original",
    revision: initial,
    kind: "file" as const,
    filename: "brief.md",
    contentType: "text/markdown",
    size: 5,
    url: source,
    viewUrl: "https://example.test/shared",
  };
}

test("opens an anonymous file editor, saves and retains a conflicting second draft", async () => {
  const revisions: string[] = [];
  const bodies: string[] = [];
  const path = "/";
  context.mocks.api(
    artifactAccessContract.getEditableContent,
    ({ respond }) => {
      return respond(200, original());
    },
  );
  context.mocks.http.get(source, () => {
    return HttpResponse.text("First");
  });
  context.mocks.api(
    artifactAccessContract.prepareContentEdit,
    ({ body, respond }) => {
      revisions.push(body.baseRevision);
      expect(body.content).toMatchObject({
        kind: "file",
        size: 6,
      });
      return body.baseRevision === initial
        ? respond(200, {
            editId: updated,
            uploads: [{ path, url: upload, headers: { "if-none-match": "*" } }],
          })
        : respond(409, {
            error: { code: "CONFLICT", message: "Another change was saved" },
          });
    },
  );
  context.mocks.http.put(upload, async ({ request }) => {
    bodies.push(await request.text());
    return new HttpResponse(null, { status: 200 });
  });
  context.mocks.api(artifactAccessContract.commitContentEdit, ({ respond }) => {
    return respond(200, { revision: updated });
  });
  await setupPage({
    context,
    path: `/artifacts/${artifactId}/edit`,
    auth: null,
    host: "app.okou.ai",
  });
  const editor = await screen.findByRole("textbox", { name: "Content" });
  expect(editor).toHaveValue("First");
  await fill(editor, "Second");
  click(getButtonByName("Save changes"));
  await waitFor(() => {
    return expect(screen.getByRole("status")).toHaveTextContent(
      "Saved to the original.",
    );
  });
  expect(bodies).toStrictEqual(["Second"]);
  await fill(editor, "Third!");
  click(getButtonByName("Save changes"));
  await waitFor(() => {
    return expect(screen.getByRole("alert")).toHaveTextContent(
      "A newer version",
    );
  });
  expect(editor).toHaveValue("Third!");
  expect(revisions).toStrictEqual([initial, updated]);
});

test("reports an unreadable source and retries a failed upload with the selected replacement", async () => {
  const replacement = new File(["New draft"], "brief.md", {
    type: "text/markdown",
  });
  context.mocks.api(
    artifactAccessContract.getEditableContent,
    ({ respond }) => {
      return respond(200, original());
    },
  );
  context.mocks.http.get(source, () => {
    return new HttpResponse(null, { status: 403 });
  });
  context.mocks.api(
    artifactAccessContract.prepareContentEdit,
    ({ respond }) => {
      return respond(200, {
        editId: updated,
        uploads: [
          { path: "/", url: upload, headers: { "if-none-match": "*" } },
        ],
      });
    },
  );
  let available = false;
  context.mocks.http.put(upload, async ({ request }) => {
    expect(request.headers.get("if-none-match")).toBe("*");
    await expect(request.text()).resolves.toBe("New draft");
    return new HttpResponse(null, { status: available ? 200 : 503 });
  });
  context.mocks.api(artifactAccessContract.commitContentEdit, ({ respond }) => {
    expect(available).toBeTruthy();
    return respond(200, { revision: updated });
  });
  await setupPage({
    context,
    path: `/artifacts/${artifactId}/edit`,
    auth: null,
    host: "app.okou.ai",
  });
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Could not load the original text",
  );
  const input = screen.getByLabelText<HTMLInputElement>("Replacement file");
  await userEvent.upload(input, replacement);
  click(getButtonByName("Save changes"));
  await waitFor(() => {
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Your draft is still here",
    );
    expect(getButtonByName("Save changes")).toBeEnabled();
  });
  expect(input.files?.item(0)).toBe(replacement);
  available = true;
  click(getButtonByName("Save changes"));
  await expect(screen.findByRole("status")).resolves.toHaveTextContent(
    "Saved to the original.",
  );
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
  expect(screen.queryByText("Save changes", { selector: "button" })).toBeNull();
});

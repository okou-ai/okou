import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  assistantRow,
  attachment,
  conversation,
  fileParts,
  serveUploaded,
  userRow,
} from "./attachment-preview-boundaries.ts";
import { artifactFile } from "./chat-attachment-test-helpers.ts";
import {
  artifactSummary,
  fileArtifactDetail,
  hostedSiteArtifactDetail,
  mockArtifactConversation,
  NAVIGATION_ARTIFACT_THREAD_ID,
  openResourceArtifact,
} from "./chat-navigation-artifact-test-helpers.ts";
import {
  findAction,
  queryAction,
} from "./connector-integrations-test-helpers.ts";

const context = testContext();

function enableSidebarReload(enabled = true) {
  context.mocks.api(featureSwitchesContract.enabled, ({ respond }) => {
    return respond(200, {
      enabled: enabled ? [FeatureSwitchKey.ArtifactSidebarReload] : [],
    });
  });
}

test("artifact sidebar reload button follows the feature switch and re-fetches private Office previews", async () => {
  enableSidebarReload(false);
  const file = attachment(
    "brief.docx",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  );
  let resolveCount = 0;
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    resolveCount += 1;
    const url = `https://cdn.okou.io/artifacts/private/${file.id}.docx?sig=v${String(resolveCount)}`;
    return respond(200, {
      url,
      downloadUrl: `${url}&download=1`,
      expiresAt: "2099-01-01T00:00:00.000Z",
      filename: file.filename,
      contentType: file.contentType,
      target: { kind: "file", id: file.id },
    });
  });

  await conversation(context, {
    chatEvents: [assistantRow(`[Brief](${file.path})`)],
    artifacts: [
      artifactFile(file.filename, {
        id: file.id,
        url: file.path,
        contentType: file.contentType,
      }),
    ],
  });
  click(await findAction("link", "Brief"));
  const sidebarOff = await screen.findByTestId("artifact-sidebar");
  await within(sidebarOff).findByTitle("brief.docx preview");
  expect(queryAction("button", "Reload preview", sidebarOff)).toBeNull();
});

test("clicking reload on a private DOCX fetches a fresh URL and keeps focus in the right control group", async () => {
  enableSidebarReload(true);
  const user = userEvent.setup();
  const file = attachment(
    "brief.docx",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  );
  let resolveCount = 0;
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    resolveCount += 1;
    const url = `https://cdn.okou.io/artifacts/private/${file.id}.docx?sig=v${String(resolveCount)}`;
    return respond(200, {
      url,
      downloadUrl: `${url}&download=1`,
      expiresAt: "2099-01-01T00:00:00.000Z",
      filename: file.filename,
      contentType: file.contentType,
      target: { kind: "file", id: file.id },
    });
  });

  await conversation(context, {
    chatEvents: [assistantRow(`[Brief](${file.path})`)],
    artifacts: [
      artifactFile(file.filename, {
        id: file.id,
        url: file.path,
        contentType: file.contentType,
      }),
    ],
  });
  click(await findAction("link", "Brief"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const initialFrame = await within(sidebar).findByTitle("brief.docx preview");
  expect(
    new URL(initialFrame.getAttribute("src")!).searchParams.get("src"),
  ).toContain("sig=v1");

  const reloadButton = await findAction("button", "Reload preview", sidebar);
  const separator = within(sidebar).getByRole("separator");
  const closeButton = await findAction("button", "Close artifact", sidebar);
  expect(
    separator.compareDocumentPosition(reloadButton) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();
  expect(
    reloadButton.compareDocumentPosition(closeButton) &
      Node.DOCUMENT_POSITION_FOLLOWING,
  ).toBeTruthy();

  reloadButton.focus();
  await user.keyboard("{Enter}");

  await waitFor(() => {
    const refreshed = within(sidebar).getByTitle("brief.docx preview");
    expect(
      new URL(refreshed.getAttribute("src")!).searchParams.get("src"),
    ).toContain("sig=v2");
  });
  expect(reloadButton).toHaveFocus();
});

test("reloading a text preview fetches updated content from the server", async () => {
  enableSidebarReload(true);
  const file = attachment("notes.txt", "text/plain");
  serveUploaded(context, [file]);
  let body = "Initial draft content.";
  context.mocks.http.get(file.url.split("?")[0], () => {
    return HttpResponse.text(body);
  });

  await conversation(context, { chatEvents: [userRow(fileParts([file]))] });
  click(await findAction("button", "Open text preview for notes.txt"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(sidebar).findByText("Initial draft content."),
  ).resolves.toBeInTheDocument();

  body = "Updated draft content.";
  click(await findAction("button", "Reload preview", sidebar));
  await expect(
    within(sidebar).findByText("Updated draft content."),
  ).resolves.toBeInTheDocument();
});

test("reloading a catalog hosted-site sidebar re-resolves the preview URL", async () => {
  enableSidebarReload(true);
  const item = artifactSummary(
    crypto.randomUUID(),
    "hosted-site",
    "Launch dashboard",
  );
  const launchUrl = "https://summit.okou.app/";
  const details = hostedSiteArtifactDetail(item, {
    slug: "summit",
    siteId: crypto.randomUUID(),
    url: launchUrl,
  });
  let version = 1;
  context.mocks.api(artifactCatalogContract.preview, ({ params, respond }) => {
    if (params.artifactId !== item.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Not found" },
      });
    }
    return respond(200, {
      url: `https://pv-summit-v${String(version)}.okou.app/`,
      expiresAt: "2099-01-01T00:00:00.000Z",
    });
  });
  context.mocks.api(hostContract.sitePreview, ({ respond }) => {
    return respond(200, { url: launchUrl, expiresAt: null });
  });
  mockArtifactConversation(context, {
    catalog: [item],
    details: new Map([[item.id, details]]),
  });
  await setupPage({
    context,
    path: "/chats/" + NAVIGATION_ARTIFACT_THREAD_ID,
    host: "app.okou.ai",
  });
  await openResourceArtifact("Launch dashboard");
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(
      within(sidebar).getByTestId("artifact-sidebar-body-html"),
    ).toHaveAttribute("src", "https://pv-summit-v1.okou.app/");
  });

  version = 2;
  click(await findAction("button", "Reload preview", sidebar));
  await waitFor(() => {
    expect(
      within(sidebar).getByTestId("artifact-sidebar-body-html"),
    ).toHaveAttribute("src", "https://pv-summit-v2.okou.app/");
  });
});

test("reloading a public DOCX remounts the Office iframe even when the URL is unchanged", async () => {
  enableSidebarReload(true);
  const url = "https://cdn.okou.io/artifacts/field/outputs/brief.docx";
  await conversation(context, {
    chatEvents: [assistantRow(`[Generated brief](${url})`)],
    artifacts: [artifactFile("brief.docx", { url })],
  });
  click(await findAction("link", "Generated brief"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const initialFrame = await within(sidebar).findByTitle("brief.docx preview");

  click(await findAction("button", "Reload preview", sidebar));
  await waitFor(() => {
    const refreshedFrame = within(sidebar).getByTitle("brief.docx preview");
    expect(refreshedFrame).not.toBe(initialFrame);
    expect(refreshedFrame.getAttribute("src")).toBe(
      initialFrame.getAttribute("src"),
    );
  });
});

test("reloading an image sidebar refreshes its presigned image URL", async () => {
  enableSidebarReload(true);
  const file = attachment("hero.png", "image/png");
  let resolveCount = 0;
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    resolveCount += 1;
    const url = `https://cdn.okou.io/artifacts/private/${file.id}.png?sig=v${String(resolveCount)}`;
    return respond(200, {
      url,
      downloadUrl: `${url}&download=1`,
      expiresAt: "2099-01-01T00:00:00.000Z",
      filename: file.filename,
      contentType: file.contentType,
      target: { kind: "file", id: file.id },
    });
  });

  await conversation(context, {
    chatEvents: [assistantRow(`![Hero](${file.path})`)],
    artifacts: [
      artifactFile(file.filename, {
        id: file.id,
        url: file.path,
        contentType: file.contentType,
      }),
    ],
  });
  click(await screen.findByAltText("Hero"));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const initialImage = await within(sidebar).findByTestId(
    "artifact-sidebar-body-image",
  );
  const initialSrc = initialImage.getAttribute("src")!;
  expect(initialSrc).toContain("sig=v");

  click(await findAction("button", "Reload preview", sidebar));
  await waitFor(() => {
    const refreshedImage = within(sidebar).getByTestId(
      "artifact-sidebar-body-image",
    );
    expect(refreshedImage.getAttribute("src")).not.toBe(initialSrc);
    expect(refreshedImage.getAttribute("src")).toContain(
      `sig=v${String(resolveCount)}`,
    );
  });
});

test("unsupported generic files do not render a reload button even when the switch is enabled", async () => {
  enableSidebarReload(true);
  const item = artifactSummary(crypto.randomUUID(), "file", "Release archive");
  const details = fileArtifactDetail(item, {
    fileId: crypto.randomUUID(),
    filename: "bundle.zip",
    url: "https://cdn.okou.io/artifacts/field/outputs/bundle.zip",
    contentType: "application/zip",
  });
  mockArtifactConversation(context, {
    catalog: [item],
    details: new Map([[item.id, details]]),
  });
  await setupPage({
    context,
    path: "/chats/" + NAVIGATION_ARTIFACT_THREAD_ID,
    host: "app.okou.ai",
  });
  await openResourceArtifact("Release archive");
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(sidebar).findByText("No inline preview available for this file."),
  ).resolves.toBeInTheDocument();
  expect(queryAction("button", "Reload preview", sidebar)).toBeNull();
});

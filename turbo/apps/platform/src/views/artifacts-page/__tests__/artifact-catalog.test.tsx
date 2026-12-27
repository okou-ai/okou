import {
  artifactAccessContract,
  type ArtifactEmailInvitation,
  type ArtifactUserShareEntry,
  type ArtifactVisibilityResponse,
  type ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import {
  artifactCatalogContract,
  type ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import {
  click,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { findNamedMenuItem } from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";
import {
  fileArtifactDetail,
  imageArtifactDetail,
} from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import {
  artifact,
  findArtifactAction,
  getButtonByName,
  getCatalogViewport,
  mockArtifactCatalogViewport,
  queryButtonByName,
  setupArtifactCatalogPage,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();

const REPORT = artifact({
  id: "a0000000-0000-4000-a000-000000000f01",
  title: "report.txt",
});

const sharingHost = "app.okou.ai";
const sharingPath = "/artifacts/coast025ab.png";
const sharingOwnerUrl = "https://app.okou.ai/artifacts/owner025ab.png";
const sharingFileId = "55000000-0000-4000-8000-000000000025";

function servePreviewCatalog(summary: ArtifactSummary): void {
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [summary], nextCursor: null });
  });
}

/** A stored file the catalog opens in its preview dialog. */
function serveStoredFile(
  summary: ArtifactSummary,
  file: { readonly filename: string; readonly contentType: string },
): string {
  const url = `https://files.example.test/originals/${file.filename}`;
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    expect(params.artifactId).toBe(summary.id);
    return respond(
      200,
      fileArtifactDetail(summary, {
        ...file,
        fileId: "a0000000-0000-4000-a000-000000000d99",
        url,
      }),
    );
  });
  context.mocks.http.get(url, () => {
    return new HttpResponse(new Uint8Array([0x50, 0x4b, 0x03, 0x04]), {
      headers: { "Content-Type": file.contentType },
    });
  });
  return url;
}

async function openPreview(filename: string): Promise<HTMLElement> {
  click(await findArtifactAction(filename));
  return await screen.findByTestId("artifact-sidebar");
}

/** Serves report.txt as a stored text file the owner can open. */
function serveReportDetail(): void {
  const url = "https://files.example.test/catalog/report.txt";
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    expect(params.artifactId).toBe(REPORT.id);
    return respond(
      200,
      fileArtifactDetail(REPORT, {
        filename: "report.txt",
        contentType: "text/plain",
        fileId: "a0000000-0000-4000-a000-000000000f02",
        url,
      }),
    );
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Quarterly report");
  });
}

/** The catalog the API serves; deleting an artifact removes it. */
function serveDeletionCatalog(initial: readonly ArtifactSummary[]): {
  artifacts: ArtifactSummary[];
} {
  const server = { artifacts: [...initial] };
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: server.artifacts, nextCursor: null });
  });
  return server;
}

function removeFrom(server: { artifacts: ArtifactSummary[] }, id: string) {
  server.artifacts = server.artifacts.filter((item) => {
    return item.id !== id;
  });
}

async function openReport(): Promise<{
  preview: HTMLElement;
  trigger: HTMLElement;
}> {
  click(await findArtifactAction("report.txt"));
  const preview = await screen.findByTestId("artifact-sidebar");
  const trigger = await waitFor(() => {
    const found = getButtonByName("More artifact actions", preview);
    expect(found).toBeEnabled();
    return found;
  });
  return { preview, trigger };
}

/** The catalog card stays in the page while a modal hides it from roles. */
function reportCard(): Element | null {
  return getCatalogViewport().querySelector(
    'button[aria-label="Preview report.txt"]',
  );
}

async function pickDelete() {
  const menu = await screen.findByRole("menu");
  click(await findNamedMenuItem("Delete", menu));
}

async function findConfirmation(): Promise<HTMLElement> {
  return await screen.findByRole("dialog", { name: "Delete report.txt?" });
}

function sharingPermissions(
  visibility: ArtifactVisibilityValue,
): ArtifactVisibilityResponse {
  const sharedUrl =
    visibility === "public" ? "https://a.okou.io/short025ab.png" : null;
  return {
    artifactId: sharingFileId,
    kind: "file",
    visibility,
    audienceRole: "viewer",
    ownerUrl: sharingOwnerUrl,
    shareUrl: sharedUrl,
    shortUrl: sharedUrl,
    organization: { id: "acme", name: "Acme" },
  };
}

async function openSharingOwnerMenu(audience: "private" | "public") {
  const file = "https://media.example.test/coast.png";
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      url: file,
      downloadUrl: file,
      filename: "Coast.png",
      contentType: "image/png",
      expiresAt: "2099-01-01T00:00:00Z",
      artifactId: sharingFileId,
      target: { kind: "file", id: sharingFileId },
    });
  });
  context.mocks.api(artifactAccessContract.getVisibility, ({ respond }) => {
    return respond(200, sharingPermissions(audience));
  });
  await setupPage({
    context,
    host: sharingHost,
    path: sharingPath,
  });
  await expect(
    screen.findByRole("heading", { name: "Coast.png" }),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Share"));
  return await screen.findByRole("combobox", { name: "Who can access" });
}

function chooseSharingAudience(trigger: HTMLElement, name: string) {
  click(trigger);
  click(screen.getByRole("option", { name }));
}

test("Re-read the catalog when one of the member's artifacts changes", async () => {
  const artifactId = "a0000000-0000-4000-a000-000000000c11";
  const server = { title: "launch-plan.txt" };
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, {
      artifacts: [artifact({ id: artifactId, title: server.title })],
      nextCursor: null,
    });
  });
  await setupArtifactCatalogPage(context);
  await expect(
    screen.findByText("launch-plan.txt"),
  ).resolves.toBeInTheDocument();

  // The member's artifact is updated elsewhere, for example by a Drive sync.
  server.title = "synced-plan.txt";
  context.mocks.ably.trigger("artifact:changed", { artifactId });

  await expect(
    screen.findByText("synced-plan.txt"),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("launch-plan.txt")).not.toBeInTheDocument();
});

test("artifact-catalog-pagination-001 closes a later-page deep link back to its Images result", async () => {
  const first = artifact({ title: "Valley", kind: "image" });
  const chosen = artifact({
    title: "Ridge.png",
    kind: "image",
    id: "51000000-0000-4000-8000-000000000025",
  });
  const url = "https://media.example.test/maps/ridge.png";
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    if (query.kind !== "image") {
      return respond(200, { artifacts: [], nextCursor: null });
    }
    return query.cursor === "next-survey"
      ? respond(200, { artifacts: [chosen], nextCursor: null })
      : respond(200, { artifacts: [first], nextCursor: "next-survey" });
  });
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    return params.artifactId === chosen.id
      ? respond(
          200,
          imageArtifactDetail(chosen, {
            fileId: chosen.id,
            filename: chosen.title,
            url,
          }),
        )
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown survey" },
        });
  });
  const page =
    "/artifacts?tab=image&pnl_type=artifact&pnl_artifactId=" + chosen.id;
  await setupArtifactCatalogPage(context, { path: page });
  const preview = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(preview).findByAltText(chosen.title),
  ).resolves.toHaveAttribute("src", url);
  const catalog = screen.getByRole("main", { hidden: true });
  await expect(
    within(catalog).findByText(chosen.title),
  ).resolves.toBeInTheDocument();
  expect(location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(location.search).get("pnl_artifactId")).toBe(
    chosen.id,
  );
  expect(new URLSearchParams(location.search).get("tab")).toBe("image");
  click(getButtonByName("Close artifact", preview));
  await waitFor(() => {
    return expect(
      screen.queryByTestId("artifact-sidebar"),
    ).not.toBeInTheDocument();
  });
  expect(location.pathname + location.search).toBe("/artifacts?tab=image");
  expect(
    within(screen.getByRole("main")).getByText(chosen.title),
  ).toBeVisible();
});

test("HTML artifact cards resolve their stored private cover image", async () => {
  mockArtifactCatalogViewport();
  const coverId = "a0000000-0000-4000-a000-000000000d01";
  const authorizedCover =
    "https://private-files.example.test/covers/quarterly.png?grant=signed";
  servePreviewCatalog(
    artifact({
      id: "a0000000-0000-4000-a000-000000000d02",
      kind: "hosted-site",
      title: "Quarterly site",
      thumbnail: { url: artifactReferencePath(coverId, "cover.png") },
    }),
  );
  context.mocks.api(artifactLibraryPreviewsContract.resolve, ({ respond }) => {
    return respond(200, {
      previews: [
        {
          artifactId: "a0000000-0000-4000-a000-000000000d02",
          url: authorizedCover,
          expiresAt: "2099-01-01T00:00:00.000Z",
          contentType: "image/png",
        },
      ],
    });
  });

  await setupArtifactCatalogPage(context);

  const card = await screen.findByRole("article", { name: "Quarterly site" });
  await waitFor(() => {
    expect(
      within(card).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute("src", authorizedCover);
  });
});

test("A binary can be downloaded from its preview", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000d11",
    title: "release-bundle.zip",
  });
  servePreviewCatalog(summary);
  const url = serveStoredFile(summary, {
    filename: "release-bundle.zip",
    contentType: "application/zip",
  });
  const browser = context.mocks.browser.blobDownload();
  await setupArtifactCatalogPage(context, { path: "/artifacts?tab=file" });
  const preview = await openPreview("release-bundle.zip");

  click(getButtonByName("Download artifact", preview));
  click(within(await screen.findByRole("menu")).getByText("Download"));

  await waitFor(() => {
    expect(
      browser.downloads.map(({ url: source, filename }) => {
        return { source, filename };
      }),
    ).toStrictEqual([{ source: url, filename: "release-bundle.zip" }]);
  });
});

test("A native PPTX in Presentations keeps its Office preview and original download", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000d21",
    title: "quarterly-review.pptx",
  });
  servePreviewCatalog(summary);
  const url = serveStoredFile(summary, {
    filename: "quarterly-review.pptx",
    contentType:
      "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  });
  const browser = context.mocks.browser.blobDownload();
  await setupArtifactCatalogPage(context, {
    path: "/artifacts?tab=presentation",
  });
  const preview = await openPreview("quarterly-review.pptx");
  await expect(
    within(preview).findByTestId("artifact-sidebar-body-office"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Download artifact", preview));
  const download = await waitFor(() => {
    const item = queryAllByRoleFast("menuitem").find((candidate) => {
      return candidate.textContent?.trim() === "Download";
    });
    expect(item).toBeEnabled();
    return item as HTMLElement;
  });

  click(download);

  await waitFor(() => {
    expect(
      browser.downloads.map(({ url: source, filename }) => {
        return { source, filename };
      }),
    ).toStrictEqual([{ source: url, filename: "quarterly-review.pptx" }]);
  });
  const viewer = new URL(
    within(preview)
      .getByTestId("artifact-sidebar-body-office")
      .getAttribute("src") ?? "",
  );
  expect(`${viewer.origin}${viewer.pathname}`).toBe(
    "https://view.officeapps.live.com/op/embed.aspx",
  );
  expect(viewer.searchParams.get("src")).toBe(url);
});

test("artifact-json-preview-001 reads the stored numeric literal in the catalog tree and source", async () => {
  const source = '{"catalog":{"items":[1,2],"version":1.00}}';
  const summary = artifact({ title: "catalog.json" });
  const file = {
    filename: summary.title,
    contentType: "application/json",
    fileId: summary.id,
    url: "https://content.example.test/inventory.json",
  };
  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [summary], nextCursor: null });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, fileArtifactDetail(summary, file));
  });
  context.mocks.http.get(file.url, () => {
    return HttpResponse.text(source, {
      headers: { "Content-Type": "application/json" },
    });
  });
  await setupPage({ context, path: "/artifacts?tab=file" });
  click(await findArtifactAction(summary.title));
  const sidebar = await screen.findByTestId("artifact-sidebar");
  const preview = within(sidebar);
  expect(preview.getByText(summary.title)).toBeVisible();
  click(await preview.findByLabelText('Expand "catalog"'));
  expect(preview.getByText("1.00")).toBeInTheDocument();
  click(preview.getByLabelText('Expand "items"'));
  expect(preview.getByText("[1]")).toBeInTheDocument();
  click(getButtonByName("Source", sidebar));
  expect(preview.getByText(source, { selector: "pre" }).textContent).toBe(
    source,
  );
});

test("preview cancellation and deletion keep the catalog consistent in the catalog sidebar", async () => {
  const server = serveDeletionCatalog([REPORT]);
  serveReportDetail();
  const requested = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  context.mocks.api(
    artifactCatalogContract.delete,
    async ({ params, respond }) => {
      requested.resolve();
      await release.promise;
      removeFrom(server, params.artifactId);
      return respond(200, { deleted: true });
    },
  );
  await setupPage({
    context,
    path: "/artifacts",
  });
  const { trigger } = await openReport();
  const user = userEvent.setup({ delay: null });

  click(trigger);
  await pickDelete();
  const cancelled = await findConfirmation();
  expect(cancelled).toHaveTextContent(
    "Copies already downloaded or saved to other services will remain.",
  );
  click(getButtonByName("Cancel", cancelled));
  await waitFor(() => {
    expect(cancelled).not.toBeInTheDocument();
  });
  expect(trigger).toHaveFocus();

  await user.keyboard("{Enter}");
  const actions = await screen.findByRole("menu");
  const deleteAction = await findNamedMenuItem("Delete", actions);
  await waitFor(() => {
    return expect(deleteAction).toHaveFocus();
  });
  await user.keyboard("{Enter}");
  const escaped = await findConfirmation();
  await user.keyboard("{Escape}");
  await waitFor(() => {
    expect(escaped).not.toBeInTheDocument();
  });
  expect(trigger).toHaveFocus();

  click(trigger);
  await pickDelete();
  const confirmation = await findConfirmation();
  click(getButtonByName("Delete", confirmation));
  await requested.promise;

  await waitFor(() => {
    expect(getButtonByName("Deleting…", confirmation)).toBeDisabled();
  });
  expect(getButtonByName("Cancel", confirmation)).toBeDisabled();
  expect(queryButtonByName("Close", confirmation)).toBeUndefined();
  await user.keyboard("{Escape}");
  expect(confirmation).toBeInTheDocument();
  expect(reportCard()).toBeInTheDocument();

  release.resolve();

  await expect(
    screen.findByText("Artifact deleted"),
  ).resolves.toBeInTheDocument();
  await expect(
    screen.findByText("No artifacts found"),
  ).resolves.toBeInTheDocument();
  expect(reportCard()).toBeNull();
  await waitFor(() => {
    expect(getCatalogViewport()).toHaveFocus();
  });
});

test("a failed deletion can be cancelled, reopened, and retried", async () => {
  const server = serveDeletionCatalog([REPORT]);
  serveReportDetail();
  const attempts = { failNext: true };
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    if (attempts.failNext) {
      attempts.failNext = false;
      return respond(503, {
        error: {
          code: "SERVICE_UNAVAILABLE",
          message: "Could not delete artifact",
        },
      });
    }
    removeFrom(server, params.artifactId);
    return respond(200, { deleted: true });
  });
  await setupPage({ context, path: "/artifacts" });
  const first = await openReport();
  click(first.trigger);
  await pickDelete();
  const failed = await findConfirmation();

  click(getButtonByName("Delete", failed));

  await expect(
    screen.findByText("Could not delete artifact"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(getButtonByName("Delete", failed)).toBeEnabled();
  });
  expect(screen.queryByText("Artifact deleted")).not.toBeInTheDocument();
  expect(reportCard()).toBeInTheDocument();
  click(getButtonByName("Cancel", failed));
  await waitFor(() => {
    expect(failed).not.toBeInTheDocument();
  });
  expect(first.trigger).toHaveFocus();

  click(getButtonByName("Close artifact", first.preview));
  await waitFor(() => {
    expect(first.preview).not.toBeInTheDocument();
  });
  const second = await openReport();
  click(second.trigger);
  await pickDelete();
  click(getButtonByName("Delete", await findConfirmation()));

  await expect(
    screen.findByText("No artifacts found"),
  ).resolves.toBeInTheDocument();
  expect(reportCard()).toBeNull();
});

test("Deleting an artifact from its Library row closes that artifact's open preview", async () => {
  mockArtifactCatalogViewport();
  const server = serveDeletionCatalog([REPORT]);
  serveReportDetail();
  context.mocks.api(artifactCatalogContract.delete, ({ params, respond }) => {
    removeFrom(server, params.artifactId);
    return respond(200, { deleted: true });
  });
  await setupArtifactCatalogPage(context);
  const { preview } = await openReport();
  const viewport = getCatalogViewport();
  click(getButtonByName("More artifact actions", viewport));
  await pickDelete();
  click(getButtonByName("Delete", await findConfirmation()));
  await screen.findByText("Artifact deleted");
  await waitFor(() => {
    expect(preview).not.toBeInTheDocument();
    expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
    expect(reportCard()).toBeNull();
  });
});

test("deleting a later-page artifact discards stale pages when the catalog refreshes", async () => {
  const keep = artifact({
    id: "a0000000-0000-4000-a000-000000000f11",
    title: "keep-this.txt",
  });
  const server = { reportDeleted: false };
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    if (server.reportDeleted) {
      return respond(200, { artifacts: [keep], nextCursor: null });
    }
    return respond(
      200,
      query.cursor === "later"
        ? { artifacts: [REPORT], nextCursor: null }
        : { artifacts: [keep], nextCursor: "later" },
    );
  });
  serveReportDetail();
  context.mocks.api(artifactCatalogContract.delete, ({ respond }) => {
    server.reportDeleted = true;
    return respond(200, { deleted: true });
  });
  await setupPage({ context, path: "/artifacts" });
  await findArtifactAction("keep-this.txt");

  // Scrolling to the end of the catalog loads its next page.
  fireEvent.scroll(getCatalogViewport());
  const report = await findArtifactAction("report.txt");
  const { trigger } = await openReport();
  click(trigger);
  await pickDelete();
  click(getButtonByName("Delete", await findConfirmation()));

  await expect(
    screen.findByText("Artifact deleted"),
  ).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(report).not.toBeInTheDocument();
  });
  expect(
    within(getCatalogViewport()).queryByText("report.txt"),
  ).not.toBeInTheDocument();
  expect(getButtonByName("Preview keep-this.txt")).toBeEnabled();
});

test("artifact-sharing-001 explains the three audiences to the private file owner", async () => {
  const trigger = await openSharingOwnerMenu("private");
  expect(trigger).toHaveTextContent("Invited people");
  click(trigger);
  for (const [name, description, selected] of [
    ["Invited people", "Only you and invited people", "true"],
    ["Workspace", "Acme members and invited people", "false"],
    ["Anyone", "Anyone with the link", "false"],
  ] as const) {
    const choice = screen.getByRole("option", { name });
    expect(choice).toHaveAccessibleDescription(description);
    expect(choice).toHaveAttribute("aria-selected", selected);
  }
  click(screen.getByRole("option", { name: "Invited people" }));
  expect(getButtonByName("Invitation role")).toHaveTextContent("Can view");
  expect(getButtonByName("Copy link")).toBeEnabled();
});

test("artifact-sharing-004 copies the permission response's canonical owner address", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openSharingOwnerMenu("public");
  click(getButtonByName("Copy link"));
  await waitFor(() => {
    return expect(clipboard.writes).toStrictEqual([sharingOwnerUrl]);
  });
});

test("artifact-sharing-007 returns to the full artifact link after the visitor explicitly chooses sign-in", async () => {
  const navigation = context.mocks.browser.locationAssign();
  const route =
    sharingPath +
    "?redirect_url=" +
    encodeURIComponent("https://outside.example.test/other") +
    "#coast";
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "No public file" },
    });
  });
  await setupPage({ context, path: route, auth: null, host: sharingHost });
  await expect(
    screen.findByRole("heading", { name: "You can’t view this artifact" }),
  ).resolves.toBeInTheDocument();
  expect(navigation.calls).toStrictEqual([]);
  click(getButtonByName("Sign in"));
  await waitFor(() => {
    const destination = new URL(navigation.calls[0] ?? "", location.href);
    expect(destination.origin + destination.pathname).toBe(
      "https://" + sharingHost + "/sign-in",
    );
    expect(
      new URLSearchParams(destination.hash.split("?")[1]).get("redirect_url"),
    ).toBe("https://" + sharingHost + route);
  });
});

test("artifact-sharing-002 The owner copies the canonical link across all audiences", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const amendments: ArtifactVisibilityValue[] = [];
  context.mocks.api(
    artifactAccessContract.updateVisibility,
    ({ body, respond }) => {
      amendments.push(body.visibility);
      return respond(200, sharingPermissions(body.visibility));
    },
  );
  const trigger = await openSharingOwnerMenu("private");
  await expect(
    screen.findByRole("combobox", { name: "Share with people" }),
  ).resolves.toBeVisible();
  expect(screen.queryByRole("textbox")).toBeNull();
  const labels = ["Workspace", "Anyone", "Invited people"];
  for (const [index, label] of labels.entries()) {
    chooseSharingAudience(trigger, label);
    await waitFor(() => {
      return expect(amendments).toHaveLength(index + 1);
    });
    await waitFor(() => {
      return expect(trigger).toHaveTextContent(label);
    });
    click(getButtonByName("Copy link"));
    await waitFor(() => {
      return expect(clipboard.writes[index]).toBe(sharingOwnerUrl);
    });
  }
  expect(amendments).toStrictEqual(["organization", "public", "private"]);
});

test("an owner can paste an address, choose the invitation role and manage the resulting grant", async () => {
  const account = {
    userId: "sam",
    name: "Sam Chen",
    email: "sam@example.test",
  };
  let shares: ArtifactUserShareEntry[] = [];
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [account] });
    },
  );
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares, invitations: [] });
  });
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    expect(body).toStrictEqual({ userId: account.userId, role: "editor" });
    const share = { ...account, role: "editor" as const };
    shares = [share];
    return respond(200, { share });
  });
  context.mocks.api(
    artifactAccessContract.removeShare,
    ({ params, respond }) => {
      shares = [];
      return respond(200, { removed: params.userId });
    },
  );
  await openSharingOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const role = getButtonByName("Invitation role");
  const user = userEvent.setup();
  input.focus();
  await user.paste(account.email);
  await screen.findByText(account.name);
  role.focus();
  await user.keyboard("{Enter}");
  const invitation = within(
    await screen.findByRole("menu", { name: "Invitation role" }),
  );
  expect(invitation.getByText("Can view")).toBeChecked();
  click(invitation.getByText("Can edit"));
  expect(input).toHaveValue(account.email);
  expect(role).toHaveTextContent("Can edit");
  click(getButtonByName("Invite"));
  const member = await screen.findByLabelText(account.email);
  expect(member).toHaveTextContent("Can edit");
  click(member);
  const access = within(
    await screen.findByRole("menu", { name: account.email }),
  );
  expect(access.getByText("Can edit")).toBeChecked();
  click(access.getByText("Remove access"));
  await waitFor(() => {
    expect(screen.queryByText(account.email)).not.toBeInTheDocument();
  });
});

test("Retrying an invitation keeps the editor role until the invitation succeeds", async () => {
  const email = "editor@example.test";
  let limited = true;
  let invitations: ArtifactEmailInvitation[] = [];
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations });
  });
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [] });
    },
  );
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    if (limited) {
      return respond(429, {
        error: { code: "RATE_LIMITED", message: "Try inviting again later" },
      });
    }
    expect(body).toStrictEqual({ email, role: "editor" });
    const invitation: ArtifactEmailInvitation = {
      invitationId: crypto.randomUUID(),
      email,
      role: "editor",
    };
    invitations = [invitation];
    return respond(202, { invitation });
  });

  await openSharingOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const role = getButtonByName("Invitation role");
  const user = userEvent.setup();
  input.focus();
  await user.paste(email);
  await user.click(role);
  const menu = await screen.findByRole("menu", { name: "Invitation role" });
  click(within(menu).getByText("Can edit"));
  const invite = getButtonByName("Invite");
  click(invite);
  await screen.findByText("Could not update sharing. Try again shortly.");
  expect(input).toHaveValue(email);
  expect(role).toHaveTextContent("Can edit");
  expect(invite).toBeEnabled();

  limited = false;
  click(invite);
  await expect(screen.findByLabelText(email)).resolves.toHaveTextContent(
    "Can edit",
  );
  expect(input).toHaveValue("");
  expect(role).toHaveTextContent("Can view");
});

test("public links have one role and switching back restores the invitation controls", async () => {
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, {
      invitations: [],
      shares: [
        { userId: "invitee", email: "invitee@example.test", role: "editor" },
      ],
    });
  });
  const changes: unknown[] = [];
  context.mocks.api(
    artifactAccessContract.updateVisibility,
    ({ body, respond }) => {
      changes.push(body);
      return respond(200, {
        ...sharingPermissions(body.visibility),
        audienceRole: body.audienceRole ?? "viewer",
      });
    },
  );
  const trigger = await openSharingOwnerMenu("private");
  const inviteRole = await screen.findByLabelText("Invitation role");
  const recipient = screen.getByLabelText("Share with people");
  expect(recipient).toBeVisible();
  expect(
    recipient.closest('[data-slot="command-input-wrapper"]'),
  ).toContainElement(inviteRole);
  await expect(
    screen.findByLabelText("invitee@example.test"),
  ).resolves.toHaveTextContent("Can edit");
  chooseSharingAudience(trigger, "Workspace");
  await waitFor(() => {
    expect(trigger).toHaveAccessibleDescription(
      "Acme members and invited people",
    );
  });
  expect(
    screen.getByLabelText("Workspace", {
      selector: 'button:not([role="combobox"])',
    }),
  ).toHaveTextContent("Can view");
  expect(inviteRole).toBeVisible();
  chooseSharingAudience(trigger, "Anyone");
  const publicRole = await screen.findByLabelText("Anyone", {
    selector: 'button:not([role="combobox"])',
  });
  expect(publicRole).toHaveTextContent("Can view");
  expect(trigger).toHaveAccessibleDescription("Anyone with the link");
  expect(screen.queryByLabelText("Invitation role")).toBeNull();
  expect(screen.queryByText("invitee@example.test")).toBeNull();
  click(publicRole);
  const publicMenu = within(
    await screen.findByRole("menu", { name: "Anyone" }),
  );
  click(publicMenu.getByText("Can edit"));
  await waitFor(() => {
    return expect(changes).toContainEqual({
      visibility: "public",
      audienceRole: "editor",
      expectedVisibility: "public",
    });
  });
  chooseSharingAudience(trigger, "Invited people");
  await expect(
    screen.findByLabelText("invitee@example.test"),
  ).resolves.toHaveTextContent("Can edit");
});

test("an owner can invite an external email and manage its pending invitation", async () => {
  const invitation: ArtifactEmailInvitation = {
    invitationId: "55000000-0000-4000-8000-000000000778",
    email: "external@example.test",
    role: "viewer",
  };
  let invitations: ArtifactEmailInvitation[] = [];
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [] });
    },
  );
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations });
  });
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    expect(body).toStrictEqual({ email: invitation.email, role: "viewer" });
    invitations = [invitation];
    return respond(202, { invitation });
  });
  context.mocks.api(
    artifactAccessContract.updateInvitationRole,
    ({ params, body, respond }) => {
      expect(params.invitationId).toBe(invitation.invitationId);
      invitations = [{ ...invitation, role: body.role }];
      return respond(200, { role: body.role });
    },
  );
  context.mocks.api(
    artifactAccessContract.removeInvitation,
    ({ params, respond }) => {
      invitations = [];
      return respond(200, { removed: params.invitationId });
    },
  );
  await openSharingOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const user = userEvent.setup();
  input.focus();
  await user.paste(invitation.email);
  await user.keyboard("{Enter}");
  const recipient = await screen.findByLabelText(invitation.email);
  expect(recipient).toHaveTextContent("Can view");
  expect(screen.getByText("Invitation pending")).toBeInTheDocument();
  click(recipient);
  click(
    within(
      await screen.findByRole("menu", { name: invitation.email }),
    ).getByText("Can edit"),
  );
  await waitFor(() => {
    return expect(recipient).toHaveTextContent("Can edit");
  });
  click(recipient);
  click(
    within(
      await screen.findByRole("menu", { name: invitation.email }),
    ).getByText("Remove access"),
  );
  await waitFor(() => {
    return expect(screen.queryByText(invitation.email)).not.toBeInTheDocument();
  });
});

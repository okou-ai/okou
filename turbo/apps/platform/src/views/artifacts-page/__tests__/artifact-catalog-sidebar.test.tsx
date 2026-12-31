import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import {
  artifactSnapshot,
  serveArtifactDirectory,
} from "../../../mocks/artifact-snapshot.ts";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import {
  artifactCatalogContract,
  type ArtifactDetail,
  type ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";

import { findNamedMenuItem } from "../../okou-page/__tests__/chat-attachment-test-helpers.ts";
import {
  click,
  setupPage,
  startPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  fileArtifactDetail,
  hostedSiteArtifactDetail,
} from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import {
  artifact,
  findArtifactAction,
  getButtonByName,
  queryButtonByName,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();

function serveCatalog(summary: ArtifactSummary): void {
  serveArtifactDirectory(context, [summary]);
}

function storedFile(
  summary: ArtifactSummary,
  filename: string,
  contentType: string,
  fileId = "a0000000-0000-4000-a000-000000000e99",
): { readonly detail: ArtifactDetail; readonly url: string } {
  const url = `https://files.example.test/catalog/${filename}`;
  return {
    detail: fileArtifactDetail(summary, {
      filename,
      contentType,
      fileId,
      url,
    }),
    url,
  };
}

function openCatalog(path = "/artifacts") {
  return setupPage({
    context,
    path,
  });
}

function sidebar(): HTMLElement | null {
  return document.querySelector<HTMLElement>(
    '[data-testid="artifact-sidebar"]',
  );
}

test("An editor previews the original from the catalog and can return to the list", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000e01",
    accessRole: "editor",
    title: "launch-plan.txt",
  });
  serveCatalog(summary);
  const { detail, url } = storedFile(summary, "launch-plan.txt", "text/plain");
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("The launch plan is ready");
  });
  await openCatalog();

  click(await findArtifactAction("launch-plan.txt"));

  const lightbox = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(lightbox).findByText("The launch plan is ready"),
  ).resolves.toBeInTheDocument();
  const reader = await within(lightbox).findByTestId(
    "artifact-sidebar-open-external",
  );
  expect(reader).toHaveAttribute(
    "href",
    "/artifacts/a000000000004000a000000000000e99.txt",
  );
  expect(reader).toHaveAttribute("target", "_blank");
  click(getButtonByName("Close artifact", lightbox));

  await waitFor(() => {
    expect(lightbox).not.toBeInTheDocument();
  });
  expect(getButtonByName("Preview launch-plan.txt")).toBeEnabled();
});

test("A different artifact refreshes the Library list without reloading the open file", async () => {
  const item = artifact({ title: "Field-notes.txt" });
  const added = artifact({
    id: "a0000000-0000-4000-a000-000000000e12",
    title: "Appendix.txt",
  });
  const { detail, url } = storedFile(item, item.title, "text/plain");
  const items = [item];
  let reads = 0;
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(200, artifactSnapshot([...items]));
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    reads++;
    return respond(200, detail);
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Field observations");
  });
  await openCatalog();
  click(await findArtifactAction(item.title));
  const panel = await screen.findByTestId("artifact-sidebar");
  await within(panel).findByText("Field observations");
  items.push(added);
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: added.id });
  });
  await expect(findArtifactAction(added.title)).resolves.toBeInTheDocument();
  expect(within(panel).getByText("Field observations")).toBeInTheDocument();
  expect(reads).toBe(1);
});

test("Deleting the open file elsewhere leaves its Library URL open with an unavailable preview", async () => {
  const item = artifact({ title: "Draft.txt" });
  const { detail, url } = storedFile(item, item.title, "text/plain");
  let deleted = false;
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(200, artifactSnapshot(deleted ? [] : [item]));
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return deleted
      ? respond(404, {
          error: { code: "NOT_FOUND", message: "Artifact not found" },
        })
      : respond(200, detail);
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Review copy");
  });
  await openCatalog();
  click(await findArtifactAction(item.title));
  await within(await screen.findByTestId("artifact-sidebar")).findByText(
    "Review copy",
  );
  const location = window.location.href;

  deleted = true;
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: item.id });
  });
  await expect(
    screen.findByText("This artifact is no longer available."),
  ).resolves.toBeInTheDocument();
  expect(screen.queryByText("Review copy")).toBeNull();
  expect(window.location.href).toBe(location);
});

test("An open preview loses Delete when its owner becomes an editor", async () => {
  const item = artifact({ title: "Draft.txt" });
  const { detail, url } = storedFile(item, item.title, "text/plain");
  let current = detail;
  let reads = 0;
  serveCatalog(item);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    reads++;
    return respond(200, current);
  });
  context.mocks.api(artifactFavoritesContract.resolve, ({ respond }) => {
    return respond(200, { artifactId: item.id, favorited: false });
  });
  context.mocks.http.get(url, () => {
    return HttpResponse.text("Shared text");
  });
  await openCatalog();
  click(await findArtifactAction(item.title));
  const openActions = async () => {
    const preview = await screen.findByTestId("artifact-sidebar");
    await expect(
      within(preview).findByText("Shared text"),
    ).resolves.toBeInTheDocument();
    click(
      await waitFor(() => {
        return getButtonByName("More artifact actions", preview);
      }),
    );
  };
  await openActions();
  await expect(findNamedMenuItem("Delete")).resolves.toBeInTheDocument();

  current = { ...detail, accessRole: "editor" };
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: item.id });
  });
  await waitFor(() => {
    expect(screen.queryByRole("menu")).toBeNull();
  });
  await openActions();
  await expect(
    findNamedMenuItem("Add to favorites"),
  ).resolves.toBeInTheDocument();
  expect(
    queryAllByRoleFast("menuitem").map((item) => {
      return item.textContent?.trim();
    }),
  ).toStrictEqual(["Add to favorites"]);
  expect(reads).toBe(2);
});

test("A routed website preview opens in the sidebar and Close returns to its catalog", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000e11",
    kind: "hosted-site",
    title: "Release website",
  });
  serveCatalog(summary);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, {
      ...summary,
      kind: "hosted-site",
      site: {
        id: "a0000000-0000-4000-a000-000000000e12",
        slug: "release",
        publicSlug: "release",
        url: "https://release.example.test/",
        deploymentVersion: 3,
        entrypoint: "/index.html",
        spaFallback: false,
      },
    });
  });
  await openCatalog(
    `/artifacts?tab=hosted-site&pnl_type=artifact&pnl_artifactId=${summary.id}`,
  );
  await waitFor(() => {
    expect(sidebar()).toBeInTheDocument();
  });
  const panel = sidebar() as HTMLElement;

  click(getButtonByName("Enter fullscreen", panel));
  await waitFor(() => {
    expect(queryButtonByName("Exit fullscreen", panel)).toBeDefined();
  });
  click(getButtonByName("Exit fullscreen", panel));
  await waitFor(() => {
    expect(queryButtonByName("Enter fullscreen", panel)).toBeDefined();
  });

  click(getButtonByName("Close artifact", panel));

  await waitFor(() => {
    expect(
      new URLSearchParams(window.location.search).has("pnl_artifactId"),
    ).toBeFalsy();
  });
  expect(window.location.pathname).toBe("/artifacts");
  expect(new URLSearchParams(window.location.search).get("tab")).toBe(
    "hosted-site",
  );
  await waitFor(() => {
    expect(sidebar()).toBeNull();
  });
  expect(getButtonByName("Preview Release website")).toBeEnabled();
});

test("Switching catalog websites keeps a late domain read from changing the selected site's permissions", async () => {
  const first = artifact({
    id: "a0000000-0000-4000-a000-000000000e41",
    kind: "hosted-site",
    title: "First website",
  });
  const second = artifact({
    id: "a0000000-0000-4000-a000-000000000e42",
    kind: "hosted-site",
    title: "Second website",
  });
  const sites = [first, second].map((item, index) => {
    const slug = index === 0 ? "first-website" : "second-website";
    return {
      item,
      siteId: item.id,
      artifactId: item.id,
      publicSlug: slug,
      url: `https://${slug}.okou.app`,
      isActive: true,
    };
  });
  const began = context.mocks.deferred<void>();
  const release = context.mocks.deferred<void>();
  serveArtifactDirectory(context, [first, second]);
  const detailReads: string[] = [];
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    detailReads.push(params.artifactId);
    const site = sites.find((site) => {
      return site.item.id === params.artifactId;
    })!;
    return respond(
      200,
      hostedSiteArtifactDetail(site.item, {
        siteId: site.siteId,
        slug: site.publicSlug,
        url: site.url,
      }),
    );
  });
  context.mocks.api(hostContract.siteUrl, ({ params, respond }) => {
    const site = sites.find((site) => {
      return site.publicSlug === params.publicSlug;
    })!;
    return respond(200, site);
  });
  context.mocks.api(
    artifactAccessContract.getVisibility,
    ({ params, respond }) => {
      const site = sites.find((item) => {
        return item.siteId === params.artifactId;
      })!;
      const visibility = params.artifactId === first.id ? "public" : "private";
      return respond(200, {
        artifactId: params.artifactId,
        kind: "hosted-site",
        visibility,
        ownerUrl: site.url,
        shareUrl: visibility === "public" ? site.url : null,
        shortUrl: null,
        organization: { id: "org_default", name: "Default Org" },
      });
    },
  );
  context.mocks.api(hostContract.siteBanner, ({ params, respond }) => {
    return respond(200, {
      siteId: params.siteId,
      showBanner: params.siteId === first.id,
      revision: null,
    });
  });
  context.mocks.api(hostContract.siteDomains, async ({ params, respond }) => {
    if (params.siteId === first.id) {
      began.resolve();
      await release.promise;
    }
    const site = sites.find((site) => {
      return site.siteId === params.siteId;
    })!;
    return respond(200, {
      siteId: site.siteId,
      defaultUrl: site.url,
      effectiveUrl: site.url,
      selectedDomainId: null,
      revision: "00000000-0000-4000-8000-000000000053",
      allowed: true,
      domains: [],
    });
  });
  await setupPage({
    context,
    path: "/artifacts?tab=hosted-site",
    host: "app.okou.ai",
  });
  click(await findArtifactAction(first.title));
  const preview = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(getButtonByName("Share artifact", preview)).toBeEnabled();
  });
  click(getButtonByName("Share artifact", preview));
  const firstMenu = await screen.findByRole("dialog", {
    name: "Share artifact",
  });
  expect(
    within(firstMenu).getByRole("combobox", { name: "Who can access" }),
  ).toHaveTextContent("Anyone");
  click(getButtonByName("Customize URL", firstMenu));
  await began.promise;
  await userEvent.keyboard("{Escape}");
  await waitFor(() => {
    expect(firstMenu).not.toBeInTheDocument();
  });

  click(getButtonByName("Preview Second website"));
  const selectedPreview = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(within(selectedPreview).getByText(second.title)).toBeInTheDocument();
    expect(getButtonByName("Share artifact", selectedPreview)).toBeEnabled();
  });
  click(getButtonByName("Share artifact", selectedPreview));
  const secondMenu = await screen.findByRole("dialog", {
    name: "Share artifact",
  });
  await act(() => {
    release.resolve();
    return release.promise;
  });
  expect(
    within(secondMenu).getByRole("combobox", { name: "Who can access" }),
  ).toHaveTextContent("Invited people");
  await expect(
    within(secondMenu).findByRole("switch", { name: "Show Okou banner" }),
  ).resolves.not.toBeChecked();
  expect(detailReads).toStrictEqual([first.id, second.id]);
});

test("Binary artifacts open a download-capable sidebar instead of downloading on click", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000e21",
    title: "release-bundle.bin",
  });
  serveCatalog(summary);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      storedFile(summary, summary.title, "application/octet-stream").detail,
    );
  });
  const browser = context.mocks.browser.blobDownload();
  await openCatalog();

  click(await findArtifactAction(summary.title));

  await waitFor(() => {
    expect(sidebar()).toBeInTheDocument();
  });
  const panel = sidebar() as HTMLElement;
  await expect(
    within(panel).findAllByText(summary.title),
  ).resolves.not.toHaveLength(0);
  expect(getButtonByName("Download artifact", panel)).toBeEnabled();
  expect(browser.downloads).toStrictEqual([]);
});

test("Closing a loading sidebar cancels its preview and allows a later reopen", async () => {
  const summary = artifact({
    id: "a0000000-0000-4000-a000-000000000e31",
    title: "pending.pdf",
  });
  serveCatalog(summary);
  const { detail, url } = storedFile(summary, "pending.pdf", "application/pdf");
  const firstRead = { held: true };
  const release = context.mocks.deferred<void>();
  const answered = context.mocks.deferred<void>();
  context.mocks.api(artifactCatalogContract.get, async ({ respond }) => {
    if (firstRead.held) {
      firstRead.held = false;
      await release.promise;
      answered.resolve();
    }
    return respond(200, detail);
  });
  await openCatalog();
  const card = await findArtifactAction("pending.pdf");

  click(card);

  const loading = await screen.findByRole("complementary", {
    name: "Artifact",
  });
  expect(getButtonByName("Share artifact", loading)).toBeDisabled();
  for (const name of [
    "Download artifact",
    "More artifact actions",
    "Enter fullscreen",
  ]) {
    expect(getButtonByName(name, loading)).toBeEnabled();
  }
  const [popout] = queryAllByRoleFast("link", loading);
  expect(popout).toHaveAccessibleName("Open in a new window");
  expect(popout).toHaveAttribute("target", "_blank");
  expect(popout).toHaveAttribute(
    "href",
    "/artifact-window?pnl_type=artifact&pnl_artifactId=" + summary.id,
  );
  click(getButtonByName("Close artifact", loading));
  await waitFor(() => {
    expect(loading).not.toBeInTheDocument();
  });

  release.resolve();
  await answered.promise;
  click(card);

  const frame = await screen.findByTestId("artifact-sidebar-body-pdf");
  expect(frame).toHaveAttribute("src", `${url}#navpanes=0`);
});

test("A missing Library image reports its error in the panel even when chat uses Dialog", async () => {
  context.mocks.data.userPreferences({ imagePreviewMode: "dialog" });
  const summary = artifact({ kind: "image", title: "ridge.png" });
  serveCatalog(summary);
  const reading = context.mocks.deferred<void>();
  context.mocks.api(artifactCatalogContract.get, async ({ respond }) => {
    await reading.promise;
    return respond(404, {
      error: { code: "NOT_FOUND", message: "Artifact not found" },
    });
  });
  await openCatalog();
  click(await findArtifactAction(summary.title));
  const loading = await screen.findByRole("complementary", {
    name: "Artifact",
  });
  expect(loading).toHaveAttribute("aria-busy", "true");

  reading.resolve();
  const message = await screen.findByText(
    "This artifact is no longer available.",
  );
  const panel = screen.getByRole("complementary", { name: "Artifact" });
  expect(panel).toContainElement(message);
  click(getButtonByName("Close artifact", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
});

test("A catalog pop-out resolves the file in its own window", async () => {
  const summary = artifact({ title: "report.pdf" });
  const { detail } = storedFile(summary, "report.pdf", "application/pdf");
  const redirects = context.mocks.browser.locationReplace();
  context.mocks.api(artifactCatalogContract.get, ({ params, respond }) => {
    expect(params.artifactId).toBe(summary.id);
    return respond(200, detail);
  });
  await startPage({
    context,
    path: "/artifact-window?pnl_type=artifact&pnl_artifactId=" + summary.id,
  });
  await waitFor(() => {
    expect(redirects.calls).toStrictEqual([
      location.origin + "/artifacts/a000000000004000a000000000000e99.pdf",
    ]);
  });
});

test.each([
  ["Download artifact", "Download"],
  ["More artifact actions", "Delete"],
])(
  "A pending preview keeps fullscreen and the open %s menu",
  async (trigger, item) => {
    const summary = artifact({ title: "report.pdf" });
    serveCatalog(summary);
    const { detail } = storedFile(summary, "report.pdf", "application/pdf");
    const release = context.mocks.deferred<void>();
    context.mocks.api(artifactCatalogContract.get, async ({ respond }) => {
      await release.promise;
      return respond(200, detail);
    });
    await openCatalog();
    click(await findArtifactAction(summary.title));
    const loading = await screen.findByRole("complementary", {
      name: "Artifact",
    });
    click(getButtonByName("Enter fullscreen", loading));
    expect(getButtonByName("Exit fullscreen", loading)).toBeVisible();
    click(getButtonByName(trigger, loading));
    const menu = await screen.findByRole("menu");
    expect(menu).toHaveTextContent("Loading artifacts");
    release.resolve();
    await expect(findNamedMenuItem(item)).resolves.toBeEnabled();
    await userEvent.setup({ delay: null }).keyboard("{Escape}");
    const panel = await screen.findByTestId("artifact-sidebar");
    expect(getButtonByName("Exit fullscreen", panel)).toBeVisible();
    click(getButtonByName("Exit fullscreen", panel));
    expect(getButtonByName("Enter fullscreen", panel)).toBeEnabled();
  },
);

test("Reopening a private website after its preview expires requests a fresh address", async () => {
  const title = "Private release";
  const detail = hostedSiteArtifactDetail(
    artifact({ title, kind: "hosted-site" }),
    {
      siteId: "f0000000-0000-4000-a000-000000000002",
      slug: "private-release",
      url: "https://private-release.okou.app/",
    },
  );
  let time = Date.parse("2026-12-27T00:00:00Z");
  mockNow(() => {
    return time;
  }, context.signal);
  serveCatalog(detail);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  let grants = 0;
  context.mocks.api(artifactCatalogContract.preview, ({ params, respond }) => {
    if (params.artifactId !== detail.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Artifact preview not found" },
      });
    }
    grants++;
    return respond(200, {
      url: `https://pv-private-release-v${grants}.okou.app/`,
      expiresAt: new Date(time + 48 * 60 * 60 * 1000).toISOString(),
    });
  });
  await setupPage({
    context,
    path: "/artifacts?tab=hosted-site",
    host: "app.okou.ai",
  });
  click(await findArtifactAction(title));
  await expect(screen.findByTitle(`${title} preview`)).resolves.toHaveAttribute(
    "src",
    "https://pv-private-release-v1.okou.app/",
  );
  const panel = screen.getByTestId("artifact-sidebar");
  click(getButtonByName("Close artifact", panel));
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });

  time += 49 * 60 * 60 * 1000;
  click(await findArtifactAction(title));
  await expect(screen.findByTitle(`${title} preview`)).resolves.toHaveAttribute(
    "src",
    "https://pv-private-release-v2.okou.app/",
  );
});

test("The catalog sidebar refreshes a private website after publication changes", async () => {
  const hostname = "private-release--pr-60327.sites.vm7.io";
  let version = 1;
  const title = "Private release website";
  const detail: ArtifactDetail = {
    ...artifact({ title, kind: "hosted-site" }),
    kind: "hosted-site",
    site: {
      id: "f0000000-0000-4000-a000-000000000002",
      slug: "private-release",
      publicSlug: "private-release",
      url: `https://${hostname}/`,
      deploymentVersion: 1,
      entrypoint: "index.html",
      spaFallback: false,
    },
  };
  serveCatalog(detail);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  context.mocks.api(artifactCatalogContract.preview, ({ params, respond }) => {
    if (params.artifactId !== detail.id) {
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Unknown website" },
      });
    }
    return respond(200, {
      url: `https://pv-private-release-v${version}--pr-60327.sites.vm7.io/`,
      expiresAt: "2099-01-01T00:00:00.000Z",
    });
  });
  await setupPage({
    context,
    path: "/artifacts?tab=hosted-site",
  });
  await waitFor(() => {
    expect(context.mocks.ably.hasSubscription("artifact:changed")).toBeTruthy();
  });
  click(await findArtifactAction(title));
  await expect(screen.findByTitle(`${title} preview`)).resolves.toHaveAttribute(
    "src",
    "https://pv-private-release-v1--pr-60327.sites.vm7.io/",
  );

  version = 2;
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: detail.id });
  });
  await waitFor(() => {
    expect(screen.getByTitle(`${title} preview`)).toHaveAttribute(
      "src",
      "https://pv-private-release-v2--pr-60327.sites.vm7.io/",
    );
  });
  const sidebar = screen.getByTestId("artifact-sidebar");
  click(getButtonByName("Close artifact", sidebar));
  await expect(findArtifactAction(title)).resolves.toBeInTheDocument();
  click(await findArtifactAction(title));
  await expect(screen.findByTitle(`${title} preview`)).resolves.toHaveAttribute(
    "src",
    "https://pv-private-release-v2--pr-60327.sites.vm7.io/",
  );
});

test("Reopening a catalog item reads the file selected by its publication update", async () => {
  const item = artifact({
    id: "c0000000-0000-4000-a000-000000000189",
    title: "Field journal",
  });
  const first = storedFile(item, "field-notes.txt", "text/plain");
  const second = storedFile(
    { ...item, title: "field-notes-approved.txt" },
    "field-notes-approved.txt",
    "text/plain",
    "c0000000-0000-4000-a000-000000000190",
  );
  let current = first;
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(200, artifactSnapshot([current.detail]));
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, current.detail);
  });
  context.mocks.http.get(first.url, () => {
    return HttpResponse.text("Draft observations from the estuary");
  });
  context.mocks.http.get(second.url, () => {
    return HttpResponse.text("Approved observations from the estuary");
  });
  await openCatalog("/artifacts?tab=file");
  await waitFor(() => {
    expect(context.mocks.ably.hasSubscription("artifact:changed")).toBeTruthy();
  });
  click(await findArtifactAction(item.title));
  const panel = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(panel).findByText("Draft observations from the estuary"),
  ).resolves.toBeVisible();
  current = second;
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: item.id });
  });
  const updated = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(updated).findByText("field-notes-approved.txt"),
  ).resolves.toBeVisible();
  await expect(
    within(updated).findByText("Approved observations from the estuary"),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Close artifact", updated));
  await waitFor(() => {
    expect(sidebar()).toBeNull();
  });
  click(await findArtifactAction(second.detail.title));
  const reopened = await screen.findByTestId("artifact-sidebar");
  await expect(
    within(reopened).findByText("Approved observations from the estuary"),
  ).resolves.toBeVisible();
});

test("Sharing follows a changed website URL from a publication notification", async () => {
  const summary = artifact({ title: "Publication audit", kind: "hosted-site" });
  const siteId = "55000000-0000-4000-8000-000000000031";
  let slug = "before-audit";
  const url = () => {
    return `https://${slug}.okou.app/`;
  };
  serveArtifactDirectory(context, [summary]);
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      hostedSiteArtifactDetail(
        {
          ...summary,
          title:
            slug === "after-audit"
              ? "Updated publication audit"
              : summary.title,
        },
        { siteId, slug, url: url() },
      ),
    );
  });
  context.mocks.api(hostContract.siteUrl, ({ respond }) => {
    return respond(200, {
      siteId,
      artifactId: summary.id,
      publicSlug: slug,
      url: url(),
      isActive: true,
    });
  });
  context.mocks.api(artifactCatalogContract.preview, ({ respond }) => {
    return respond(200, { url: url(), expiresAt: null });
  });
  context.mocks.api(artifactAccessContract.getVisibility, ({ respond }) => {
    return respond(200, {
      artifactId: siteId,
      kind: "hosted-site",
      visibility: "public",
      ownerUrl: url(),
      shareUrl: url(),
      shortUrl: null,
      organization: { id: "org_default", name: "Default Org" },
    });
  });
  context.mocks.api(hostContract.siteBanner, ({ respond }) => {
    return respond(200, { siteId, showBanner: true, revision: null });
  });
  await setupPage({ context, path: "/artifacts", host: "app.okou.ai" });
  await waitFor(() => {
    expect(context.mocks.ably.hasSubscription("artifact:changed")).toBeTruthy();
  });
  click(await findArtifactAction(summary.title));
  const panel = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(getButtonByName("Share artifact", panel)).toBeEnabled();
  });
  slug = "after-audit";
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: summary.id });
  });
  await waitFor(() => {
    expect(
      within(screen.getByTestId("artifact-sidebar")).getByText(
        "Updated publication audit",
      ),
    ).toBeInTheDocument();
  });
  const current = screen.getByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(getButtonByName("Share artifact", current)).toBeEnabled();
  });
  click(getButtonByName("Share artifact", current));
  await expect(
    screen.findByRole("dialog", { name: "Share artifact" }),
  ).resolves.toBeInTheDocument();
});

test("A reopened catalog preview resets fullscreen and can enter it again", async () => {
  const summary = artifact({ title: "reopened.pdf" });
  serveCatalog(summary);
  const { detail } = storedFile(summary, summary.title, "application/pdf");
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(200, detail);
  });
  await openCatalog();
  const trigger = await findArtifactAction(summary.title);
  click(trigger);
  const first = await screen.findByTestId("artifact-sidebar");
  click(getButtonByName("Enter fullscreen", first));
  await waitFor(() => {
    expect(getButtonByName("Exit fullscreen")).toBeInTheDocument();
  });

  click(getButtonByName("Close artifact"));
  click(trigger);
  const current = await screen.findByTestId("artifact-sidebar");
  click(getButtonByName("Enter fullscreen", current));
  await waitFor(() => {
    expect(getButtonByName("Exit fullscreen")).toBeInTheDocument();
  });
});

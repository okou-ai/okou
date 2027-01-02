import { mockMessageArtifactDetails } from "./chat-attachment-test-helpers.ts";
import { hostContract } from "@okouai/api-contracts/contracts/host";
import {
  artifactReferencePath,
  artifactReferencesContract,
} from "@okouai/api-contracts/contracts/artifact-references";
import {
  artifactCatalogContract,
  chatArtifactCatalogChangedEvent,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { act, screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifactRun,
  artifactSummary,
  buttonNamed,
  mockArtifactConversation,
  NAVIGATION_ARTIFACT_RUN_ID,
  NAVIGATION_ARTIFACT_THREAD_ID,
  openResourceArtifact,
} from "./chat-navigation-artifact-test-helpers.ts";
import { openResources } from "./chat-resources-test-helpers.ts";

const context = testContext();
const ARTIFACT_ID = "e0000000-0000-4000-a000-000000000950";
const SITE_ID = "e0000000-0000-4000-a000-000000000951";
const FILE_ID = "e0000000-0000-4000-a000-000000000952";
const TITLE = "Release report";
const FILENAME = "release-report.html";
const TOPIC = chatArtifactCatalogChangedEvent(NAVIGATION_ARTIFACT_THREAD_ID);

function previewUrl(version: number) {
  return `https://pv-release-v${version}.okou.app/`;
}

async function setupPublication(
  source:
    "site" | "cover" | "reference" | "snapshot" | "deployment" | "subpage",
  resolveUrl: (version: number) => string | Promise<string> = previewUrl,
  extraContent = "",
) {
  let version = 1;
  const home = "https://release-report.okou.app/";
  const canonicalUrl =
    source === "subpage"
      ? home + "notes?q=1#results"
      : source === "site" || source === "cover"
        ? home
        : source === "deployment"
          ? `https://dpl-${FILE_ID}.okou.app/`
          : artifactReferencePath(FILE_ID, FILENAME);
  const summary = artifactSummary(ARTIFACT_ID, "hosted-site", TITLE);
  const catalog = [summary];
  context.mocks.browser.matchMedia(true);
  mockArtifactConversation(context, {
    catalog,
    getDetail: () => {
      if (source === "reference" || source === "snapshot") {
        return {
          ...summary,
          kind: "file",
          file: {
            id: FILE_ID,
            filename: FILENAME,
            contentType: "text/html",
            size: 128,
            url: canonicalUrl,
            previewImageUrl: null,
          },
        };
      }
      return {
        ...summary,
        kind: "hosted-site",
        site: {
          id: SITE_ID,
          slug: "release-report",
          publicSlug: "release-report",
          url: home,
          deploymentVersion: version,
          entrypoint: "index.html",
          spaFallback: false,
        },
      };
    },
    chatEvents: [
      {
        id: "release-report-message",
        createdAt: "2026-09-01T12:00:00.000Z",
        role: "assistant",
        content: `![${FILENAME}](${canonicalUrl})${extraContent}`,
        runId: NAVIGATION_ARTIFACT_RUN_ID,
        seqId: 1,
      },
      {
        id: "release-report-completed",
        createdAt: "2026-09-01T12:00:01.000Z",
        role: "assistant",
        content: null,
        runId: NAVIGATION_ARTIFACT_RUN_ID,
        runLifecycleEvent: "completed",
        seqId: 2,
      },
    ],
  });
  mockMessageArtifactDetails(context, () => {
    return artifactRun({
      artifactId: ARTIFACT_ID,
      filename: FILENAME,
      fileId: FILE_ID,
      contentType: "text/html",
      url: canonicalUrl,
    }).files;
  });
  context.mocks.api(
    artifactCatalogContract.preview,
    async ({ params, respond }) => {
      if (params.artifactId !== ARTIFACT_ID) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Artifact preview not found" },
        });
      }
      return respond(200, {
        url: await resolveUrl(version),
        ...(source === "cover"
          ? {
              previewImageUrl: `https://cdn.okou.io/artifacts/reports/previews/cover-v${version}.png`,
            }
          : {}),
        expiresAt: "2099-01-01T00:00:00.000Z",
      });
    },
  );
  context.mocks.api(hostContract.sitePreview, async ({ params, respond }) => {
    const resolvedVersion = params.publicSlug.startsWith("dpl-") ? 1 : version;
    return respond(200, {
      url: await resolveUrl(resolvedVersion),
      ...(source === "cover"
        ? {
            previewImageUrl: `https://cdn.okou.io/artifacts/reports/previews/cover-v${resolvedVersion}.png`,
          }
        : {}),
      expiresAt: "2099-01-01T00:00:00.000Z",
    });
  });
  context.mocks.api(artifactReferencesContract.resolve, async ({ respond }) => {
    const url = await resolveUrl(source === "snapshot" ? 1 : version);
    return respond(200, {
      url,
      downloadUrl: new URL("?download=1", url).href,
      expiresAt: "2099-01-01T00:00:00.000Z",
      filename: FILENAME,
      contentType: "text/html",
      target: { kind: "file", id: FILE_ID },
      ...(source === "snapshot"
        ? { sharedThreadSnapshot: true as const }
        : { artifactId: ARTIFACT_ID }),
    });
  });
  await setupPage({
    context,
    path: `/chats/${NAVIGATION_ARTIFACT_THREAD_ID}`,
    host: "app.okou.ai",
  });
  await waitFor(() => {
    expect(context.mocks.ably.hasSubscription(TOPIC)).toBeTruthy();
  });
  return {
    catalog,
    publish: async (
      nextVersion: number,
      delivery: "publication" | "artifact" = "publication",
    ) => {
      version = nextVersion;
      await act(() => {
        context.mocks.ably.trigger("artifact:changed", {
          artifactId: ARTIFACT_ID,
        });
        if (delivery === "publication") {
          context.mocks.ably.trigger(TOPIC, null);
        }
      });
    },
  };
}

async function openPreview(entry: "message" | "catalog") {
  if (entry === "catalog") {
    await openResourceArtifact(TITLE);
  } else {
    click(await screen.findByLabelText(`Open html preview for ${FILENAME}`));
  }
  return await screen.findByTestId("artifact-sidebar");
}

async function expectVersion(expected: number) {
  await waitFor(() => {
    expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
      "src",
      previewUrl(expected),
    );
  });
}

async function closePreview() {
  const sidebar = screen.getByTestId("artifact-sidebar");
  click(buttonNamed("Close artifact", sidebar));
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-sidebar")).not.toBeInTheDocument();
  });
}

test("Publishing another file keeps the open message website on its current preview URL", async () => {
  let grant = 0;
  const { catalog } = await setupPublication(
    "site",
    () => {
      return previewUrl(++grant);
    },
    "\n\n[Unopened report](https://unopened-report.okou.app/)",
  );
  await openPreview("message");
  const frame = await screen.findByTestId("artifact-sidebar-body-html");
  const url = frame.getAttribute("src");
  const params = new URL(location.href).searchParams;
  expect(params.get("pnl_type")).toBe("artifact");
  expect(params.get("pnl_artifactId")).toBe(ARTIFACT_ID);
  expect(params.has("pnl_attachmentId")).toBeFalsy();
  expect(params.toString()).not.toContain("release-report");
  const resources = await openResources();
  await within(resources).findByText(TITLE);
  const other = artifactSummary(crypto.randomUUID(), "file", "Appendix.pdf");
  catalog.push(other);
  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId: other.id });
    context.mocks.ably.trigger(TOPIC, null);
  });
  await within(resources).findByText(other.title);
  expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
    "src",
    url,
  );
});

test("The website card follows its own publication without a catalog notification", async () => {
  const publication = await setupPublication("site");
  const card = await screen.findByTestId("attachment-preview-html");
  await waitFor(() => {
    expect(card.querySelector("iframe")).toHaveAttribute("src", previewUrl(1));
  });
  await publication.publish(2, "artifact");
  await waitFor(() => {
    expect(card.querySelector("iframe")).toHaveAttribute("src", previewUrl(2));
  });
});

test("A republished website replaces the card screenshot even when its preview grant supplies the cover", async () => {
  const publication = await setupPublication("cover");
  const card = await screen.findByTestId("attachment-preview-html");
  await waitFor(() => {
    expect(card.querySelector("img")?.src).toContain("cover-v1.png");
  });
  await publication.publish(2, "artifact");
  await waitFor(() => {
    expect(card.querySelector("img")?.src).toContain("cover-v2.png");
  });
});

test.each([
  { entry: "message", source: "site", delivery: "publication" },
  { entry: "catalog", source: "site", delivery: "publication" },
  { entry: "message", source: "reference", delivery: "publication" },
  { entry: "message", source: "reference", delivery: "artifact" },
  { entry: "catalog", source: "site", delivery: "artifact" },
] as const)(
  "The $entry sidebar follows $source updates from $delivery notifications while open and after reopening",
  async ({ entry, source, delivery }) => {
    const publication = await setupPublication(source);
    await openPreview(entry);
    await expectVersion(1);
    await closePreview();
    await openPreview(entry);
    await expectVersion(1);

    await publication.publish(2, delivery);
    await expectVersion(2);
    await closePreview();
    await openPreview(entry);
    await expectVersion(2);

    await closePreview();
    await publication.publish(3, delivery);
    await openPreview(entry);
    await waitFor(() => {
      expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
        "src",
        previewUrl(3),
      );
    });
  },
);

test("A shared file snapshot keeps its original version after publication", async () => {
  const publication = await setupPublication("snapshot");
  await openPreview("message");
  expect(new URLSearchParams(location.search).get("pnl_attachmentId")).toMatch(
    /^ref:/,
  );
  await expectVersion(1);
  await publication.publish(2);
  await closePreview();
  await openPreview("message");
  await expectVersion(1);
});

test.each(["deployment", "subpage"] as const)(
  "A %s link opens the latest website home by artifact ID",
  async (source) => {
    const publication = await setupPublication(source);
    await openPreview("message");
    await expectVersion(1);
    const params = new URLSearchParams(location.search);
    expect(params.get("pnl_artifactId")).toBe(ARTIFACT_ID);
    expect(params.has("pnl_attachmentId")).toBeFalsy();
    expect(location.search).not.toMatch(/dpl-|notes|results|okou\.app/);
    await publication.publish(2);
    await expectVersion(2);
    await closePreview();
    await openPreview("message");
    await expectVersion(2);
  },
);

test("A publication arriving while the initial card preview is in flight still replaces its cover", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<string>();
  const publication = await setupPublication("cover", async (version) => {
    if (version !== 1) {
      return previewUrl(version);
    }
    started.resolve();
    return await release.promise;
  });
  const card = await screen.findByTestId("attachment-preview-html");
  try {
    await started.promise;
    await publication.publish(2, "artifact");
  } finally {
    release.resolve(previewUrl(1));
  }
  await waitFor(() => {
    expect(card.querySelector("img")?.src).toContain("cover-v2.png");
  });
});

test("A late v1 preview response preserves the published v2 sidebar", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<string>();
  const returned = context.mocks.deferred<void>();
  const publication = await setupPublication("site", async (version) => {
    if (version !== 1) {
      return previewUrl(version);
    }
    started.resolve();
    const url = await release.promise;
    returned.resolve();
    return url;
  });
  await openPreview("message");
  await started.promise;
  await publication.publish(2);
  await expectVersion(2);
  await act(async () => {
    release.resolve(previewUrl(1));
    await returned.promise;
  });
  await closePreview();
  await openPreview("message");
  await waitFor(() => {
    expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
      "src",
      previewUrl(2),
    );
  });
});

test("Refreshing an open website keeps its preview iframe mounted while the updated URL loads", async () => {
  const started = context.mocks.deferred<void>();
  const release = context.mocks.deferred<string>();
  const publication = await setupPublication("site", async (version) => {
    if (version !== 2) {
      return previewUrl(version);
    }
    started.resolve();
    return await release.promise;
  });
  await openPreview("catalog");
  await expectVersion(1);
  const frame = screen.getByTestId("artifact-sidebar-body-html");

  await publication.publish(2, "artifact");
  await started.promise;

  expect(screen.getByTestId("artifact-sidebar-body-html")).toBe(frame);
  expect(frame).toHaveAttribute("src", previewUrl(1));

  release.resolve(previewUrl(2));
  await expectVersion(2);
});

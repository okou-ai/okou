import { serveArtifactDirectory } from "../../../mocks/artifact-snapshot.ts";
import { artifactReferencePath } from "@okouai/api-contracts/validators/artifact-references";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { screen, waitFor, within } from "@testing-library/react";
import { beforeEach, expect, test } from "vitest";
import {
  click,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  acrossPages,
  findArtifactAction,
  getButtonByName,
  mockArtifactCatalogViewport,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);
const ids = Object.freeze([
  "a0000000-0000-4000-a000-000000000101",
  "a0000000-0000-4000-a000-000000000102",
  "a0000000-0000-4000-a000-000000000103",
]);
function createEntries() {
  return ids.map((id, index) => {
    return artifact({
      id,
      createdAt: new Date(Date.UTC(2026, 3, 3 - index)).toISOString(),
      title: `cover-${index}.png`,
      thumbnail: { url: artifactReferencePath(id, "cover.png") },
    });
  });
}

test("renders titles before batched covers and displays appended-page covers", async () => {
  const entries = createEntries();
  const ready = createDeferredPromise<void>(context.signal);
  const batches: string[][] = [];
  serveArtifactDirectory(context, [
    entries[0]!,
    ...acrossPages(entries[1]!, entries[2]!, 58),
  ]);
  context.mocks.api(
    artifactLibraryPreviewsContract.resolve,
    async ({ body, respond }) => {
      batches.push(body.artifactIds);
      await ready.promise;
      return respond(200, {
        previews: body.artifactIds.map((artifactId) => {
          return {
            artifactId,
            url: `https://covers.example.test/${artifactId}.png`,
            expiresAt: "2099-01-01T00:00:00Z",
            contentType: "image/png",
          };
        }),
      });
    },
  );
  await setupPage({
    context,
    path: "/artifacts",
  });
  try {
    await expect(
      findArtifactAction("cover-0.png"),
    ).resolves.toBeInTheDocument();
    await expect(
      findArtifactAction("cover-1.png"),
    ).resolves.toBeInTheDocument();
  } finally {
    ready.resolve();
  }
  await waitFor(() => {
    const card = screen.getByRole("article", { name: "cover-0.png" });
    expect(
      within(card).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute("src", `https://covers.example.test/${ids[0]}.png`);
  });
  expect(batches).toContainEqual(ids.slice(0, 2));
  click(getButtonByName("Load more"));
  await expect(findArtifactAction("cover-2.png")).resolves.toBeInTheDocument();
  await waitFor(() => {
    const card = screen.getByRole("article", { name: "cover-2.png" });
    expect(
      within(card).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute("src", `https://covers.example.test/${ids[2]}.png`);
  });
  expect(batches).toStrictEqual([ids.slice(0, 2), ids.slice(2)]);
});

test("ignores an inactive cover batch without resolving its covers individually", async () => {
  const entries = createEntries();
  const pending = createDeferredPromise<void>(context.signal);
  const started = createDeferredPromise<void>(context.signal);
  const replied = context.mocks.deferred<void>();
  const individuallyResolved: string[] = [];
  context.mocks.api(
    artifactReferencesContract.resolve,
    ({ params, respond }) => {
      individuallyResolved.push(params.reference);
      return respond(404, {
        error: { code: "NOT_FOUND", message: "Cover unavailable" },
      });
    },
  );
  serveArtifactDirectory(context, [
    entries[0]!,
    { ...entries[1]!, category: "image" },
  ]);
  context.mocks.api(
    artifactLibraryPreviewsContract.resolve,
    async ({ body, respond }) => {
      if (body.artifactIds.includes(ids[0])) {
        started.resolve();
        await pending.promise;
        replied.resolve();
      }
      return respond(200, {
        previews: body.artifactIds.map((artifactId) => {
          return {
            artifactId,
            url: `https://covers.example.test/${artifactId}.png`,
            contentType: "image/png",
            expiresAt: "2099-01-01T00:00:00Z",
          };
        }),
      });
    },
  );
  await setupPage({
    context,
    path: "/artifacts",
  });
  try {
    await expect(
      findArtifactAction("cover-0.png"),
    ).resolves.toBeInTheDocument();
    await started.promise;
    const images = queryAllByRoleFast("tab").find((tab) => {
      return tab.textContent?.trim() === "Images";
    });
    if (!images) {
      throw new Error("Expected the Images category tab");
    }
    click(images);
    await waitFor(() => {
      expect(screen.queryByText("cover-0.png")).toBeNull();
    });
    await expect(
      findArtifactAction("cover-1.png"),
    ).resolves.toBeInTheDocument();
    const current = screen.getByRole("article", { name: "cover-1.png" });
    await waitFor(() => {
      expect(
        within(current).getByTestId("artifact-catalog-thumbnail"),
      ).toHaveAttribute("src", `https://covers.example.test/${ids[1]}.png`);
    });
    pending.resolve();
    await replied.promise;
    expect(
      within(current).getByTestId("artifact-catalog-thumbnail"),
    ).toHaveAttribute("src", `https://covers.example.test/${ids[1]}.png`);
    expect(individuallyResolved).toStrictEqual([]);
  } finally {
    if (!pending.settled()) {
      pending.resolve();
    }
  }
});

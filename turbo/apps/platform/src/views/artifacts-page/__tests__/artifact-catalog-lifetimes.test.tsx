import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { screen, waitFor, within } from "@testing-library/react";
import { beforeEach, expect, test } from "vitest";

import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { waitForAnimationFrame } from "../../../signals/utils.ts";
import { imageArtifactDetail } from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";
import { getAction } from "../../okou-page/__tests__/connector-integrations-test-helpers.ts";
import {
  artifact,
  findArtifactAction,
  getButtonByName,
  getCatalogMain,
  getCatalogViewport,
  mockArtifactCatalogViewport,
  setupArtifactCatalogPage,
} from "./artifact-catalog-test-helpers.ts";

const context = testContext();
beforeEach(mockArtifactCatalogViewport);

function category(name: string) {
  return getAction("tab", name, screen.getByRole("tablist", { name: "Type" }));
}

/** Let the server finish a read even when its caller has already left. */
function delayedRead() {
  const started = context.mocks.deferred<AbortSignal>();
  const release = context.mocks.deferred<void>();
  const replied = context.mocks.deferred<void>();
  return {
    started: started.promise,
    async hold(request: Request) {
      started.resolve(request.signal);
      await release.promise;
      replied.resolve();
    },
    async finish() {
      release.resolve();
      await replied.promise;
    },
  };
}

test.each([
  "category switches",
  "sort reversals",
  "realtime refreshes",
] as const)(
  "The Library keeps the latest first page and cursor after rapid %s",
  async (change) => {
    const original = delayedRead();
    const replacement = delayedRead();
    let pending: typeof original | undefined = original;
    const latest = artifact({ title: "Latest launch plan.txt" });
    const earlier = artifact({
      id: crypto.randomUUID(),
      title: "Earlier launch notes.txt",
    });

    context.mocks.api(
      artifactCatalogContract.list,
      async ({ request, query, respond }) => {
        const switching = pending === replacement;
        const images = switching && change === "category switches";
        expect(query).toStrictEqual({
          limit: 60,
          category: images ? "image" : "document",
          direction: switching && change === "sort reversals" ? "asc" : "desc",
          keyword: "launch",
          ...(query.cursor ? { cursor: "earlier" } : {}),
        });
        if (pending) {
          await pending.hold(request);
          return respond(200, {
            artifacts: [
              images
                ? artifact({
                    id: crypto.randomUUID(),
                    kind: "image",
                    title: "Old launch sketch.png",
                  })
                : artifact({ title: "Outdated launch plan.txt" }),
            ],
            nextCursor: "outdated",
          });
        }
        if (query.cursor) {
          return respond(200, { artifacts: [earlier], nextCursor: null });
        }
        return respond(200, { artifacts: [latest], nextCursor: "earlier" });
      },
    );

    await setupArtifactCatalogPage(context, {
      path: "/artifacts?category=document&direction=desc&q=launch",
    });
    await screen.findByRole("status", { name: "Loading artifacts" });
    await waitFor(() => {
      expect(
        context.mocks.ably.hasSubscription("artifact:changed"),
      ).toBeTruthy();
    });

    const changeQuery = (step: "first" | "second") => {
      if (change === "category switches") {
        click(category(step === "second" ? "Documents & PDF" : "Images"));
      } else if (change === "sort reversals") {
        click(
          getButtonByName(
            step === "second"
              ? "Created Sort descending"
              : "Created Sort ascending",
            getCatalogMain(),
          ),
        );
      } else {
        context.mocks.ably.trigger("artifact:changed", {
          artifactId: latest.id,
        });
      }
    };

    const first = await original.started;
    pending = replacement;
    changeQuery("first");
    const second = await replacement.started;
    expect(first.aborted).toBeTruthy();
    pending = undefined;
    changeQuery("second");
    await findArtifactAction(latest.title);
    expect(second.aborted).toBeTruthy();

    // Both obsolete responses arrive late, with the oldest arriving last.
    await replacement.finish();
    await original.finish();
    click(getButtonByName("Load more", getCatalogViewport()));
    await findArtifactAction(earlier.title);
    expect(screen.getByText(latest.title)).toBeInTheDocument();
    expect(
      screen.queryByText("Outdated launch plan.txt"),
    ).not.toBeInTheDocument();
    expect(category("Documents & PDF")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(new URLSearchParams(location.search).get("direction")).toBe("desc");
  },
);

test("Switching pages cancels the prefetch and the pending Favorites read before reopening", async () => {
  const preloading = delayedRead();
  const reading = delayedRead();
  let pending = preloading;
  const plan = artifact({ title: "Work plan.txt" });
  const saved = artifact({
    id: crypto.randomUUID(),
    title: "Updated favorite.txt",
  });
  const old = { ...saved, title: "Superseded favorite.txt" };
  let current = old;

  context.mocks.api(artifactCatalogContract.list, ({ respond }) => {
    return respond(200, { artifacts: [plan], nextCursor: null });
  });
  context.mocks.api(
    artifactFavoritesContract.list,
    async ({ request, respond }) => {
      const item = current;
      if (item === old) {
        await pending.hold(request);
      }
      return respond(200, {
        favorites: [
          { artifactId: item.id, createdAt: item.createdAt, artifact: item },
        ],
        nextCursor: null,
      });
    },
  );

  await setupArtifactCatalogPage(context);
  await findArtifactAction(plan.title);
  const prefetch = await preloading.started;
  pending = reading;
  const toggle = () => {
    click(getButtonByName("Favorites", getCatalogMain()));
  };
  toggle();
  await screen.findByRole("status", { name: "Loading artifacts" });
  const foreground = await reading.started;
  expect(prefetch.aborted).toBeTruthy();
  expect(foreground.aborted).toBeFalsy();
  current = saved;
  toggle();
  await findArtifactAction(plan.title);
  expect(foreground.aborted).toBeTruthy();

  toggle();
  await findArtifactAction(saved.title);
  await reading.finish();
  await preloading.finish();
  toggle();
  await findArtifactAction(plan.title);
  toggle();
  await expect(findArtifactAction(saved.title)).resolves.toBeEnabled();
  expect(screen.queryByText(old.title)).not.toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("collection")).toBe(
    "favorites",
  );
});

async function openPreview() {
  const image = artifact({ kind: "image", title: "Ridge.png" });
  const note = artifact({ id: crypto.randomUUID(), title: "Trail notes.txt" });
  context.mocks.api(artifactCatalogContract.list, ({ query, respond }) => {
    return respond(200, {
      artifacts: [query.category === "document" ? note : image],
      nextCursor: null,
    });
  });
  context.mocks.api(artifactCatalogContract.get, ({ respond }) => {
    return respond(
      200,
      imageArtifactDetail(image, {
        fileId: image.id,
        filename: image.title,
        url: "https://media.example.test/ridge.png",
      }),
    );
  });

  await setupArtifactCatalogPage(context);
  const trigger = await findArtifactAction(image.title);
  click(trigger);
  const preview = await screen.findByTestId("artifact-sidebar");
  await within(preview).findByAltText(image.title);
  return { trigger, preview, image, note };
}

test("An immediate reopen keeps the previous preview's close from stealing focus", async () => {
  const { trigger, preview, image } = await openPreview();
  const search = screen.getByRole("searchbox", { name: "Search artifacts" });
  click(getButtonByName("Close artifact", preview));
  click(trigger);
  search.focus();

  // The pending focus restoration runs on the next paint.
  await waitForAnimationFrame(context.signal);
  const reopened = await screen.findByTestId("artifact-sidebar");
  await within(reopened).findByAltText(image.title);
  expect(search).toHaveFocus();
});

test("Closing a preview focuses the results if its card disappeared after a category change", async () => {
  const { trigger, preview, note } = await openPreview();
  click(category("Documents & PDF"));
  await findArtifactAction(note.title);
  expect(trigger).not.toBeInTheDocument();

  click(getButtonByName("Close artifact", preview));
  await waitFor(() => {
    expect(getCatalogViewport()).toHaveFocus();
  });
  expect(preview).not.toBeInTheDocument();
  expect(new URLSearchParams(location.search).get("category")).toBe("document");
});

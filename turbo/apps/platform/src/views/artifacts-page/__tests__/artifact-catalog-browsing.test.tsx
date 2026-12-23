import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifact,
  getButtonByName,
  setupArtifactCatalogPage,
} from "./artifact-catalog-test-helpers.ts";
import { click } from "../../../__tests__/page-helper.ts";
import { imageArtifactDetail } from "../../okou-page/__tests__/chat-navigation-artifact-test-helpers.ts";

const context = testContext();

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

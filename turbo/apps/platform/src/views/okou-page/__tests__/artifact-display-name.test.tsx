import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactSyncContract } from "@okouai/api-contracts/contracts/artifact-sync";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactSnapshot } from "../../../mocks/artifact-snapshot.ts";
import { expect, test } from "vitest";
import { screen, within, waitFor } from "@testing-library/react";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  click,
  fill,
  setupPage,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import {
  artifactFile,
  findNamedLink,
  findNamedButton,
  findNamedMenuItem,
  getNamedButton,
  mockMessageArtifactDetails,
} from "./chat-attachment-test-helpers.ts";
import {
  mockArtifactConversation,
  imageArtifactDetail,
  artifactSummary,
  NAVIGATION_ARTIFACT_THREAD_ID,
  NAVIGATION_ARTIFACT_RUN_ID,
} from "./chat-navigation-artifact-test-helpers.ts";
const context = testContext();

async function expectOpenTab(title: string) {
  await waitFor(() => {
    const active = queryAllByRoleFast("tab").find((tab) => {
      return (
        tab.getAttribute("aria-selected") === "true" &&
        tab.getAttribute("aria-label") === title
      );
    });
    expect(active).toBeInTheDocument();
  });
}

test("opening a generated image uses the catalog title in the workspace tab and preview", async () => {
  const url = "/artifacts/b3c8p9t7xu.png";
  const filename = "exec-3e3ca9a2-63a4-4b00-a102-faefebee0043.png";
  const title = "Connector permissions diagram";
  const artifactId = "edbb2135-582d-4ec1-900e-228134211234";
  const file = artifactFile(filename, {
    url,
    title,
    artifactId,
    contentType: "image/png",
  });
  const summary = {
    ...artifactSummary(artifactId, "image", title),
    sourceUrl: url,
    category: "image" as const,
  };
  let current = title;
  mockArtifactConversation(context, {
    catalog: [summary],
    getDetail: () => {
      return imageArtifactDetail(
        { ...summary, title: current },
        { fileId: file.id, filename, url },
      );
    },
    chatEvents: [
      {
        role: "assistant",
        runId: NAVIGATION_ARTIFACT_RUN_ID,
        runEventId: "diagram",
        sequenceNumber: 1,
        content:
          "Here is the finished diagram. [Open diagram](" +
          url +
          ")\n\n![](" +
          url +
          ")",
        createdAt: "2026-09-01T12:01:00Z",
      },
      {
        role: "assistant",
        runId: NAVIGATION_ARTIFACT_RUN_ID,
        runLifecycleEvent: "completed",
        content: null,
        runEventId: "done",
        sequenceNumber: 2,
        createdAt: "2026-09-01T12:01:02Z",
      },
    ],
  });
  mockMessageArtifactDetails(context, () => {
    return [file];
  });
  context.mocks.api(artifactFavoritesContract.resolve, ({ respond }) => {
    return respond(200, { artifactId, favorited: false });
  });
  context.mocks.api(
    artifactAccessContract.rename,
    ({ respond, params, body }) => {
      expect(params.artifactId).toBe(artifactId);
      current = body.title;
      return respond(200, { title: current });
    },
  );
  context.mocks.api(artifactSyncContract.read, ({ respond }) => {
    return respond(200, {
      ...artifactSnapshot(
        [{ ...summary, title: current }],
        NAVIGATION_ARTIFACT_THREAD_ID,
      ),
      throughSeq: current === title ? 1 : 2,
    });
  });
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    const src = "https://media.example.test/diagram.png";
    return respond(200, {
      url: src,
      downloadUrl: src,
      downloadAllowed: true,
      expiresAt: "2099-01-01T00:00:00Z",
      filename,
      contentType: file.contentType,
      target: { kind: "file", id: file.id },
    });
  });
  await setupPage({
    context,
    path:
      "/chats/" +
      NAVIGATION_ARTIFACT_THREAD_ID +
      "?pnl_type=artifacts&pnl_threadId=" +
      NAVIGATION_ARTIFACT_THREAD_ID,
    featureSwitches: {
      [FeatureSwitchKey.WorkspaceMode]: true,
      [FeatureSwitchKey.ArtifactRename]: true,
    },
  });
  const preview = await findNamedLink("Open diagram");
  click(preview);
  const panel = await screen.findByTestId("artifact-sidebar");
  await expect(within(panel).findByText(title)).resolves.toBeInTheDocument();
  await expectOpenTab(title);
  click(await findNamedButton("More artifact actions", panel));
  click(await findNamedMenuItem("Rename"));
  const dialog = await screen.findByRole("dialog", { name: "Rename" });
  const name = within(dialog).getByRole("textbox");
  expect(name).toHaveValue(title);
  const renamed = "Connection requests";
  await fill(name, renamed);
  click(getNamedButton("Save", dialog));
  await expectOpenTab(renamed);
  await expect(within(panel).findByText(renamed)).resolves.toBeInTheDocument();
  expect(preview).toHaveTextContent("Open diagram");
});

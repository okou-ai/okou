import type { OrderedExcalidrawElement } from "@excalidraw/excalidraw/element/types";
import type {
  AppState,
  ExcalidrawImperativeAPI,
  ExcalidrawInitialDataState,
  ExcalidrawProps,
} from "@excalidraw/excalidraw/types";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import type { MockChatEventInput } from "./chat-event-test-helpers.ts";
import { mockChatGeometry } from "./chat-conversation-locator-test-helpers.ts";

const externalEditor = vi.hoisted(() => {
  return {
    exportToBlob: vi.fn<typeof import("@excalidraw/excalidraw").exportToBlob>(),
  };
});

// Excalidraw requires browser canvas/font APIs. Keep the real local adapter,
// lazy loading, scene ownership, export command and upload pipeline under test.
vi.mock("@excalidraw/excalidraw", async () => {
  const { useEffect, useMemo, useState } =
    await vi.importActual<typeof import("react")>("react");

  function initialScene(
    initialData: ExcalidrawProps["initialData"],
  ): ExcalidrawInitialDataState {
    if (initialData === null || initialData === undefined) {
      return {};
    }
    if (typeof initialData === "function" || "then" in initialData) {
      throw new Error("The embedded editor fixture expects a resolved scene");
    }
    return initialData;
  }

  function appStateFor(
    initial: ExcalidrawInitialDataState["appState"],
  ): AppState {
    return {
      contextMenu: null,
      showWelcomeScreen: false,
      isLoading: false,
      errorMessage: null,
      activeEmbeddable: null,
      newElement: null,
      resizingElement: null,
      multiElement: null,
      selectionElement: null,
      isBindingEnabled: true,
      startBoundElement: null,
      suggestedBindings: [],
      frameToHighlight: null,
      frameRendering: { enabled: true, name: true, outline: true, clip: true },
      editingFrame: null,
      elementsToHighlight: null,
      editingTextElement: null,
      editingLinearElement: null,
      activeTool: {
        type: "selection",
        customType: null,
        lastActiveTool: null,
        locked: false,
      },
      penMode: false,
      penDetected: false,
      exportBackground: true,
      exportEmbedScene: false,
      exportWithDarkMode: false,
      exportScale: 1,
      currentItemStrokeColor: "#1e1e1e",
      currentItemBackgroundColor: "transparent",
      currentItemFillStyle: "hachure",
      currentItemStrokeWidth: 1,
      currentItemStrokeStyle: "solid",
      currentItemRoughness: 1,
      currentItemOpacity: 100,
      currentItemFontFamily: 1,
      currentItemFontSize: 20,
      currentItemTextAlign: "left",
      currentItemStartArrowhead: null,
      currentItemEndArrowhead: "arrow",
      currentHoveredFontFamily: null,
      currentItemRoundness: "round",
      currentItemArrowType: "sharp",
      viewBackgroundColor: "#ffffff",
      scrollX: 0,
      scrollY: 0,
      cursorButton: "up",
      scrolledOutside: false,
      name: null,
      isResizing: false,
      isRotating: false,
      zoom: { value: 1 as AppState["zoom"]["value"] },
      openMenu: null,
      openPopup: null,
      openSidebar: null,
      openDialog: null,
      defaultSidebarDockedPreference: false,
      lastPointerDownWith: "mouse",
      selectedElementIds: {},
      hoveredElementIds: {},
      previousSelectedElementIds: {},
      selectedElementsAreBeingDragged: false,
      shouldCacheIgnoreZoom: false,
      toast: null,
      zenModeEnabled: false,
      theme: "light",
      gridSize: 20,
      gridStep: 5,
      gridModeEnabled: false,
      viewModeEnabled: false,
      selectedGroupIds: {},
      editingGroupId: null,
      width: 900,
      height: 700,
      offsetTop: 0,
      offsetLeft: 0,
      fileHandle: null,
      collaborators: new Map(),
      stats: { open: false, panels: 0 },
      currentChartType: "bar",
      pasteDialog: { shown: false, data: null },
      pendingImageElementId: null,
      showHyperlinkPopup: false,
      selectedLinearElement: null,
      snapLines: [],
      originSnapOffset: null,
      objectsSnapModeEnabled: false,
      userToFollow: null,
      followedBy: new Set(),
      isCropping: false,
      croppingElementId: null,
      searchMatches: [],
      ...initial,
    };
  }

  function rectangle(sequence: number): OrderedExcalidrawElement {
    return {
      id: `whiteboard-rectangle-${String(sequence)}`,
      type: "rectangle",
      x: 40,
      y: 60,
      width: 320,
      height: 180,
      angle: 0 as OrderedExcalidrawElement["angle"],
      strokeColor: "#1e1e1e",
      backgroundColor: "transparent",
      fillStyle: "hachure",
      strokeWidth: 1,
      strokeStyle: "solid",
      roundness: null,
      roughness: 1,
      opacity: 100,
      seed: 1,
      version: 1,
      versionNonce: sequence,
      index: `a${String(sequence)}` as OrderedExcalidrawElement["index"],
      isDeleted: false,
      groupIds: [],
      frameId: null,
      boundElements: null,
      updated: 1_796_083_200_000,
      link: null,
      locked: false,
    };
  }

  function orderedElements(scene: ExcalidrawInitialDataState) {
    return (scene.elements ?? []).filter(
      (element): element is OrderedExcalidrawElement => {
        return element.index !== null;
      },
    );
  }

  function Excalidraw({
    initialData,
    onChange,
    excalidrawAPI,
  }: ExcalidrawProps) {
    const [scene, setScene] = useState(() => {
      return initialScene(initialData);
    });
    const api = useMemo<ExcalidrawImperativeAPI>(() => {
      const noOp = () => {
        return undefined;
      };
      const unsubscribe = () => {
        return noOp;
      };
      return {
        id: "embedded-whiteboard-fixture",
        getSceneElements: () => {
          return orderedElements(scene).filter((element) => {
            return !element.isDeleted;
          });
        },
        getSceneElementsIncludingDeleted: () => {
          return orderedElements(scene);
        },
        getAppState: () => {
          return appStateFor(scene.appState);
        },
        getFiles: () => {
          return scene.files ?? {};
        },
        getName: () => {
          return "Whiteboard";
        },
        updateScene: noOp,
        updateLibrary: () => {
          return Promise.resolve([]);
        },
        resetScene: noOp,
        history: { clear: noOp },
        scrollToContent: noOp,
        registerAction: noOp,
        refresh: noOp,
        setToast: noOp,
        addFiles: noOp,
        setActiveTool: noOp,
        setCursor: noOp,
        resetCursor: noOp,
        toggleSidebar: () => {
          return false;
        },
        updateFrameRendering: noOp,
        onChange: unsubscribe,
        onPointerDown: unsubscribe,
        onPointerUp: unsubscribe,
        onScrollChange: unsubscribe,
        onUserFollow: unsubscribe,
      };
    }, [scene]);
    useEffect(() => {
      excalidrawAPI?.(api);
    }, [api, excalidrawAPI]);
    // The real editor notifies on mount and prop updates, not only on drawing.
    // This exposes initialData/autosave feedback loops at the page boundary.
    useEffect(() => {
      onChange?.(
        api.getSceneElementsIncludingDeleted(),
        api.getAppState(),
        api.getFiles(),
      );
    }, [api, onChange]);
    const elements = scene.elements ?? [];
    const hasDrawing = elements.some((element) => {
      return !element.isDeleted;
    });
    return (
      <div>
        <output aria-label="Canvas contents">
          {hasDrawing ? "Rectangle drawing" : "Empty canvas"}
        </output>
        <output aria-label="Shape count">
          {
            elements.filter((element) => {
              return !element.isDeleted;
            }).length
          }
        </output>
        <button
          type="button"
          onClick={() => {
            const nextElements = [
              ...orderedElements(scene),
              rectangle(elements.length + 1),
            ];
            const appState = appStateFor(scene.appState);
            const files = scene.files ?? {};
            setScene({ elements: nextElements, appState, files });
            onChange?.(nextElements, appState, files);
          }}
        >
          Draw rectangle
        </button>
      </div>
    );
  }

  return { Excalidraw, exportToBlob: externalEditor.exportToBlob };
});

const context = testContext();
const THREAD_ID = "b0000000-0000-4000-a000-000000000db0";
const RUN_ID = "d0000000-0000-4000-a000-000000000db0";
const FILE_ID = "e0000000-0000-4000-a000-000000000db0";
const FILENAME = "Whiteboard.png";
const SUCCESS_MESSAGE = "Image added to message";
const FAILURE_MESSAGE = "Could not add the whiteboard image. Please try again.";
const locations = [
  { page: "a new chat", path: "/" },
  { page: "an existing thread", path: `/chats/${THREAD_ID}` },
] as const;

function installWhiteboardFixture(chatEvents?: MockChatEventInput[]) {
  const png = new Blob(
    [
      Uint8Array.from(
        atob(
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lN8AAAAASUVORK5CYII=",
        ),
        (character) => {
          return character.charCodeAt(0);
        },
      ),
    ],
    { type: "image/png" },
  );
  externalEditor.exportToBlob.mockReset().mockResolvedValue(png);
  context.mocks.browser.blobDownload();
  context.mocks.upload.success({
    id: FILE_ID,
    filename: FILENAME,
    contentType: "image/png",
    size: png.size,
    url: "https://cdn.okou.io/artifacts/owner/whiteboard/Whiteboard.png",
  });
  mockChatLifecycle(context, {
    threadId: THREAD_ID,
    threadTitle: "Whiteboard review",
    chatEvents: chatEvents ?? [
      {
        role: "assistant",
        content: "We can sketch the launch flow here.",
        createdAt: "2026-11-30T08:00:00.000Z",
        runId: RUN_ID,
        runEventId: "whiteboard-history",
        sequenceNumber: 1,
      },
    ],
  });
  return png;
}

async function openWhiteboard(): Promise<HTMLElement> {
  click(await findFastControl("button", "Add"));
  const menu = await screen.findByRole("menu", { name: "Add" });
  const entry = await findFastControl("menuitem", "Whiteboard", menu);
  expect(
    queryAllByRoleFast("menuitem", menu)
      .slice(0, 2)
      .map((item) => {
        return item.textContent?.trim();
      }),
  ).toStrictEqual(["Attach", "Whiteboard"]);
  click(entry);
  const panel = await screen.findByRole("complementary", {
    name: "Whiteboard",
  });
  await findFastControl("button", "Draw rectangle", panel);
  return panel;
}

async function draw(panel: HTMLElement): Promise<void> {
  click(await findFastControl("button", "Draw rectangle", panel));
  await expect(
    within(panel).findByText("Rectangle drawing"),
  ).resolves.toBeInTheDocument();
}

async function closeWhiteboard(panel: HTMLElement): Promise<void> {
  click(
    await findFastControl(
      "button",
      /^Close(?: and clear)? whiteboard$/u,
      panel,
    ),
  );
  await waitFor(() => {
    expect(panel).not.toBeInTheDocument();
  });
}

test("Whiteboard stays out of the Add menu when its experiment is disabled", async () => {
  installWhiteboardFixture();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: false },
  });
  await screen.findByLabelText("Message");
  click(await findFastControl("button", "Add"));
  const menu = await screen.findByRole("menu", { name: "Add" });
  await findFastControl("menuitem", "Attach", menu);
  expect(queryFastControl("menuitem", "Whiteboard", menu)).toBeNull();
});

test("Retry recovers a local whiteboard read failure without reloading the page", async () => {
  installWhiteboardFixture();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  await screen.findByLabelText("Message");
  const openDatabase = indexedDB.open.bind(indexedDB);
  let unavailable = true;
  vi.spyOn(indexedDB, "open").mockImplementation((name, version) => {
    if (name === "okou-whiteboard-drafts" && unavailable) {
      throw new DOMException("Local storage unavailable", "InvalidStateError");
    }
    return openDatabase(name, version);
  });
  click(await findFastControl("button", "Add"));
  const menu = await screen.findByRole("menu", { name: "Add" });
  click(await findFastControl("menuitem", "Whiteboard", menu));
  const panel = await screen.findByRole("complementary", {
    name: "Whiteboard",
  });
  await expect(
    within(panel).findByText("Could not load whiteboard"),
  ).resolves.toBeInTheDocument();
  unavailable = false;
  click(await findFastControl("button", "Retry", panel));
  await findFastControl("button", "Draw rectangle", panel);
  await draw(panel);
  click(await findFastControl("button", "Submit", panel));
  await expect(screen.findByText(SUCCESS_MESSAGE)).resolves.toBeInTheDocument();
  expect(within(panel).getByText("Rectangle drawing")).toBeInTheDocument();
});

test.each(locations)(
  "The enabled Whiteboard opens in $page and restores an unsubmitted drawing after close",
  async ({ path }) => {
    installWhiteboardFixture();
    await setupPage({
      context,
      path,
      featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
    });
    const editor = await screen.findByLabelText("Message");
    await fill(editor, "Keep these launch notes.");
    const panel = await openWhiteboard();
    expect(within(panel).getByText("Empty canvas")).toBeInTheDocument();
    await expect(
      findFastControl("button", "Submit", panel),
    ).resolves.toBeDisabled();
    await draw(panel);
    await closeWhiteboard(panel);
    expect(editor).toHaveTextContent("Keep these launch notes.");
    const reopened = await openWhiteboard();
    expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
    await expect(
      findFastControl("button", "Submit", reopened),
    ).resolves.toBeEnabled();
  },
);

test("Sending a new chat keeps its unsubmitted whiteboard open in the created thread", async () => {
  installWhiteboardFixture();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Continue working from this launch sketch.");
  const panel = await openWhiteboard();
  await draw(panel);
  const send = await findFastControl("button", "Send");
  await waitFor(() => {
    expect(send).toBeEnabled();
  });
  click(send);

  await waitFor(() => {
    expect(location.pathname).toMatch(/^\/chats\/[0-9a-f-]+$/u);
  });
  await screen.findByText("We can sketch the launch flow here.");
  const transferred = await screen.findByRole("complementary", {
    name: "Whiteboard",
  });
  await expect(
    within(transferred).findByText("Rectangle drawing"),
  ).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", "Submit", transferred),
  ).resolves.toBeEnabled();

  await closeWhiteboard(transferred);
  const reopened = await openWhiteboard();
  expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Submit", reopened),
  ).resolves.toBeEnabled();
});

test("An open whiteboard retains its drawing and can submit after same-thread event navigation", async () => {
  const eventId = "c0000000-0000-4000-a000-000000000db0";
  mockChatGeometry();
  installWhiteboardFixture([
    {
      id: eventId,
      role: "user",
      content: "Start with the launch setup.",
      createdAt: "2026-11-30T08:00:00.000Z",
      runId: RUN_ID,
    },
    {
      role: "assistant",
      content: `[Review launch setup](/chats/${THREAD_ID}#event-${eventId})`,
      createdAt: "2026-11-30T08:00:01.000Z",
      runId: RUN_ID,
      runLifecycleEvent: "completed",
    },
  ]);
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  await screen.findByText("Start with the launch setup.");
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Keep these notes while reviewing the earlier turn.");
  const panel = await openWhiteboard();
  await draw(panel);
  expect(within(panel).getByLabelText("Shape count")).toHaveTextContent("1");

  click(await findFastControl("link", "Open chat Review launch setup"));
  await waitFor(() => {
    expect(location.hash).toBe(`#event-${eventId}`);
    expect(
      document.querySelector(
        `[data-chat-scroll-anchor-event-id="${eventId}"] [data-locator-landed]`,
      ),
    ).toBeInTheDocument();
  });
  const retained = await screen.findByRole("complementary", {
    name: "Whiteboard",
  });
  expect(within(retained).getByLabelText("Shape count")).toHaveTextContent("1");
  await draw(retained);
  expect(within(retained).getByLabelText("Shape count")).toHaveTextContent("2");
  const submit = await findFastControl("button", "Submit", retained);
  await waitFor(() => {
    expect(submit).toBeEnabled();
  });
  click(submit);

  await expect(screen.findByText(SUCCESS_MESSAGE)).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
  expect(within(retained).getByLabelText("Shape count")).toHaveTextContent("2");
  expect(editor).toHaveTextContent(
    "Keep these notes while reviewing the earlier turn.",
  );
});

test("Submitting adds a PNG without clearing the canvas; only the later active close clears it", async () => {
  installWhiteboardFixture();
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Explain the launch flow.");
  const panel = await openWhiteboard();
  await draw(panel);
  const submit = await findFastControl("button", "Submit", panel);
  await waitFor(() => {
    expect(submit).toBeEnabled();
  });
  click(submit);
  await expect(screen.findByText(SUCCESS_MESSAGE)).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
  expect(within(panel).getByText("Rectangle drawing")).toBeInTheDocument();
  expect(editor).toHaveTextContent("Explain the launch flow.");

  await closeWhiteboard(panel);
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
  const reopened = await openWhiteboard();
  expect(within(reopened).getByText("Empty canvas")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Submit", reopened),
  ).resolves.toBeDisabled();
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
  expect(editor).toHaveTextContent("Explain the launch flow.");
});

test("Failed PNG export preserves the drawing and composer, including after close, and can be retried", async () => {
  installWhiteboardFixture();
  externalEditor.exportToBlob.mockRejectedValueOnce(
    new Error("PNG export failed"),
  );
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Keep my draft after an export failure.");
  const panel = await openWhiteboard();
  await draw(panel);
  click(await findFastControl("button", "Submit", panel));
  await expect(screen.findByText(FAILURE_MESSAGE)).resolves.toBeInTheDocument();
  expect(within(panel).getByText("Rectangle drawing")).toBeInTheDocument();
  expect(editor).toHaveTextContent("Keep my draft after an export failure.");
  expect(queryFastControl("button", `Remove ${FILENAME}`)).toBeNull();

  await closeWhiteboard(panel);
  const reopened = await openWhiteboard();
  expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
  const retry = await findFastControl("button", "Submit", reopened);
  await waitFor(() => {
    expect(retry).toBeEnabled();
  });
  click(retry);
  await expect(screen.findByText(SUCCESS_MESSAGE)).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
  expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
  expect(editor).toHaveTextContent("Keep my draft after an export failure.");
});

test("An upload failure does not make closing destructive and a later submit can succeed", async () => {
  const png = installWhiteboardFixture();
  let failNextUpload = true;
  context.mocks.api(uploadsContract.prepare, ({ respond }) => {
    if (failNextUpload) {
      failNextUpload = false;
      return respond(500, {
        error: { code: "INTERNAL_SERVER_ERROR", message: "Upload unavailable" },
      });
    }
    return respond(200, {
      id: FILE_ID,
      filename: FILENAME,
      contentType: "image/png",
      size: png.size,
      url: "https://cdn.okou.io/artifacts/owner/whiteboard/Whiteboard.png",
      uploadUrl: `https://mock-upload.r2.test/${FILE_ID}`,
      uploadHeaders: {},
    });
  });
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Keep the editable draft if storage rejects the PNG.");
  const panel = await openWhiteboard();
  await draw(panel);
  click(await findFastControl("button", "Submit", panel));
  await expect(screen.findByText(FAILURE_MESSAGE)).resolves.toBeInTheDocument();
  expect(within(panel).getByText("Rectangle drawing")).toBeInTheDocument();
  expect(editor).toHaveTextContent(
    "Keep the editable draft if storage rejects the PNG.",
  );
  await expect(
    findFastControl("button", "Close whiteboard", panel),
  ).resolves.toBeEnabled();

  await closeWhiteboard(panel);
  const reopened = await openWhiteboard();
  expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
  const retry = await findFastControl("button", "Submit", reopened);
  await waitFor(() => {
    expect(retry).toBeEnabled();
  });
  click(retry);
  await expect(screen.findByText(SUCCESS_MESSAGE)).resolves.toBeInTheDocument();
  await expect(
    findFastControl("button", `Remove ${FILENAME}`),
  ).resolves.toBeEnabled();
});

test("Closing during export retains the unsubmitted scene and ignores the late PNG", async () => {
  const png = installWhiteboardFixture();
  const exportResult = context.mocks.deferred<Blob>();
  externalEditor.exportToBlob.mockImplementationOnce(() => {
    return exportResult.promise;
  });
  await setupPage({
    context,
    path: `/chats/${THREAD_ID}`,
    featureSwitches: { [FeatureSwitchKey.ChatWhiteboard]: true },
  });
  const editor = await screen.findByLabelText("Message");
  await fill(editor, "Do not attach an abandoned export.");
  const panel = await openWhiteboard();
  await draw(panel);
  const submit = await findFastControl("button", "Submit", panel);
  await waitFor(() => {
    expect(submit).toBeEnabled();
  });
  click(submit);
  await waitFor(() => {
    expect(submit).toBeDisabled();
  });
  await closeWhiteboard(panel);
  exportResult.resolve(png);

  // Reopening awaits the next mounted editor after the old external export
  // has resolved. Its late result must not backfill this retained scene.
  const reopened = await openWhiteboard();
  expect(within(reopened).getByText("Rectangle drawing")).toBeInTheDocument();
  await expect(
    findFastControl("button", "Submit", reopened),
  ).resolves.toBeEnabled();
  expect(queryFastControl("button", `Remove ${FILENAME}`)).toBeNull();
  expect(editor).toHaveTextContent("Do not attach an abandoned export.");
});

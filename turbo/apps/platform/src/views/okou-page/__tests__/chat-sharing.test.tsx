import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { sharedThreadVisibilityContract } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  selectPassage,
  setPassageSelection,
} from "./chat-capability-test-helpers.ts";
import { screen, within, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  createChatRunFixtures,
  RUN_PATH,
  publishRunUpdate,
  findWorkHistoryToggle,
  assistantEvent,
  promptEvent,
  completedEvent,
} from "./chat-run-test-fixtures.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
const context = testContext();
async function conversation(answer: string) {
  const runId = crypto.randomUUID();
  const promptId = crypto.randomUUID();
  const answerId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: promptId,
        runId,
        seqId: 1,
        text: "Inspect inventory",
      }),
      assistantEvent({
        id: answerId,
        runId,
        seqId: 2,
        text: answer,
      }),
      completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }),
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
  });
  return [promptId, answerId];
}

test("chat-sharing-001 / chat-sharing-007 Selecting message groups creates and copies a public snapshot", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const snapshot = crypto.randomUUID();
  let submitted: unknown;
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      submitted = body;
      return respond(201, { id: snapshot });
    },
  );
  const ids = await conversation("Dispatch complete");
  click(await findFastControl("button", "Share messages"));
  await expect(
    screen.findByText("Anyone with the link"),
  ).resolves.toBeInTheDocument();

  const prompt = await screen.findByText("Inspect inventory");
  const share = await findFastControl("button", "Create link");
  expect(share).toBeDisabled();
  const row = within(
    prompt.closest<HTMLElement>("[data-chat-share-selectable-group]")!,
  );
  click(row.getByText("Select message group"));
  await screen.findAllByText("1 of 2 selected");
  expect(row.getByRole("checkbox")).toBeChecked();
  expect(share).toBeEnabled();
  click(row.getByText("Deselect message group"));
  await waitFor(() => {
    return expect(share).toBeDisabled();
  });
  expect(row.getByRole("checkbox")).not.toBeChecked();
  await screen.findAllByText("0 of 2 selected");

  const answer = messageGroup("Dispatch complete");
  click(answer.getByText("Select message group"));
  expect(answer.getByRole("checkbox")).toBeChecked();
  click(answer.getByText("Deselect message group"));

  for (const text of ["Inspect inventory", "Dispatch complete"]) {
    click(messageGroup(text).getByText("Select message group"));
  }
  click(share);
  const link = await screen.findByRole("textbox", { name: "Shared chat link" });
  expect(link).toHaveValue(location.origin + "/share/threads/" + snapshot);
  expect(submitted).toMatchObject({ eventIds: ids, audience: "public" });
  expect(clipboard.writes).toContain(
    location.origin + "/share/threads/" + snapshot,
  );
  const selection = messageGroup("Dispatch complete").getByRole("checkbox");
  click(selection);
  expect(selection).toBeChecked();
});

test("sharing selects whole rows and freezes the selection after creating a link", async () => {
  context.mocks.browser.clipboardWriteText();
  const snapshot = crypto.randomUUID();
  const payload = context.mocks.deferred<string[] | undefined>();
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      payload.resolve(body.eventIds);
      return respond(201, { id: snapshot });
    },
  );
  const ids = await conversation("Dispatch complete");
  click(await findFastControl("button", "Share messages"));
  const share = await findFastControl("button", "Create link");
  const prompt = screen.getByText("Inspect inventory");
  const row = prompt.closest<HTMLElement>(
    "[data-chat-share-selectable-group]",
  )!;
  const checkbox = within(row).getByRole("checkbox");

  click(row);
  expect(checkbox).toBeChecked();
  click(prompt);
  expect(checkbox).not.toBeChecked();
  click(checkbox);
  expect(checkbox).toBeChecked();
  click(within(row).getByText("Deselect message group"));
  expect(checkbox).not.toBeChecked();
  checkbox.focus();
  await userEvent.keyboard(" ");
  expect(checkbox).toBeChecked();

  click(screen.getByText("Dispatch complete"));
  expect(messageGroup("Dispatch complete").getByRole("checkbox")).toBeChecked();
  click(share);
  await screen.findByDisplayValue(
    location.origin + "/share/threads/" + snapshot,
  );
  await expect(payload.promise).resolves.toStrictEqual(ids);
  click(row);
  click(prompt);
  click(checkbox);
  expect(checkbox).toBeChecked();
});

test("chat-sharing-005 embedded controls and text selection stay independent of sharing", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await conversation(
    "Inventory checked. [Catalog](https://example.test/catalog)\n\n```sh\necho inventory\n```",
  );
  click(await findFastControl("button", "Share messages"));
  const share = await findFastControl("button", "Create link");
  const link = await findFastControl("link", "Catalog");
  const row = within(
    link.closest<HTMLElement>("[data-chat-share-selectable-group]")!,
  );
  click(row.getByLabelText("Copy to clipboard"));
  await waitFor(() => {
    return expect(clipboard.writes).toStrictEqual(["echo inventory\n"]);
  });
  expect(row.getByRole("checkbox")).not.toBeChecked();
  expect(share).toBeDisabled();
  click(link);
  expect(row.getByRole("checkbox")).not.toBeChecked();
  setPassageSelection("Inventory checked.");
  click(row.getByText(/Inventory checked\./));
  expect(window.getSelection()?.toString()).toBe("Inventory checked.");
  expect(row.getByRole("checkbox")).not.toBeChecked();
  window.getSelection()?.removeAllRanges();
  click(row.getByText("Select message group"));
  expect(share).toBeEnabled();
  click(row.getByText(/Inventory checked\./));
  expect(row.getByRole("checkbox")).toHaveAttribute("aria-checked", "false");
  expect(share).toBeDisabled();
});

function messageGroup(text: string) {
  return within(
    screen
      .getByText(text)
      .closest<HTMLElement>("[data-chat-share-selectable-group]")!,
  );
}

test("chat-sharing-016 a group above the snapshot limit stays unselected", async () => {
  const serials = "01234567,89012345,".repeat(90_000);
  await conversation(
    ["Serial export", "", "~~~text", serials, "~~~"].join("\n"),
  );
  click(await findFastControl("button", "Share messages"));
  const group = messageGroup("Serial export");
  click(group.getByRole("checkbox"));
  await screen.findByText("Select fewer messages to share");
  expect(group.getByRole("checkbox")).not.toBeChecked();
  expect(screen.getByText("Inspect inventory")).toBeInTheDocument();
});

test.each([
  ["022", "Everyone", "The shared link could not be created."],
  ["026", "Organization", "Could not copy the link"],
] as const)(
  "chat-sharing-%s restores the composer actions after sharing with %s fails",
  async (id, audience, error) => {
    context.mocks.browser.clipboardWriteText();
    if (id === "026") {
      vi.spyOn(navigator.clipboard, "writeText").mockRejectedValue(
        new DOMException("Clipboard denied", "NotAllowedError"),
      );
    }
    const release = context.mocks.deferred<void>();
    context.mocks.api(
      sharedThreadVisibilityContract.create,
      async ({ body, respond }) => {
        await release.promise;
        return id === "022"
          ? respond(403, { error: { code: "FORBIDDEN", message: "Denied" } })
          : respond(201, { id: body.id! });
      },
    );
    await conversation("Dispatch complete");
    const composer = await screen.findByRole("textbox", { name: /message/i });
    click(await findFastControl("button", "Share message"));
    const menu = await screen.findByRole("menu");
    click(within(menu).getByText(audience));
    await screen.findAllByText("Copied");
    release.resolve();
    await screen.findByText(error);
    expect(screen.queryAllByText("Copied")).toHaveLength(0);
    await expect(
      findFastControl("button", "Share message"),
    ).resolves.toBeEnabled();
    expect(composer).toBeEnabled();
  },
);

test("chat-sharing-006 a new prompt makes the previously selected group mixed", async () => {
  const runId = crypto.randomUUID(),
    first = crypto.randomUUID(),
    second = crypto.randomUUID();
  const events = [
    promptEvent({ id: first, runId, seqId: 1, text: "April count" }),
  ];
  createChatRunFixtures(context).installRunChat({ chatEvents: events });
  const payload = context.mocks.deferred<string[] | undefined>();
  const snapshot = crypto.randomUUID();
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      payload.resolve(body.eventIds);
      return respond(201, { id: snapshot });
    },
  );
  await setupPage({
    context,
    path: RUN_PATH,
  });
  click(await findFastControl("button", "Share messages"));
  click(messageGroup("April count").getByText("Select message group"));
  expect(messageGroup("April count").getByRole("checkbox")).toBeChecked();
  events.push(promptEvent({ id: second, runId, seqId: 2, text: "May count" }));
  publishRunUpdate();
  await screen.findByText("May count");
  const group = messageGroup("May count"),
    box = group.getByRole("checkbox");
  expect(box).toBePartiallyChecked();
  click(box);
  expect(box).toBeChecked();
  click(box);
  expect(box).not.toBeChecked();
  click(box);
  click(await findFastControl("button", "Create link"));
  await screen.findByDisplayValue(
    location.origin + "/share/threads/" + snapshot,
  );
  await expect(payload.promise).resolves.toStrictEqual([first, second]);
});

test("deselecting a merged prompt group excludes a previously selected follow-up from the link", async () => {
  const runId = crypto.randomUUID();
  const pending = promptEvent({
    id: crypto.randomUUID(),
    seqId: 2,
    text: "Include May",
  });
  const answerId = crypto.randomUUID();
  const events = [
    promptEvent({
      id: crypto.randomUUID(),
      runId,
      seqId: 1,
      text: "April count",
    }),
    pending,
    assistantEvent({ id: answerId, runId, seqId: 3, text: "Inventory total" }),
    {
      ...pending,
      id: crypto.randomUUID(),
      runId,
      revokesEventId: pending.id,
      seqId: 4,
      createdAt: "2026-08-01T10:00:04.000Z",
    },
  ];
  createChatRunFixtures(context).installRunChat({
    activeRunIds: [runId],
    chatEvents: events,
  });
  context.mocks.browser.clipboardWriteText();
  const payload = context.mocks.deferred<string[] | undefined>();
  context.mocks.api(
    sharedThreadVisibilityContract.create,
    ({ body, respond }) => {
      payload.resolve(body.eventIds);
      return respond(201, { id: crypto.randomUUID() });
    },
  );
  await setupPage({ context, path: RUN_PATH });
  click(await findFastControl("button", "Share messages"));
  click(messageGroup("Include May").getByRole("checkbox"));
  await screen.findAllByText("1 of 3 selected");

  events.push(completedEvent({ id: crypto.randomUUID(), runId, seqId: 5 }));
  publishRunUpdate();
  await screen.findAllByText("1 of 2 selected");
  const prompts = messageGroup("April count").getByRole("checkbox");
  expect(prompts).toBePartiallyChecked();
  click(prompts);
  expect(prompts).toBeChecked();
  click(prompts);
  await screen.findAllByText("0 of 2 selected");
  click(messageGroup("Inventory total").getByRole("checkbox"));
  click(await findFastControl("button", "Create link"));
  await expect(payload.promise).resolves.toStrictEqual([answerId]);
});

function selectionPopup() {
  return document.querySelector<HTMLElement>(
    "[data-chat-selection-interaction]",
  );
}
function expectSelectionCommands() {
  const popup = selectionPopup();
  expect(popup).toBeInTheDocument();
  for (const label of ["Copy", "Quote", "Fork"]) {
    expect(within(popup!).getByText(label)).toBeInTheDocument();
  }
}

test("chat-sharing-008 passage controls return only after closing the shared selection", async () => {
  const text = "Shipment estimate";
  context.mocks.api(sharedThreadVisibilityContract.create, ({ respond }) => {
    return respond(201, { id: crypto.randomUUID() });
  });
  await conversation(text);
  await selectPassage(text);
  expectSelectionCommands();
  click(await findFastControl("button", "Share messages"));
  const share = await findFastControl("button", "Create link");
  expect(selectionPopup()).not.toBeInTheDocument();
  setPassageSelection(text);
  expect(window.getSelection()?.toString()).toBe(text);
  expect(selectionPopup()).not.toBeInTheDocument();
  click(messageGroup(text).getByText("Select message group"));
  click(share);
  await screen.findByRole("textbox", { name: "Shared chat link" });
  expect(selectionPopup()).not.toBeInTheDocument();
  click(await findFastControl("button", "Done"));
  await screen.findByRole("textbox", { name: /message/i });
  await selectPassage(text);
  expectSelectionCommands();
});

test.each(["013", "014"] as const)(
  "chat-sharing-%s isolates the last answer and restores its open history",
  async (id) => {
    const runId = crypto.randomUUID();
    const texts = ["Reading backlog", "Checking stock", "Shipment estimate"];
    const messages = texts.map((text, i) => {
      return assistantEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: i + 2,
        text,
      });
    });
    const final = messages[2]!.id;
    const failed = id === "014";
    createChatRunFixtures(context).installRunChat({
      activeRunIds: failed ? [] : [runId],
      chatEvents: [
        promptEvent({
          id: crypto.randomUUID(),
          runId,
          text: "Check backlog",
          seqId: 1,
        }),
        ...messages,
        ...(failed
          ? [
              {
                ...completedEvent({ id: crypto.randomUUID(), runId, seqId: 5 }),
                runLifecycleEvent: "failed" as const,
              },
            ]
          : []),
      ],
    });
    const snapshot = crypto.randomUUID();
    const payload = context.mocks.deferred<string[] | undefined>();
    context.mocks.api(
      sharedThreadVisibilityContract.create,
      ({ body, respond }) => {
        payload.resolve(body.eventIds);
        return respond(201, { id: snapshot });
      },
    );
    await setupPage({
      context,
      path: RUN_PATH,
    });
    click(await findWorkHistoryToggle("collapsed"));
    await screen.findByText(texts[0]!);
    const status = () => {
      return failed
        ? screen.queryByText("Something went wrong")
        : document.querySelector("[data-thinking-indicator]");
    };
    expect(status()).toBeVisible();
    await selectPassage(texts[2]!);
    click(await findFastControl("button", "Share messages"));
    const row = messageGroup(texts[2]!);
    for (const earlier of texts.slice(0, 2)) {
      expect(screen.queryByText(earlier)).not.toBeInTheDocument();
    }
    expect(status()).not.toBeInTheDocument();
    expect(selectionPopup()).not.toBeInTheDocument();
    click(row.getByText("Select message group"));
    click(await findFastControl("button", "Create link"));
    await screen.findByDisplayValue(
      location.origin + "/share/threads/" + snapshot,
    );
    await expect(payload.promise).resolves.toStrictEqual([final]);
    click(await findFastControl("button", "Done"));
    await findWorkHistoryToggle("expanded");
    for (const text of texts) {
      await screen.findByText(text);
    }
    expect(status()).toBeVisible();
    await selectPassage(texts[2]!);
    expectSelectionCommands();
  },
);

test.each([
  { outcome: "created", label: "chat-sharing-018" },
  { outcome: "denied", label: "Rejected share control" },
] as const)(
  "$label The editor stays usable and the copied organization link has a $outcome receipt",
  async ({ outcome }) => {
    const clipboard = context.mocks.browser.clipboardWriteText();
    const choice = context.mocks.deferred<{
      audience: string;
      eventIds?: string[];
      id?: string;
    }>();
    const release = context.mocks.deferred<void>();
    let published: string | undefined;
    context.mocks.api(sharedThreadsContract.get, ({ params, respond }) => {
      if (published === params.id) {
        return respond(200, {
          id: params.id,
          title: "Shared inventory review",
          messages: [],
        });
      }
      return respond(404, {
        error: {
          code: "NOT_FOUND",
          message: "This conversation has not been shared",
        },
      });
    });
    context.mocks.api(
      sharedThreadVisibilityContract.create,
      async ({ body, respond }) => {
        choice.resolve(body);
        await release.promise;
        if (outcome === "created") {
          published = body.id;
        }
        return outcome === "created"
          ? respond(201, { id: body.id! })
          : respond(403, {
              error: {
                code: "FORBIDDEN",
                message: "Organization sharing denied",
              },
            });
      },
    );
    const ids = await conversation("Release approved");
    const editor = await screen.findByRole("textbox", { name: /message/i });
    click(await findFastControl("button", "Share message"));
    click(within(await screen.findByRole("menu")).getByText("Organization"));
    const chosen = await choice.promise;
    await screen.findAllByText("Copied");
    expect(chosen).toMatchObject({ audience: "organization", eventIds: ids });
    expect(clipboard.writes).toContain(
      location.origin + "/share/threads/" + chosen.id,
    );
    release.resolve();
    if (outcome === "denied") {
      await screen.findByText("The shared link could not be created.");
    }
    await userEvent.click(editor);
    await userEvent.keyboard("Keep editing");
    expect(editor).toHaveTextContent("Keep editing");
    const link = clipboard.writes.at(-1)!;
    window.history.pushState(null, "", link);
    window.dispatchEvent(new PopStateEvent("popstate"));
    await waitFor(() => {
      return expect(document.title).toContain(
        outcome === "created"
          ? "Shared inventory review"
          : "Shared chat not found",
      );
    });
  },
);

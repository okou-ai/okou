// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";

const context = testContext();

function captureCards() {
  const sink = context.mocks.posthog();
  return (event: "shown" | "clicked") => {
    return sink.events
      .filter(({ name }) => {
        return name === `capability_card_${event}`;
      })
      .map(({ properties }) => {
        return properties;
      });
  };
}

async function openCard(name: string, button?: string) {
  const card = await screen.findByRole("region", { name });
  click(
    button
      ? await findFastControl("button", button, card)
      : within(card).getByTestId("capability-card-cover"),
  );
  return findFastControl("button", "All capabilities");
}

test("the first visible frame reports all four cards without a click or scroll", async () => {
  const events = captureCards();
  const rect = HTMLElement.prototype.getBoundingClientRect;
  vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(
    function (this: HTMLElement) {
      if (this.localName === "main") {
        return new DOMRect(0, 0, 900, 600);
      }
      if (this.matches("[data-chat-composer]")) {
        return new DOMRect(0, 570, 900, 120);
      }
      if (this.matches("section[aria-label]")) {
        return new DOMRect(0, 100, 420, 180);
      }
      return rect.call(this);
    },
  );
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await screen.findByRole("region", { name: "Create" });
  await waitFor(() => {
    expect(events("shown")).toHaveLength(4);
  });
  fireEvent.resize(window);
  expect(
    events("shown")
      .map((entry) => {
        return entry?.card;
      })
      .sort(),
  ).toStrictEqual(["create", "find_people", "research", "workflow"]);
  expect(events("clicked")).toStrictEqual([]);
});

test("a foreground card records one impression until the user leaves the grid", async () => {
  const events = captureCards();
  const visibility = context.mocks.browser.visibilityState("hidden");
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const research = await screen.findByRole("region", { name: "Research" });
  const main = research.closest("main")!;
  vi.spyOn(main, "getBoundingClientRect").mockReturnValue(
    new DOMRect(0, 0, 360, 420),
  );
  vi.spyOn(
    document.querySelector("[data-chat-composer]")!,
    "getBoundingClientRect",
  ).mockReturnValue(new DOMRect(0, 390, 360, 100));
  const position = vi
    .spyOn(research, "getBoundingClientRect")
    .mockReturnValue(new DOMRect(0, 50, 360, 180));
  fireEvent.scroll(main);
  expect(events("shown")).toStrictEqual([]);
  position.mockReturnValue(new DOMRect(0, 400, 360, 180));
  visibility.changeTo("visible");
  expect(events("shown")).toStrictEqual([]);
  position.mockReturnValue(new DOMRect(0, 190, 360, 180));
  fireEvent.scroll(main);
  fireEvent.scroll(main);
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  expect(events("shown")).toStrictEqual([
    { surface: "home", card: "research", impression_id: expect.any(String) },
  ]);
  const [shown] = events("shown");
  const back = await openCard("Research", "Explore");
  expect(events("clicked")).toStrictEqual([{ ...shown, action: "explore" }]);
  click(back);
  await openCard("Research");
  const impressions = events("shown");
  expect(impressions).toHaveLength(2);
  expect(impressions[1]?.impression_id).not.toBe(shown?.impression_id);
  expect(events("clicked")[1]).toStrictEqual({
    ...impressions[1],
    action: "card",
  });
});

test("the four covers and ten choices identify their own entry points without counting tray or Add menu actions", async () => {
  const events = captureCards();
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const entries = [
    ["Find people", undefined, "find_people", "card"],
    ["Find people", "Explore", "find_people", "explore"],
    ["Research", undefined, "research", "card"],
    ["Research", "Explore", "research", "explore"],
    ["Create", undefined, "create", "card"],
    ["Create", "Presentation", "create", "presentation"],
    ["Create", "Image", "create", "image"],
    ["Create", "Document", "create", "document"],
    ["Create", "Website", "create", "website"],
    ["Create", "Chart", "create", "chart"],
    ["Workflow", undefined, "workflow", "card"],
    ["Workflow", "Scheduled", "workflow", "scheduled"],
    ["Workflow", "Triggers", "workflow", "triggers"],
    ["Workflow", "Advanced", "workflow", "advanced"],
  ] as const;
  const expected = [];
  for (const [name, button, card, action] of entries) {
    const back = await openCard(name, button);
    expected.push({
      surface: "home",
      card,
      action,
      impression_id: expect.any(String),
    });
    if (name === "Workflow" && !button) {
      click(await findFastControl("tab", "Triggers"));
    }
    click(back);
    await screen.findByRole("region", { name: "Find people" });
  }
  await clickComposerAddMenuItem("Research");
  await screen.findByText("Compare website traffic");
  expect(events("clicked")).toStrictEqual(expected);
});

test("a Project's card reports its surface without the Project name or id", async () => {
  const events = captureCards();
  const launch = project("Private launch");
  await projectEditor(context, [launch], { path: "/projects/" + launch.id });
  await openCard("Find people", "Explore");
  expect(events("clicked")).toStrictEqual([
    {
      surface: "project",
      card: "find_people",
      action: "explore",
      impression_id: expect.any(String),
    },
  ]);
});

test("a quick click in an empty conversation carries its own impression without thread data", async () => {
  const events = captureCards();
  const threadId = crypto.randomUUID();
  mockChatLifecycle(context, { threadId, chatEvents: [] });
  await setupPage({ context, path: "/chats/" + threadId, host: "app.okou.ai" });
  await openCard("Workflow", "Scheduled");
  expect(events("shown")).toStrictEqual([
    {
      surface: "empty_thread",
      card: "workflow",
      impression_id: expect.any(String),
    },
  ]);
  expect(events("clicked")).toStrictEqual([
    { ...events("shown")[0], action: "scheduled" },
  ]);
});

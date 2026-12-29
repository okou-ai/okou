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

function mockCardLayout(cardRect: (card: HTMLElement) => DOMRect) {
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
        return cardRect(this);
      }
      return rect.call(this);
    },
  );
}

test("the first visible frame reports all three Home cards without a click or scroll", async () => {
  const events = captureCards();
  mockCardLayout(() => {
    return new DOMRect(0, 100, 420, 180);
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await screen.findByRole("region", { name: "Create" });
  await waitFor(() => {
    expect(events("shown")).toHaveLength(3);
  });
  fireEvent.resize(window);
  expect(
    events("shown")
      .map((entry) => {
        return entry?.card;
      })
      .sort(),
  ).toStrictEqual(["build", "create", "research"]);
  expect(events("clicked")).toStrictEqual([]);
});

test("a foreground card records one impression until the user leaves the grid", async () => {
  const events = captureCards();
  const visibility = context.mocks.browser.visibilityState("hidden");
  let top = 50;
  mockCardLayout((card) => {
    return card.getAttribute("aria-label") === "Research"
      ? new DOMRect(0, top, 420, 180)
      : new DOMRect();
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const research = await screen.findByRole("region", { name: "Research" });
  const main = research.closest("main")!;
  fireEvent.scroll(main);
  expect(events("shown")).toStrictEqual([]);
  top = 580;
  visibility.changeTo("visible");
  expect(events("shown")).toStrictEqual([]);
  top = 190;
  fireEvent.scroll(main);
  fireEvent.scroll(main);
  visibility.changeTo("hidden");
  visibility.changeTo("visible");
  expect(events("shown")).toStrictEqual([
    { surface: "home", card: "research", impression_id: expect.any(String) },
  ]);
  const [shown] = events("shown");
  const back = await openCard("Research", "Start research");
  expect(events("clicked")).toStrictEqual([{ ...shown, action: "explore" }]);
  click(back);
  await waitFor(() => {
    expect(events("shown")).toHaveLength(2);
  });
  await openCard("Research");
  const impressions = events("shown");
  expect(impressions).toHaveLength(2);
  expect(impressions[1]?.impression_id).not.toBe(shown?.impression_id);
  expect(events("clicked")[1]).toStrictEqual({
    ...impressions[1],
    action: "card",
  });
});

test.each([
  {
    name: "Find people",
    card: "find_people",
    choices: [["Explore", "explore"]],
  },
  {
    name: "Research",
    card: "research",
    choices: [
      ["Start research", "explore"],
      ["Find people", "find_people"],
    ],
  },
  {
    name: "Create",
    card: "create",
    choices: [
      ["Presentation", "presentation"],
      ["Image", "image"],
      ["Document", "document"],
      ["Website", "website"],
      ["Chart", "chart"],
    ],
  },
  {
    name: "Workflow",
    card: "workflow",
    choices: [
      ["Scheduled", "scheduled"],
      ["Triggers", "triggers"],
      ["Advanced", "advanced"],
    ],
  },
] as const)(
  "$name distinguishes its cover from each choice",
  async ({ name, card, choices }) => {
    const events = captureCards();
    const inProject = card === "workflow" || card === "find_people";
    if (inProject) {
      const launch = project("Launch");
      await projectEditor(context, [launch], {
        path: "/projects/" + launch.id,
      });
    } else {
      await setupPage({ context, path: "/", host: "app.okou.ai" });
    }
    const back = await openCard(name);
    if (card === "workflow") {
      click(await findFastControl("tab", "Triggers"));
      await screen.findByRole("tabpanel", { name: "Triggers" });
    }
    click(back);
    const actions = ["card"];
    for (const [button, action] of choices) {
      click(await openCard(name, button));
      actions.push(action);
    }
    await screen.findByRole("region", { name });
    expect(events("clicked")).toStrictEqual(
      actions.map((action) => {
        return {
          surface: inProject ? "project" : "home",
          card,
          action,
          impression_id: expect.any(String),
        };
      }),
    );
  },
);

test("opening Research from the Add menu does not count as a card click", async () => {
  const events = captureCards();
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await screen.findByRole("region", { name: "Research" });
  await clickComposerAddMenuItem("Research");
  await screen.findByText("Compare website traffic");
  expect(events("clicked")).toStrictEqual([]);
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

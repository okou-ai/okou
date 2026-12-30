import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import {
  computerUseHostSchema,
  computerUseHostsContract,
} from "@okouai/api-contracts/contracts/computer-use";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import {
  featureGuidesContract,
  type FeatureGuideContent,
} from "@okouai/api-contracts/contracts/feature-guides";
import {
  onboardingDraftContract,
  onboardingStatusContract,
} from "@okouai/api-contracts/contracts/onboarding";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { slackConnectContract } from "@okouai/api-contracts/contracts/slack-connect";
import type { OnboardingDraftPayload } from "@okouai/api-contracts/validators/onboarding";
import {
  cleanup,
  fireEvent,
  screen,
  waitFor,
  waitForElementToBeRemoved,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  click,
  fill,
  queryAllByRoleFast,
  setupPage,
} from "../../../__tests__/page-helper.ts";
import {
  createTestRuntime,
  testContext,
} from "../../../signals/__tests__/test-helpers.ts";
import { findComposerEditor } from "./chat-composer-test-helpers.ts";
import { textContinuityDraft } from "./chat-continuity-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import {
  createChatRunFixtures,
  promptEvent,
  RUN_PATH,
} from "./chat-run-test-fixtures.ts";
import {
  findAction,
  mockSlack,
} from "./connector-integrations-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";
import { action } from "./workspace-billing-fixtures.ts";

const context = testContext();

async function openComputers(shared = false) {
  context.mocks.data.org({
    tier: "limited-free-1",
    role: "member",
    computerLimit: 1,
    computerUpgrade: { tier: "pro", limit: 5 },
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    const id = crypto.randomUUID();
    const displayName = shared ? "Shared Node" : "Work Mac";
    const devices = [
      {
        id,
        displayName,
        sharedWithMe: shared,
        accessAllowed: false,
        accessExpiresAt: null,
        connections: [
          {
            id,
            kind: shared ? ("standalone" as const) : ("desktop" as const),
            displayName,
            lastSeenAt: null,
          },
        ],
      },
    ];
    return respond(200, { devices });
  });
  await setupPage({
    context,
    path: "/computers",
  });
  return await findFastControl("button", "Connect device");
}

test("owned phones, Macs and standalone Nodes share chat and permissions while only browser-panel hosts link to dashboard", async () => {
  context.mocks.data.org({
    role: "admin",
    tier: "limited-free-1",
  });
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    const devices = (["desktop", "standalone", "android"] as const).map(
      (hostKind) => {
        const id = crypto.randomUUID();
        const displayName = {
          desktop: "Work Mac",
          standalone: "Linux Node",
          android: "Pixel",
        }[hostKind];
        return {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          ...(hostKind !== "android" ? { ownerAccess: true } : {}),
          services: [
            {
              service: "exec" as const,
              action: "ask" as const,
              expiresAt: null,
            },
            { service: "fs" as const, action: "ask" as const, expiresAt: null },
            {
              service: "forward" as const,
              action: "ask" as const,
              expiresAt: null,
            },
          ],
          connections: [
            {
              id,
              displayName,
              kind: hostKind,
              lastSeenAt: null,
            },
          ],
        };
      },
    );
    return respond(200, { devices });
  });
  await setupPage({ context, path: "/computers" });
  await expect(screen.findByText("Pixel")).resolves.toBeInTheDocument();
  expect(screen.getByLabelText("Manage Pixel permissions")).toBeInTheDocument();
  await expect(findFastControl("link", /Work Mac/)).resolves.toBeVisible();
  await expect(findFastControl("link", /Linux Node/)).resolves.toBeVisible();
  expect(queryFastControl("link", /Pixel/)).toBeNull();
  expect(
    queryAllByRoleFast("button").filter((button) => {
      return button.getAttribute("aria-label") === "New chat";
    }),
  ).toHaveLength(3);
});

test("a Free member with a registered Mac can connect another device", async () => {
  const connect = await openComputers();
  await screen.findByText("Work Mac");
  click(connect);
  await expect(
    screen.findByText("Download for macOS"),
  ).resolves.toBeInTheDocument();
});

test("a member can connect a device from the shared Node list", async () => {
  const connect = await openComputers(true);
  click(await findFastControl("tab", /Shared with me/));
  await expect(screen.findByText("Shared Node")).resolves.toBeVisible();
  click(connect);
  await expect(screen.findByText("Download for macOS")).resolves.toBeVisible();
});

async function openComputer(
  product: "desktop" | "node",
  supportsRemoteUpdate: boolean,
  status: "online" | "offline" = "online",
) {
  const id = crypto.randomUUID();
  const displayName = "Studio";
  const lastSeenAt = "2026-12-14T12:00:00Z";
  let version = "1.9.0";
  let presenceAvailable = true;
  const requests: string[] = [];
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id,
          displayName,
          accessAllowed: false,
          accessExpiresAt: null,
          services: [],
          software: { product, version, supportsRemoteUpdate },
          connections: [
            {
              id,
              displayName,
              kind: "desktop",
              lastSeenAt,
            },
          ],
        },
      ],
    });
  });
  context.mocks.api(computerUseHostsContract.get, ({ params, respond }) => {
    if (!presenceAvailable) {
      return respond(503, {
        error: {
          code: "PROVIDER_UNAVAILABLE",
          message: "Computer presence is temporarily unavailable",
        },
      });
    }
    return params.hostId === id
      ? respond(
          200,
          computerUseHostSchema.parse({
            id,
            displayName,
            status,
            lastSeenAt,
            createdAt: lastSeenAt,
            appVersion: version,
            osVersion: "macOS 15",
            supportedCapabilities: [],
            permissions: { accessibility: true, screenRecording: true },
          }),
        )
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Computer-use host not found" },
        });
  });
  context.mocks.api(remoteDevicesContract.releases, ({ respond }) => {
    return respond(200, { desktop: "1.10.0", node: "1.11.0" });
  });
  context.mocks.api(
    remoteDevicesContract.update,
    ({ respond, params, body }) => {
      requests.push(params.deviceId, body.currentVersion);
      return respond(202);
    },
  );
  await setupPage({
    context,
    path: "/computers",
  });
  const trigger = await findFastControl("button", "Update Studio?");
  expect(trigger).toHaveTextContent(/^v1\.9\.0$/u);
  click(trigger);
  const dialog = await screen.findByRole("dialog", { name: "Update Studio?" });
  return {
    id,
    dialog,
    requests,
    reconnect() {
      version = "1.10.0";
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
    losePresence() {
      presenceAvailable = false;
      context.mocks.ably.trigger("computerUseHostsChanged");
    },
  };
}

test("a desktop update requires confirmation and a new version after reconnect", async () => {
  const { dialog, requests, id, reconnect } = await openComputer(
    "desktop",
    true,
  );
  expect(dialog).toHaveTextContent("v1.9.0 → v1.10.0");
  expect(requests).toStrictEqual([]);
  click(await findFastControl("button", "Update now", dialog));
  await screen.findByText("Updating…");
  expect(requests).toStrictEqual([id, "1.9.0"]);
  reconnect();
  await screen.findByText("v1.10.0");
});

test("a desktop update is confirmed by its new version while presence is unavailable", async () => {
  const { dialog, reconnect, losePresence } = await openComputer(
    "desktop",
    true,
  );
  const online = await screen.findByText("Online");
  click(await findFastControl("button", "Update now", dialog));
  await screen.findByText("Updating…");
  losePresence();
  await waitForElementToBeRemoved(online);
  expect(screen.getByText("Updating…")).toBeInTheDocument();
  expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  reconnect();
  await screen.findByText("v1.10.0");
});

test("an old node gets local instructions for its own release line", async () => {
  const { dialog } = await openComputer("node", false);
  expect(dialog).toHaveTextContent("v1.9.0 → v1.11.0");
  expect(dialog).toHaveTextContent("okou-node update");
});

test("an older Desktop points to the local Sparkle menu", async () => {
  const { dialog } = await openComputer("desktop", false);
  expect(dialog).toHaveTextContent("Okou → Check for Updates");
});

test("an offline computer needs to reconnect before a remote update", async () => {
  const { dialog } = await openComputer("node", true, "offline");
  expect(dialog).toHaveTextContent("Reconnect this device before updating.");
});

const embeddedGuideLabel = "Workspace guide";

function visitEmbeddedGuide(publicMetadata: Record<string, unknown>) {
  return setupPage({
    context,
    host: "app.okou.ai",
    path: "/workflows",
    auth: { user: { id: "robin", fullName: "Robin", publicMetadata } },
  });
}

test("the sidebar omits an unconfigured guide", async () => {
  await visitEmbeddedGuide({});
  expect(screen.queryByTitle(embeddedGuideLabel)).not.toBeInTheDocument();
});

test("the guide accepts badge and close messages only from the mounted first party frame", async () => {
  await visitEmbeddedGuide({
    embeds: { guide: { icon: "trophy", label: embeddedGuideLabel } },
  });
  const button = await action(embeddedGuideLabel);
  click(button);
  const dialog = await screen.findByRole("dialog", {
    name: embeddedGuideLabel,
  });
  const frame = dialog.querySelector("iframe");
  if (!frame) {
    throw new Error("Missing guide frame");
  }
  expect(frame.src).toBe("https://www.okou.ai/embedded-guide");
  const messages: unknown[] = [];
  // The DOM test environment does not create a browsing context for a remote frame.
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {
      postMessage: (message: unknown) => {
        messages.push(message);
      },
    },
  });
  const post = (
    origin: string,
    data: unknown,
    source = frame.contentWindow,
  ) => {
    fireEvent(window, new MessageEvent("message", { source, origin, data }));
  };
  const badge = {
    type: "guide.badge",
    label: "Two steps",
    text: "2/3",
    complete: false,
  };
  post("https://other.example", badge);
  post("https://www.okou.ai", badge, window);
  expect(button).not.toHaveTextContent("2/3");
  post("https://www.okou.ai", badge);
  await waitFor(() => {
    expect(button).toHaveTextContent("2/3");
  });
  post("https://www.okou.ai", "guide.close");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
  expect(messages).toContain("guide.dismissed");
  expect(frame).toBeInTheDocument();
  click(button);
  const reopened = await screen.findByRole("dialog", {
    name: embeddedGuideLabel,
  });
  expect(reopened.querySelector("iframe")).toBe(frame);
});

test("the first verified introduction opens once and reuses the campaign artwork", async () => {
  await visitEmbeddedGuide({
    embeds: { guide: { icon: "trophy", label: embeddedGuideLabel } },
  });
  const button = await action(embeddedGuideLabel);
  const frame = screen.getAllByTitle(embeddedGuideLabel).find((element) => {
    return element instanceof HTMLIFrameElement;
  });
  if (!frame) {
    throw new Error("The guide must load before its first click");
  }
  Object.defineProperty(frame, "contentWindow", {
    configurable: true,
    value: {
      postMessage: () => {
        return undefined;
      },
    },
  });
  const origin = "https://www.okou.ai";
  const send = (data: unknown, source = frame.contentWindow) => {
    fireEvent(window, new MessageEvent("message", { origin, source, data }));
  };
  const badge = {
    type: "guide.badge",
    label: "Start a challenge",
    text: "0/3",
    complete: false,
    introduce: true,
    trophy: origin + "/assets/trophy-Ab123.svg",
  };
  send(badge, window);
  expect(button).toHaveAttribute("aria-expanded", "false");
  send(badge);
  await screen.findByRole("dialog", { name: embeddedGuideLabel });
  expect(button.querySelector("img")).toHaveAttribute("src", badge.trophy);
  send("guide.close");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
  const foreign = "https://example.org/assets/trophy-bad.svg";
  send({ ...badge, trophy: foreign });
  await waitFor(() => {
    expect(button.querySelector("img")).not.toHaveAttribute(
      "src",
      badge.trophy,
    );
  });
  expect(button.querySelector("img")).not.toHaveAttribute("src", foreign);
  expect(button).toHaveAttribute("aria-expanded", "false");
  click(button);
  await screen.findByRole("dialog", { name: embeddedGuideLabel });
  send("guide.chat");
  await waitFor(() => {
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
});

type Card = FeatureGuideContent["items"][number];

function cards() {
  const report: Card = {
    featureId: "report",
    title: "Weekly report",
    description: "Gather the highlights for this week.",
    prompt: "Prepare my weekly report.",
  };
  const walk: Card = {
    featureId: "walking",
    title: "Two steps",
    description: "Follow the example.",
    media: {
      type: "walkthrough",
      steps: [
        {
          title: "Start with a goal",
          description: "Write what a good result looks like.",
        },
        {
          title: "Review the result",
          description: "Read the completed report.",
        },
      ],
    },
  };
  const share: Card = {
    featureId: "share",
    title: "Share the report",
    description: "Deliver this report to the team.",
  };
  return { report, walk, share };
}

async function openGuide(items: Card[], path = "/") {
  const seen = new Set<string>();
  context.mocks.api(featureGuidesContract.seen, ({ params, respond }) => {
    seen.add(params.editionId);
    return respond(200, { seen: true });
  });
  context.mocks.api(featureGuidesContract.current, ({ respond }) => {
    return respond(200, {
      edition: {
        id: "harbor-edition",
        revisionId: "1adbe1fa-7a46-4110-be8a-b1fb52e90a1a",
        content: {
          schemaVersion: 1,
          title: "Harbor guide",
          description: "New features",
          items,
        },
      },
    });
  });
  await setupPage({ context, path, host: "app.okou.ai" });
  const dialog = await screen.findByRole("dialog", { name: items[0]!.title });
  return { seen, dialog, guide: within(dialog) };
}

type Point = { identifier: number; clientX: number; clientY: number };

function gesture(
  surface: Element,
  dx: number,
  dy = 0,
  options?: { cancel?: boolean; multiple?: boolean },
) {
  const origin: Point = { identifier: 7, clientX: 200, clientY: 50 };
  fireEvent.touchStart(surface, {
    touches: options?.multiple
      ? [origin, { ...origin, identifier: 8 }]
      : [origin],
  });
  if (options?.cancel) {
    fireEvent.touchCancel(surface);
  }
  fireEvent.touchEnd(surface, {
    touches: [],
    changedTouches: [
      { ...origin, clientX: origin.clientX + dx, clientY: origin.clientY + dy },
    ],
  });
}

test("feature-guides-002 walk the report guide, revisit each card and prepare its task", async () => {
  const { report, walk, share } = cards();
  const { guide, dialog } = await openGuide([report, walk, share]);
  await expect(
    findFastControl("button", report.title, dialog),
  ).resolves.toHaveAttribute("aria-current", "step");
  click(await findFastControl("button", "Next feature", dialog));
  await guide.findByText("Start with a goal");
  click(await findFastControl("button", "Next", dialog));
  await guide.findByText("Review the result");
  gesture(guide.getByText(walk.description), -120);
  await guide.findByRole("heading", { name: share.title });
  expect(queryAllByRoleFast("link", dialog)[0] ?? null).toBeNull();
  expect(queryFastControl("button", "Try this task", dialog)).toBeNull();
  gesture(guide.getByText(share.description), 120);
  await guide.findByText("Start with a goal");
  gesture(guide.getByText(walk.description), 120);
  await guide.findByRole("heading", { name: report.title });
  click(await findFastControl("button", "Previous feature", dialog));
  await guide.findByRole("heading", { name: share.title });
  click(await findFastControl("button", "Previous feature", dialog));
  await guide.findByText("Start with a goal");
  click(await findFastControl("button", report.title, dialog));
  click(await findFastControl("button", "Try this task", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
  });
  await expect(findComposerEditor()).resolves.toHaveTextContent(report.prompt!);
});

test("feature-guides-003 only a completed horizontal gesture on the card turns the page", async () => {
  const { report, walk } = cards();
  const { guide, dialog } = await openGuide([report, walk]);
  const description = guide.getByText(report.description);
  for (const [dx, dy, options] of [
    [-5, 0, {}],
    [-10, 140, {}],
    [-115, 0, { multiple: true }],
    [-110, 0, { cancel: true }],
  ] as const) {
    gesture(description, dx, dy, options);
    await expect(
      findFastControl("button", report.title, dialog),
    ).resolves.toHaveAttribute("aria-current", "step");
  }
  gesture(description, -130);
  await guide.findByText("Start with a goal");
  const next = await findFastControl("button", "Next", dialog);
  gesture(next, -150);
  expect(guide.getByText("Start with a goal")).toBeVisible();
  click(next);
  await guide.findByText("Review the result");
});

test("feature-guides-004 touching the player preserves video controls and swiping its description changes cards", async () => {
  const { report } = cards();
  const video: Card = {
    featureId: "clip",
    title: "Demo film",
    description: "Swipe here after watching.",
    media: {
      type: "video",
      url: "https://fixtures.example/demo.mp4",
      posterUrl: "https://fixtures.example/poster.png",
      captionsUrl: "https://fixtures.example/demo.vtt",
    },
  };
  const { guide, dialog } = await openGuide([video, report]);
  const player = dialog.querySelector("video");
  if (!player) {
    throw new Error("The demo player is missing");
  }
  expect(player.controls).toBeTruthy();
  gesture(player, -135);
  expect(guide.getByRole("heading", { name: video.title })).toBeVisible();
  expect(player.controls).toBeTruthy();
  gesture(guide.getByText(video.description), -135);
  await guide.findByRole("heading", { name: report.title });
});

test("feature-guides-007 the chats link opens the home composer and dismisses the guide", async () => {
  const { report } = cards();
  const chats: Card = {
    featureId: "chats",
    title: "Conversations",
    description: "Start a conversation.",
    action: { type: "open-chats", label: "Go to Chats" },
  };
  const { dialog, seen } = await openGuide([report, chats], "/?from=guide");
  click(await findFastControl("button", chats.title, dialog));
  click(await findFastControl("link", "Go to Chats", dialog));
  await waitFor(() => {
    expect(dialog).not.toBeInTheDocument();
    expect(location.pathname + location.search).toBe("/");
  });
  await expect(findComposerEditor()).resolves.toBeVisible();
  expect(seen).toContain("harbor-edition");
});

test("feature-guides-008 no edition leaves the signed-in home composer available without an announcement", async () => {
  const delivered = context.mocks.deferred<void>();
  context.mocks.api(featureGuidesContract.current, ({ respond }) => {
    delivered.resolve();
    return respond(200, { edition: null });
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  await delivered.promise;
  await expect(findComposerEditor()).resolves.toBeVisible();
  expect(screen.queryByRole("dialog")).toBeNull();
});

test("The Discord guide shows the edition image and opens its advertised setup link", async () => {
  const picture = "https://assets.example.test/guides/discord.png";
  const { dialog, guide } = await openGuide([
    {
      featureId: "discord",
      title: "Set up your server",
      description: "Bring chat to Discord",
      media: { type: "image", url: picture, alt: "Discord setup" },
      action: { type: "connect-discord", label: "Explore Discord" },
    },
  ]);
  expect(guide.getByAltText("Discord setup")).toHaveAttribute("src", picture);
  expect(guide.queryByRole("group")).toBeNull();
  const destination = await findFastControl("link", "Explore Discord", dialog);
  expect(destination).toHaveAttribute("href", "/settings/discord");
  click(destination);
  await screen.findByRole("heading", { name: "Connect to Discord" });
  expect(dialog).not.toBeInTheDocument();
});

function prefetchCurrentFeatureGuide(body: unknown) {
  const bootstrap = document.createElement("script");
  bootstrap.type = "application/json";
  bootstrap.dataset.okouApiBootstrap = "";
  bootstrap.dataset.method = "GET";
  bootstrap.dataset.path = encodeURIComponent("/api/feature-guides/current");
  bootstrap.dataset.contentType = "application/json";
  bootstrap.textContent = JSON.stringify(body);
  document.head.append(bootstrap);
  context.signal.addEventListener(
    "abort",
    () => {
      bootstrap.remove();
    },
    { once: true },
  );
}

test("A prefetched feature guide renders without fetching and route navigation does not refetch", async () => {
  let currentCalls = 0;
  context.mocks.api(featureGuidesContract.current, ({ respond }) => {
    currentCalls += 1;
    return respond(200, { edition: null });
  });
  context.mocks.api(featureGuidesContract.seen, ({ respond }) => {
    return respond(200, { seen: true });
  });
  prefetchCurrentFeatureGuide({
    edition: {
      id: "harbor-edition",
      revisionId: "1adbe1fa-7a46-4110-be8a-b1fb52e90a1a",
      content: {
        schemaVersion: 1,
        title: "Harbor guide",
        description: "New features",
        items: [
          {
            featureId: "discord",
            title: "Set up your server",
            description: "Bring chat to Discord",
            action: { type: "connect-discord", label: "Explore Discord" },
          },
        ],
      },
    },
  });
  await setupPage({ context, path: "/", host: "app.okou.ai" });
  const dialog = await screen.findByRole("dialog", {
    name: "Set up your server",
  });
  expect(currentCalls).toBe(0);
  click(await findFastControl("link", "Explore Discord", dialog));
  await screen.findByRole("heading", { name: "Connect to Discord" });
  expect(dialog).not.toBeInTheDocument();
  expect(currentCalls).toBe(0);
});

const standup =
  "Set up a daily standup report that pulls data from GitHub, Sentry, Axiom, and Plausible every morning, generates a pptx, and posts it to #team-updates";

async function visitIdeas(path: string, asSkills = false) {
  const available = [
    "github",
    "gitlab",
    "sentry",
    "axiom",
    "plausible",
    "slack",
    "revenuecat",
    "google-sheets",
    "zapier",
    "notion",
  ];
  context.mocks.api(connectorCatalogContract.status, ({ respond }) => {
    return respond(200, {
      connectors: available.map((slug) => {
        return {
          slug,
          label: slug,
          description: slug,
          icon: {
            url: "https://icons.example.test/" + slug + ".svg",
            invertInDarkMode: false,
          },
          category: "productivity",
          generation: [],
          tags: [],
          authMethods: [],
          permissionSummary: {
            hasPermissions: false,
            permissionCount: 0,
            hasCategories: false,
            hasDefaultPolicyOverrides: false,
          },
          singleAuthCodeAuthMethodId: null,
          connectNotice: null,
        };
      }),
    });
  });
  await setupPage({
    context,
    path,
    host: "app.okou.ai",
    featureSwitches: { [FeatureSwitchKey.WorkflowAsSkills]: asSkills },
  });
  return await screen.findByRole("searchbox");
}

async function ideaCard(title: string) {
  return (
    (await screen.findByText(title, { exact: true })).closest("a") ??
    Promise.reject(new Error("Idea card is missing its link"))
  );
}

async function activeDraft(prompt: string) {
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor.textContent).toBe(prompt);
    expect(window.location.pathname).toBe("/");
  });
}

test.each([
  { enabled: false, noun: "workflow" },
  { enabled: true, noun: "skill" },
])(
  "the GitLab idea prepares an Okou $noun and keeps Zapier terminology",
  async ({ enabled, noun }) => {
    const search = await visitIdeas("/ideas", enabled);
    await fill(search, "Zapier");
    const zapier = await ideaCard("Zapier → Okou migration");
    expect(new URL(zapier.href).searchParams.get("prompt")).toContain(
      "Zapier workflows",
    );
    await fill(search, "GitLab");
    click(await ideaCard("GitLab to GitHub migration helper"));
    await activeDraft(
      "Set up a " +
        noun +
        " that mirrors GitLab issues to GitHub issues and notifies on Slack when new items are synced",
    );
  },
);

test("ideas-page-009 the standup card opens its exact prompt with Enter", async () => {
  const search = await visitIdeas("/ideas");
  await fill(search, "Daily standup report");
  const link = await ideaCard("Daily standup report");
  const url = new URL(link.href);
  expect(url.pathname).toBe("/");
  expect(url.searchParams.get("prompt")).toBe(standup);
  link.focus();
  await userEvent.keyboard("{Enter}");
  await activeDraft(standup);
});

test("ideas-page-011 searching RevenueCat opens the matching subscriptions digest in chat", async () => {
  const search = await visitIdeas("/ideas");
  await fill(search, "RevenueCat");
  const link = await ideaCard("RevenueCat subscription digest");
  expect(screen.queryByText("Daily standup report")).toBeNull();
  click(link);
  await activeDraft(
    "Set up a daily RevenueCat digest that tracks new subscriptions, renewals, and cancellations in Google Sheets and alerts on Slack for churn spikes",
  );
});

test("ideas-page-012 the Zapier idea transfers all three migration examples into chat", async () => {
  const search = await visitIdeas("/ideas");
  await fill(search, "Zapier");
  const link = await ideaCard("Zapier → Okou migration");
  expect(link).toBeVisible();
  click(link);
  await activeDraft(
    "Help me migrate my Zapier workflows to Okou. I have zaps for: new Slack message → Notion, Gmail → Google Sheets, and GitHub PR → Slack",
  );
});

function incompleteOnboarding() {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
  });
}

test("onboarding-001 entering Home with a presentation task carries its GitHub context to the prompt editor", async () => {
  incompleteOnboarding();
  const task = "Create a presentation about open GitHub issues";
  const query = new URLSearchParams({
    prompt: task,
    connector: "github",
    vm0_source: "presentation",
  });
  await setupPage({ context, path: "/?" + query });
  await expect(
    screen.findByLabelText("Onboarding prompt"),
  ).resolves.toHaveValue(task);
  const target = new URL(location.href);
  expect(target.pathname).toBe("/onboarding");
  for (const [key, value] of query) {
    expect(target.searchParams.get(key)).toBe(value);
  }
});

test("onboarding-004 the disconnected Slack settings entry remains available to a new non-admin", async () => {
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
    isAdmin: false,
  });
  const workspaceId = "T_REVIEW";
  const slackUserId = "U_ANALYST";
  context.mocks.api(
    slackConnectContract.getLinkStatus,
    ({ query, respond }) => {
      expect(query).toMatchObject({ workspaceId, slackUserId });
      return respond(200, {
        isConnected: false,
        isAdmin: false,
        linkStatus: { kind: "connect" },
      });
    },
  );
  await setupPage({
    context,
    path:
      "/settings/slack?" +
      new URLSearchParams({ w: workspaceId, u: slackUserId }),
  });
  await expect(
    screen.findByRole("heading", { name: "Connect to Slack" }),
  ).resolves.toBeVisible();
  expect(location.pathname).toBe("/settings/slack");
});

test("onboarding-005 declining Slack authorization leaves its return notice on Slack settings", async () => {
  incompleteOnboarding();
  mockSlack(context, { isInstalled: false, isConnected: false });
  await setupPage({ context, path: "/settings/slack?error=access_denied" });
  await expect(
    screen.findByText(/Slack authorization was not completed/),
  ).resolves.toBeVisible();
  expect(location.pathname).toBe("/settings/slack");
});

const retiredTaskHash = "c".repeat(64);
const retiredTaskSaved = "Existing coastal briefing";
const retiredTaskNotice = /We couldn’t restore the linked task/;
const retiredTaskPath =
  "/prompt?handoff=" +
  retiredTaskHash +
  "&prompt=Replace+this&model=model-B&template=Document&connector=Gmail&showcase=yes";

function priorDraft() {
  context.mocks.api(composerDraftContract.get, ({ respond }) => {
    return respond(200, textContinuityDraft(retiredTaskSaved));
  });
}

async function keptDraft() {
  await screen.findByText(retiredTaskNotice);
  expect(screen.getAllByText(retiredTaskNotice)).toHaveLength(1);
  const editor = await findComposerEditor();
  await waitFor(() => {
    expect(editor.textContent).toBe(retiredTaskSaved);
  });
  for (const key of [
    "handoff",
    "prompt",
    "model",
    "template",
    "connector",
    "showcase",
  ]) {
    expect(new URL(location.href).searchParams.has(key)).toBeFalsy();
  }
  await fill(editor, retiredTaskSaved + " is editable");
  return editor;
}

test.each([retiredTaskPath, retiredTaskPath.replace("/prompt?", "/?")])(
  "retired-task-link-001 an unavailable prompt clears link options and leaves the member's saved draft editable",
  async (url) => {
    priorDraft();
    await setupPage({ context, path: url });
    await expect(keptDraft()).resolves.toHaveTextContent(
      retiredTaskSaved + " is editable",
    );
  },
);

test("retired-task-link-010 an unavailable task returns an administrator to the ordinary onboarding question", async () => {
  context.mocks.api(onboardingStatusContract.getStatus, ({ respond }) => {
    return respond(200, {
      needsOnboarding: true,
      onboardingComplete: false,
      isAdmin: true,
      hasOrg: false,
    });
  });
  await setupPage({
    context,
    path: "/onboarding?skipOnboarding=true&handoff=" + retiredTaskHash,
  });
  await screen.findByText(retiredTaskNotice);
  expect(screen.getAllByText(retiredTaskNotice)).toHaveLength(1);
  await expect(
    screen.findByText("What kind of work do you do?"),
  ).resolves.toBeInTheDocument();
  expect(new URL(location.href).searchParams.has("handoff")).toBeFalsy();
});

test("retired-task-link-012 the next app opens an unavailable task with the request saved by the first app", async () => {
  const first = createTestRuntime(context);
  const next = createTestRuntime(context);
  context.mocks.data.onboardingStatus({
    needsOnboarding: true,
    onboardingComplete: false,
    isAdmin: true,
  });
  let draft: OnboardingDraftPayload = {
    step: "ready",
    answers: {
      industry: "design",
      experienced: false,
      provider: null,
      startingPromptDraft: "Review the first task",
      startingPromptKey: "edited",
      startingPromptOutput: null,
      recommendationJobId: null,
      recommendationStartedAt: null,
    },
  };
  let rev = crypto.randomUUID();
  const saved = context.mocks.deferred<void>();
  context.mocks.api(onboardingDraftContract.get, ({ respond }) => {
    return respond(200, { draft: { ...draft, revision: rev } });
  });
  context.mocks.api(onboardingDraftContract.save, ({ body, respond }) => {
    draft = { step: body.step, answers: body.answers };
    rev = crypto.randomUUID();
    if (draft.answers.startingPromptDraft === "Keep my onboarding draft") {
      saved.resolve();
    }
    return respond(200, { revision: rev });
  });
  await setupPage({ context: first, path: "/onboarding/ready" });
  await fill(
    await screen.findByLabelText("Your first task"),
    "Keep my onboarding draft",
  );
  await waitFor(() => {
    return expect(saved.settled()).toBeTruthy();
  });
  cleanup();
  first.dispose();

  await setupPage({
    context: next,
    path: "/onboarding?handoff=" + retiredTaskHash,
  });
  await screen.findByText(retiredTaskNotice);
  expect(screen.getAllByText(retiredTaskNotice)).toHaveLength(1);
  expect(location.pathname).toBe("/onboarding/ready");
  await expect(screen.findByLabelText("Your first task")).resolves.toHaveValue(
    "Keep my onboarding draft",
  );
});

function pendingAutomation(title: string, seqId: number) {
  return {
    ...promptEvent({ id: crypto.randomUUID(), seqId, text: title }),
    eventType: "input.automation" as const,
    userMessage: {
      version: 1 as const,
      parts: [
        {
          type: "automation" as const,
          workflowName: "ops",
          automationBrief: title,
        },
      ],
    },
  };
}

test("workflow-queue-001 the transcript and ordered automation queue keep their own messages", async () => {
  const runId = crypto.randomUUID();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 1,
        text: "Start the handover",
      }),
      promptEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 2,
        text: "Include the financials",
      }),
      pendingAutomation("Validate ledger", 3),
      pendingAutomation("Send handover", 4),
    ],
  });
  await setupPage({ context, path: RUN_PATH });
  click(await findAction("button", "2 events waiting"));
  const jobs = await screen.findAllByLabelText("Pending automation event");
  expect(
    jobs.map((el) => {
      return el.textContent;
    }),
  ).toStrictEqual(["Validate ledger", "Send handover"]);
  for (const title of ["Start the handover", "Include the financials"]) {
    await expect(screen.findByText(title)).resolves.toBeVisible();
  }
  for (const name of ["Validate ledger", "Send handover"]) {
    expect(screen.getAllByText(name)).toHaveLength(1);
  }
});

test("workflow-queue-003 skipping the deployment check revokes its own event and keeps the digest", async () => {
  const target = pendingAutomation("Check deployment", 2),
    digest = pendingAutomation("Publish digest", 3);
  const revoked = context.mocks.deferred<string>();
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId: crypto.randomUUID(),
        seqId: 1,
        text: "Start operations",
      }),
      target,
      digest,
    ],
    onRecallEventAppend: (body) => {
      return revoked.resolve(body.revokesEventId);
    },
  });
  await setupPage({ context, path: RUN_PATH });
  click(await findAction("button", "2 events waiting"));
  const label = await screen.findByText("Check deployment");
  const row = label.closest('[role="listitem"]');
  if (!row) {
    throw new Error("Missing pending event");
  }
  click(await findAction("button", "Skip automation event", row));
  await expect(revoked.promise).resolves.toBe(target.id);
  await waitFor(() => {
    return expect(screen.queryByText("Check deployment")).toBeNull();
  });
  expect(screen.getByText("Publish digest")).toBeVisible();
});

test("the compact queue disappears after the last event is skipped", async () => {
  const target = pendingAutomation("Check deployment", 2);
  createChatRunFixtures(context).installRunChat({
    chatEvents: [
      promptEvent({
        id: crypto.randomUUID(),
        runId: crypto.randomUUID(),
        seqId: 1,
        text: "Start operations",
      }),
      target,
    ],
  });
  await setupPage({
    context,
    path: RUN_PATH,
  });
  const toggle = await findAction("button", "1 event waiting");
  expect(toggle).toHaveAttribute("aria-expanded", "false");
  click(toggle);
  await expect(screen.findByText("Check deployment")).resolves.toBeVisible();
  click(await findAction("button", "Skip automation event"));
  await waitFor(() => {
    expect(screen.queryByLabelText("1 event waiting")).toBeNull();
  });
});

test("a cloud project stays visible when reviewing its pending events", async () => {
  const launch = project("Launch");
  const thread = chatListThread(905, "Review rollout", {
    projectId: launch.id,
  });
  await projectEditor(context, [launch], {
    chat: {
      threadId: thread.id,
      chatEvents: [
        promptEvent({
          id: crypto.randomUUID(),
          runId: crypto.randomUUID(),
          seqId: 1,
          text: "Review rollout",
        }),
        pendingAutomation("Verify release", 2),
        pendingAutomation("Send digest", 3),
      ],
    },
    threads: [thread],
    path: "/chats/" + thread.id,
  });
  const toggle = await findAction("button", "2 events waiting");
  click(toggle);
  const composer = toggle.closest("[data-chat-composer]");
  await expect(screen.findByText("Verify release")).resolves.toBeVisible();
  expect(composer).toHaveTextContent("Launch");
  click(toggle);
  expect(toggle).toHaveAttribute("aria-expanded", "false");
});

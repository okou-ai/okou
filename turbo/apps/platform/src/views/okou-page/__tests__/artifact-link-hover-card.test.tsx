// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { test, expect } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  ATTACHMENT_THREAD_ID,
  artifactFile,
  findNamedMenuItem,
  mockAttachmentChat,
  mockMessageArtifactDetails,
} from "./chat-attachment-test-helpers.ts";
import {
  assistantRow,
  attachment,
  serveReference,
} from "./attachment-preview-boundaries.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";

const context = testContext();
const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";

function workspaceAuth(orgId: string) {
  return {
    user: { id: "hover-card-tester", fullName: "Test member" },
    organization: {
      activeOrg: { id: orgId, name: "Test workspace" },
      memberships: [{ id: orgId }],
    },
  };
}

/** `artifactFile` fixtures are 1024 bytes, created 2026-03-10T00:00:01Z. */
function fixtureCreatedAt(): string {
  // Testing Library collapses the narrow space Intl puts before AM/PM.
  return new Intl.DateTimeFormat("en-US", {
    month: "short",
    day: "numeric",
    hour: "numeric",
    minute: "2-digit",
  })
    .format(new Date("2026-03-10T00:00:01Z"))
    .replaceAll(/\s+/gu, " ");
}

function compactSubtitle(format: string): string {
  return `${format} · 1 kB · ${fixtureCreatedAt()}`;
}

async function hoverCardConversation(
  options: NonNullable<Parameters<typeof mockAttachmentChat>[1]>,
  config?: {
    readonly orgId?: string;
    readonly featureSwitches?: Partial<Record<FeatureSwitchKey, boolean>>;
    /** Holds artifact metadata back until it resolves. */
    readonly metadata?: Promise<void>;
  },
) {
  mockAttachmentChat(context, options);
  const metadata = config?.metadata;
  if (metadata) {
    mockMessageArtifactDetails(context, async () => {
      await metadata;
      return options.artifacts ?? [];
    });
  }
  await setupPage({
    context,
    path: "/chats/" + ATTACHMENT_THREAD_ID,
    host: "app.okou.ai",
    auth: workspaceAuth(config?.orgId ?? staffOrgId),
    featureSwitches: config?.featureSwitches,
  });
}

test("artifact-link-hover-card-001 hovering an image link opens an upward card with thumbnail and unified actions", async () => {
  const user = userEvent.setup();
  const clipboard = context.mocks.browser.clipboardWriteText();
  const browser = context.mocks.browser.blobDownload();
  const image = attachment("architecture-diagram.png", "image/png");
  serveReference(context, image);
  await hoverCardConversation({
    chatEvents: [assistantRow("[Architecture diagram](" + image.path + ")")],
    artifacts: [
      artifactFile(image.filename, {
        id: image.id,
        url: image.path,
        contentType: image.contentType,
      }),
    ],
  });

  const link = await findAction("link", "Architecture diagram");
  await user.hover(link);

  const card = await screen.findByTestId("artifact-link-hover-card");
  expect(card.closest('[data-slot="hover-card-content"]')).toHaveAttribute(
    "data-side",
    "top",
  );
  const thumbnail = await within(card).findByTestId(
    "artifact-hover-card-thumbnail",
  );
  await waitFor(() => {
    const src = thumbnail.querySelector("img")?.getAttribute("src");
    expect(src).toContain("/cdn-cgi/image/width=640,height=400,");
    expect(src).toContain(new URL(image.url).pathname);
  });
  // The thumbnail already says "image": the subtitle is format, size and time.
  await expect(
    within(card).findByText(compactSubtitle("PNG")),
  ).resolves.toBeInTheDocument();

  click(await findAction("button", "Copy link", card));
  await waitFor(() => {
    expect(clipboard.writes).toContain("https://app.okou.ai" + image.path);
  });

  click(await findAction("button", "Download artifact", card));
  click(await findNamedMenuItem("Download"));
  await waitFor(() => {
    expect(browser.downloads).toStrictEqual([
      { url: image.url, filename: image.filename, blob: null },
    ]);
  });

  click(thumbnail);
  const sidebar = await screen.findByTestId("artifact-sidebar");
  await waitFor(() => {
    expect(sidebar.querySelector("img")).toHaveAttribute("src", image.url);
  });
});

test("artifact-link-hover-card-002 hovering another link keeps the open sidebar share scope isolated", async () => {
  const user = userEvent.setup();
  const first = attachment("sidebar-notes.md", "text/markdown");
  const second = attachment("roadmap-brief.md", "text/markdown");
  context.mocks.api(
    artifactAccessContract.getVisibility,
    ({ params, respond }) => {
      const file = [first, second].find((candidate) => {
        return candidate.id === params.artifactId;
      });
      if (!file) {
        return respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown artifact" },
        });
      }
      return respond(200, {
        artifactId: file.id,
        kind: "file",
        visibility: file.id === first.id ? "public" : "private",
        ownerUrl: "https://app.okou.ai" + file.path,
        shareUrl:
          file.id === first.id ? "https://a.okou.io/pubsidebar.md" : null,
        shortUrl: null,
        organization: { id: "org_default", name: "Field team" },
      });
    },
  );
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [] });
  });
  serveReference(context, first);
  await hoverCardConversation({
    chatEvents: [
      assistantRow(
        [
          "[Sidebar notes](" + first.path + ")",
          "[Roadmap brief](" + second.path + ")",
        ].join(" and "),
      ),
    ],
    artifacts: [first, second].map((file) => {
      return artifactFile(file.filename, {
        id: file.id,
        url: file.path,
        contentType: file.contentType,
      });
    }),
  });

  // Open the first artifact in the sidebar first.
  click(await findAction("link", "Sidebar notes"));
  const sidebar = await screen.findByTestId("artifact-sidebar");

  // Hover the second link and open its share menu from the hover card.
  const secondLink = await findAction("link", "Roadmap brief");
  await user.hover(secondLink);
  const card = await screen.findByTestId("artifact-link-hover-card");
  expect(
    within(card).queryByTestId("artifact-hover-card-thumbnail"),
  ).toBeNull();
  await expect(
    findAction("button", "Share artifact", card),
  ).resolves.toBeVisible();
  await expect(
    findAction("button", "Download artifact", card),
  ).resolves.toBeVisible();

  // The sidebar's own Share button remains intact after closing the hover card.
  await user.unhover(secondLink);
  await waitFor(() => {
    expect(screen.queryByTestId("artifact-link-hover-card")).toBeNull();
  });
  await expect(
    findAction("button", "Share artifact", sidebar),
  ).resolves.toBeVisible();
});

test("artifact-link-hover-card-003 hovering a ZIP link offers direct download, copy link, and share actions", async () => {
  const user = userEvent.setup();
  const browser = context.mocks.browser.blobDownload();
  const bundle = attachment("release-bundle.zip", "application/zip");
  serveReference(context, bundle);
  await hoverCardConversation({
    chatEvents: [assistantRow("[Release bundle](" + bundle.path + ")")],
    artifacts: [
      artifactFile(bundle.filename, {
        id: bundle.id,
        url: bundle.path,
        contentType: bundle.contentType,
      }),
    ],
  });

  const link = await findAction("link", "Release bundle");
  await user.hover(link);
  const card = await screen.findByTestId("artifact-link-hover-card");
  expect(
    within(card).queryByTestId("artifact-hover-card-thumbnail"),
  ).toBeNull();

  click(await findAction("button", "Download", card));
  await waitFor(() => {
    expect(browser.downloads).toStrictEqual([
      { url: bundle.url, filename: bundle.filename, blob: null },
    ]);
  });
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
});

test("artifact-link-hover-card-005 names the card with the link text until metadata arrives", async () => {
  const user = userEvent.setup();
  const notes = attachment("launch-notes.md", "text/markdown");
  serveReference(context, notes);
  const metadata = context.mocks.deferred<void>();
  await hoverCardConversation(
    {
      chatEvents: [assistantRow("[Launch notes](" + notes.path + ")")],
      artifacts: [
        artifactFile(notes.filename, {
          id: notes.id,
          url: notes.path,
          contentType: notes.contentType,
        }),
      ],
    },
    { metadata: metadata.promise },
  );

  await user.hover(await findAction("link", "Launch notes"));
  const card = await screen.findByTestId("artifact-link-hover-card");
  expect(within(card).getByText("Launch notes")).toBeInTheDocument();
  expect(
    within(card).getByTestId("artifact-hover-card-subtitle-pending"),
  ).toBeInTheDocument();

  metadata.resolve();
  await expect(
    within(card).findByText(notes.filename),
  ).resolves.toBeInTheDocument();
  expect(within(card).getByText(compactSubtitle("MD"))).toBeInTheDocument();
  expect(
    within(card).queryByTestId("artifact-hover-card-subtitle-pending"),
  ).toBeNull();
});

test("artifact-link-hover-card-006 a site's subtitle is its update time", async () => {
  const user = userEvent.setup();
  const site = attachment("private-site.html", "text/html");
  serveReference(context, site);
  await hoverCardConversation({
    chatEvents: [assistantRow("[Private publication](" + site.path + ")")],
    artifacts: [
      artifactFile(site.filename, {
        id: site.id,
        url: site.path,
        artifactKind: "hosted-site",
        contentType: site.contentType,
      }),
    ],
  });

  await user.hover(await findAction("link", "Private publication"));
  const card = await screen.findByTestId("artifact-link-hover-card");
  await expect(
    within(card).findByText(`Updated at ${fixtureCreatedAt()}`),
  ).resolves.toBeInTheDocument();
});

test.each([
  {
    workspace: "staff with the switch disabled",
    orgId: staffOrgId,
    featureSwitches: { [FeatureSwitchKey.ArtifactLinkHoverCard]: false },
  },
  {
    workspace: "non-staff by default",
    orgId: "org_customer",
    featureSwitches: undefined,
  },
  {
    workspace: "non-staff with an override",
    orgId: "org_customer",
    featureSwitches: { [FeatureSwitchKey.ArtifactLinkHoverCard]: true },
  },
])(
  "artifact-link-hover-card-004 preserves plain link behavior for $workspace",
  async ({ orgId, featureSwitches }) => {
    const user = userEvent.setup();
    const image = attachment("architecture-diagram.png", "image/png");
    serveReference(context, image);
    await hoverCardConversation(
      {
        chatEvents: [
          assistantRow("[Architecture diagram](" + image.path + ")"),
        ],
        artifacts: [
          artifactFile(image.filename, {
            id: image.id,
            url: image.path,
            contentType: image.contentType,
          }),
        ],
      },
      { orgId, featureSwitches },
    );

    const link = await findAction("link", "Architecture diagram");
    expect(link).not.toHaveAttribute("data-slot", "hover-card-trigger");

    await user.hover(link);
    expect(screen.queryByTestId("artifact-link-hover-card")).toBeNull();
    expect(
      document.querySelector('[data-slot="hover-card-content"]'),
    ).toBeNull();

    click(link);
    const sidebar = await screen.findByTestId("artifact-sidebar");
    await waitFor(() => {
      expect(sidebar.querySelector("img")).toHaveAttribute("src", image.url);
    });
    expect(screen.queryByTestId("artifact-link-hover-card")).toBeNull();
  },
);

// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { queryFastControl } from "../../okou-page/__tests__/chat-message-experience-test-helpers.ts";
import { act, screen, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { openSharing, stable, temporary } from "./site-access-fixtures.ts";
import { posthog } from "posthog-js/dist/module.slim";

const context = testContext();

const publicChoice = "Anyone";
const privateChoice = "Invited people";
const orgChoice = "Workspace";

function chooseAudience(trigger: HTMLElement, name: string) {
  click(trigger);
  click(screen.getByRole("option", { name }));
}

async function preview(url: string) {
  await waitFor(() => {
    return expect(document.querySelector("iframe")?.src).toBe(url);
  });
}
test("hosted-site-sharing-026 The sidebar retains the private owner preview across audience changes and copies the permanent address", async () => {
  const { button, menu, clipboard } = await openSharing(context, {
    audience: "private",
  });
  await preview(temporary);
  const trigger = await menu.findByRole("combobox", { name: "Who can access" });
  for (const name of [orgChoice, publicChoice, privateChoice]) {
    chooseAudience(trigger, name);
    await waitFor(() => {
      return expect(trigger).toHaveTextContent(name);
    });
    await preview(temporary);
  }
  const copy = await button("Copy link");
  expect(copy).toBeEnabled();
  click(copy);
  await button("Copied");
  expect(clipboard.writes).toStrictEqual([stable]);
});
test.each(["private", "public"] as const)(
  "hosted-site-sharing-027 An owner who opens a %s site can still share and copy after changing its audience",
  async (initial) => {
    const { button, menu, clipboard } = await openSharing(context, {
      audience: initial,
      preserveTemporaryPreview: true,
    });
    await preview(temporary);
    const trigger = await menu.findByRole("combobox", {
      name: "Who can access",
    });
    expect(trigger).toHaveTextContent(
      initial === "public" ? publicChoice : privateChoice,
    );
    const nextChoice = initial === "public" ? privateChoice : publicChoice;
    chooseAudience(trigger, nextChoice);
    await waitFor(() => {
      return expect(trigger).toHaveTextContent(nextChoice);
    });
    expect(queryFastControl("button", "Share artifact")).toHaveAttribute(
      "aria-expanded",
      "true",
    );
    await preview(temporary);
    const copy = await button("Copy link");
    expect(copy).toBeEnabled();
    click(copy);
    await button("Copied");
    expect(clipboard.writes).toStrictEqual([stable]);
  },
);

test("An artifact:changed refresh keeps the website preview and open Share popover rendered while reloading", async () => {
  let detailReads = 0;
  let previewReads = 0;
  const detailStarted = context.mocks.deferred<void>();
  const releaseDetail = context.mocks.deferred<void>();
  const previewStarted = context.mocks.deferred<void>();
  const releasePreview = context.mocks.deferred<void>();
  const { artifactId, dialog, menu } = await openSharing(context, {
    audience: "private",
    beforeDetailRead: async () => {
      detailReads += 1;
      if (detailReads === 2) {
        detailStarted.resolve();
        await releaseDetail.promise;
      }
    },
    beforePreviewRead: async () => {
      previewReads += 1;
      if (previewReads === 2) {
        previewStarted.resolve();
        await releasePreview.promise;
      }
    },
  });
  await preview(temporary);

  await act(() => {
    context.mocks.ably.trigger("artifact:changed", { artifactId });
  });
  await detailStarted.promise;
  expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
    "src",
    temporary,
  );
  expect(dialog).toBeInTheDocument();
  expect(queryFastControl("button", "Share artifact")).toHaveAttribute(
    "aria-expanded",
    "true",
  );
  expect(
    menu.getByRole("combobox", { name: "Who can access" }),
  ).toHaveTextContent(privateChoice);

  releaseDetail.resolve();
  await previewStarted.promise;
  expect(screen.getByTestId("artifact-sidebar-body-html")).toHaveAttribute(
    "src",
    temporary,
  );
  expect(dialog).toBeInTheDocument();
  expect(queryFastControl("button", "Share artifact")).toHaveAttribute(
    "aria-expanded",
    "true",
  );
  expect(
    menu.getByRole("combobox", { name: "Who can access" }),
  ).toHaveTextContent(privateChoice);

  releasePreview.resolve();
  await preview(temporary);
  expect(dialog).toBeInTheDocument();
});

test("Share stays visible and disabled until the private audience is known", async () => {
  const release = context.mocks.deferred<void>();
  const opening = openSharing(context, {
    audience: "private",
    visibilityRead: release.promise,
  });
  await screen.findByTestId("artifact-sidebar");
  expect(screen.queryByRole("dialog", { name: "Share artifact" })).toBeNull();
  const share = queryFastControl("button", "Share artifact");
  expect(share).toBeVisible();
  expect(share).toBeDisabled();
  release.resolve();
  const { menu } = await opening;
  await expect(
    menu.findByRole("combobox", { name: "Who can access" }),
  ).resolves.toHaveTextContent(privateChoice);
});
test("hosted-site-sharing-034 Forbidden permission settings disable every audience while keeping Copy available", async () => {
  const { button, menu } = await openSharing(context, { denyVisibility: true });
  await menu.findByText("Unable to load permissions");
  const audience = menu.getByRole("combobox", { name: "Who can access" });
  expect(audience).toBeDisabled();
  await expect(button("Copy link")).resolves.toBeEnabled();
});
test("hosted-site-sharing-035 A conflicting private edit preserves the confirmed public audience", async () => {
  const { menu, moveToOrg } = await openSharing(context);
  const trigger = await menu.findByRole("combobox", { name: "Who can access" });
  expect(trigger).toHaveTextContent(publicChoice);
  moveToOrg();
  chooseAudience(trigger, privateChoice);
  await screen.findByText("Another editor changed the audience");
  await waitFor(() => {
    return expect(trigger).toHaveTextContent(publicChoice);
  });
});
test("hosted-site-sharing-040 Three rapid choices finish on Invited people after the pending save settles", async () => {
  const held = context.mocks.deferred<void>(),
    release = context.mocks.deferred<void>();
  const { button, menu } = await openSharing(context, {
    audience: "private",
    beforeWrite: async (choice) => {
      if (choice === "organization") {
        held.resolve();
        await release.promise;
      }
    },
  });
  const trigger = await menu.findByRole("combobox", { name: "Who can access" });
  expect(trigger).toHaveTextContent(privateChoice);
  chooseAudience(trigger, orgChoice);
  await held.promise;
  expect(trigger).toHaveAttribute("aria-busy", "true");
  chooseAudience(trigger, publicChoice);
  chooseAudience(trigger, privateChoice);
  release.resolve();
  await waitFor(() => {
    return expect(trigger).toHaveAttribute("aria-busy", "false");
  });
  expect(trigger).toHaveTextContent(privateChoice);
  await expect(button("Copy link")).resolves.toBeEnabled();
});

const confirmed = {
  name: "artifact_action_clicked",
  properties: {
    action: "banner_share",
    surface: "sidebar",
    target: "hosted_site",
    show_banner: true,
  },
} as const;
test("hosted-site-sharing-004 A free workspace keeps its banner when hiding it opens the plan chooser", async () => {
  const site = await openSharing(context, { free: true });
  const banner = await site.menu.findByRole("switch", {
    name: "Show Okou banner",
  });
  expect(banner).toBeChecked();
  click(banner);
  await expect(
    screen.findByRole("dialog", { name: "Choose a plan" }),
  ).resolves.toBeVisible();
  expect(banner).toBeChecked();
  expect(site.banner()).toBeTruthy();
});
test("hosted-site-sharing-014 The clipboard gets the public site and analytics retains an unknown banner preference", async () => {
  const { button, menu, clipboard, analytics } = await openSharing(context, {
    denyBanner: true,
  });
  await menu.findByText("Unable to load banner settings");
  expect(menu.queryByRole("switch")).toBeNull();
  click(await button("Copy link"));
  await button("Copied");
  expect(clipboard.writes).toStrictEqual([stable]);
  expect(analytics.events).toContainEqual(
    expect.objectContaining({
      ...confirmed,
      properties: { ...confirmed.properties, show_banner: "unknown" },
    }),
  );
  expect(menu.getByText("Unable to load banner settings")).toBeVisible();
});
test("hosted-site-sharing-018 A denied clipboard write reports failure and records the confirmed banner preference", async () => {
  const { button, menu, analytics } = await openSharing(context);
  await expect(menu.findByRole("switch")).resolves.toBeChecked();
  vi.mocked(navigator.clipboard.writeText).mockRejectedValue(
    new Error("Clipboard denied"),
  );
  const copy = await button("Copy link");
  click(copy);
  await expect(screen.findByText("Failed to copy link")).resolves.toBeVisible();
  expect(copy).toBeEnabled();
  expect(analytics.events).toContainEqual(expect.objectContaining(confirmed));
});
test("hosted-site-sharing-019 Copy confirmation survives a failing analytics SDK", async () => {
  const { button, clipboard } = await openSharing(context);
  const error = new Error("Analytics temporarily unavailable");
  const attempted = context.mocks.deferred<void>();
  vi.mocked(posthog.capture).mockImplementation((event) => {
    if (event === "artifact_action_clicked") {
      attempted.resolve();
      throw error;
    }
    return undefined;
  });
  const report = (event: ErrorEvent) => {
    if (event.error === error) {
      event.preventDefault();
    }
  };
  window.addEventListener("error", report);
  try {
    click(await button("Copy link"));
    await attempted.promise;
    await expect(button("Copied")).resolves.toBeVisible();
    expect(clipboard.writes).toStrictEqual([stable]);
  } finally {
    window.removeEventListener("error", report);
  }
});
test("hosted-site-sharing-024 A conflicting banner edit keeps the confirmed on preference for the next copy", async () => {
  const { button, menu, clipboard, analytics, replaceBannerRevision } =
    await openSharing(context);
  const toggle = await menu.findByRole("switch");
  expect(toggle).toBeChecked();
  replaceBannerRevision();
  click(toggle);
  await screen.findByText("Another editor changed the banner");
  await waitFor(() => {
    return expect(toggle).toBeEnabled();
  });
  expect(toggle).toBeChecked();
  click(await button("Copy link"));
  await button("Copied");
  expect(clipboard.writes).toStrictEqual([stable]);
  expect(analytics.events).toContainEqual(expect.objectContaining(confirmed));
});

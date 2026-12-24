import {
  artifactAccessContract,
  type ArtifactUserShareEntry,
  type ArtifactEmailInvitation,
  type ArtifactVisibilityResponse,
  type ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";

import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { getButtonByName } from "./artifact-catalog-test-helpers.ts";

const context = testContext();
const host = "app.okou.ai";
const path = "/artifacts/coast025ab.png";
const ownerUrl = "https://app.okou.ai/artifacts/owner025ab.png";

const fileId = "55000000-0000-4000-8000-000000000025";

function permissions(
  visibility: ArtifactVisibilityValue,
): ArtifactVisibilityResponse {
  const sharedUrl =
    visibility === "public" ? "https://a.okou.io/short025ab.png" : null;
  return {
    artifactId: fileId,
    kind: "file",
    visibility,
    audienceRole: "viewer",
    ownerUrl,
    shareUrl: sharedUrl,
    shortUrl: sharedUrl,
    organization: { id: "acme", name: "Acme" },
  };
}

async function openOwnerMenu(audience: "private" | "public") {
  const file = "https://media.example.test/coast.png";
  context.mocks.api(artifactReferencesContract.resolve, ({ respond }) => {
    return respond(200, {
      url: file,
      downloadUrl: file,
      filename: "Coast.png",
      contentType: "image/png",
      expiresAt: "2099-01-01T00:00:00Z",
      artifactId: fileId,
      target: { kind: "file", id: fileId },
    });
  });
  context.mocks.api(artifactAccessContract.getVisibility, ({ respond }) => {
    return respond(200, permissions(audience));
  });
  await setupPage({
    context,
    host,
    path,
  });
  await expect(
    screen.findByRole("heading", { name: "Coast.png" }),
  ).resolves.toBeInTheDocument();
  click(getButtonByName("Share"));
  return await screen.findByRole("combobox", { name: "Who can access" });
}

function chooseAudience(trigger: HTMLElement, name: string) {
  click(trigger);
  click(screen.getByRole("option", { name }));
}

test("artifact-sharing-001 explains the three audiences to the private file owner", async () => {
  const trigger = await openOwnerMenu("private");
  expect(trigger).toHaveTextContent("Invited people");
  click(trigger);
  for (const [name, description, selected] of [
    ["Invited people", "Only you and invited people", "true"],
    ["Workspace", "Acme members and invited people", "false"],
    ["Anyone", "Anyone with the link", "false"],
  ] as const) {
    const choice = screen.getByRole("option", { name });
    expect(choice).toHaveAccessibleDescription(description);
    expect(choice).toHaveAttribute("aria-selected", selected);
  }
  click(screen.getByRole("option", { name: "Invited people" }));
  expect(getButtonByName("Invitation role")).toHaveTextContent("Can view");
  expect(getButtonByName("Copy link")).toBeEnabled();
});

test("artifact-sharing-004 copies the permission response's canonical owner address", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  await openOwnerMenu("public");
  click(getButtonByName("Copy link"));
  await waitFor(() => {
    return expect(clipboard.writes).toStrictEqual([ownerUrl]);
  });
});

test("artifact-sharing-007 returns to the full artifact link after the visitor explicitly chooses sign-in", async () => {
  const navigation = context.mocks.browser.locationAssign();
  const route =
    path +
    "?redirect_url=" +
    encodeURIComponent("https://outside.example.test/other") +
    "#coast";
  context.mocks.api(artifactReferencesContract.publicUrl, ({ respond }) => {
    return respond(404, {
      error: { code: "NOT_FOUND", message: "No public file" },
    });
  });
  await setupPage({ context, path: route, auth: null, host });
  await expect(
    screen.findByRole("heading", { name: "You can’t view this artifact" }),
  ).resolves.toBeInTheDocument();
  expect(navigation.calls).toStrictEqual([]);
  click(getButtonByName("Sign in"));
  await waitFor(() => {
    const destination = new URL(navigation.calls[0] ?? "", location.href);
    expect(destination.origin + destination.pathname).toBe(
      "https://" + host + "/sign-in",
    );
    expect(
      new URLSearchParams(destination.hash.split("?")[1]).get("redirect_url"),
    ).toBe("https://" + host + route);
  });
});

test("artifact-sharing-002 The owner copies the canonical link across all audiences", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const amendments: ArtifactVisibilityValue[] = [];
  context.mocks.api(
    artifactAccessContract.updateVisibility,
    ({ body, respond }) => {
      amendments.push(body.visibility);
      return respond(200, permissions(body.visibility));
    },
  );
  const trigger = await openOwnerMenu("private");
  await expect(
    screen.findByRole("combobox", { name: "Share with people" }),
  ).resolves.toBeVisible();
  expect(screen.queryByRole("textbox")).toBeNull();
  const labels = ["Workspace", "Anyone", "Invited people"];
  for (const [index, label] of labels.entries()) {
    chooseAudience(trigger, label);
    await waitFor(() => {
      return expect(amendments).toHaveLength(index + 1);
    });
    await waitFor(() => {
      return expect(trigger).toHaveTextContent(label);
    });
    click(getButtonByName("Copy link"));
    await waitFor(() => {
      return expect(clipboard.writes[index]).toBe(ownerUrl);
    });
  }
  expect(amendments).toStrictEqual(["organization", "public", "private"]);
});

test("an owner can paste an address, choose the invitation role and manage the resulting grant", async () => {
  const account = {
    userId: "sam",
    name: "Sam Chen",
    email: "sam@example.test",
  };
  let shares: ArtifactUserShareEntry[] = [];
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [account] });
    },
  );
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares, invitations: [] });
  });
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    expect(body).toStrictEqual({ userId: account.userId, role: "editor" });
    const share = { ...account, role: "editor" as const };
    shares = [share];
    return respond(200, { share });
  });
  context.mocks.api(
    artifactAccessContract.removeShare,
    ({ params, respond }) => {
      shares = [];
      return respond(200, { removed: params.userId });
    },
  );
  await openOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const role = getButtonByName("Invitation role");
  const user = userEvent.setup();
  input.focus();
  await user.paste(account.email);
  await screen.findByText(account.name);
  role.focus();
  await user.keyboard("{Enter}");
  const invitation = within(
    await screen.findByRole("menu", { name: "Invitation role" }),
  );
  expect(invitation.getByText("Can view")).toBeChecked();
  click(invitation.getByText("Can edit"));
  expect(input).toHaveValue(account.email);
  expect(role).toHaveTextContent("Can edit");
  click(getButtonByName("Invite"));
  const member = await screen.findByLabelText(account.email);
  expect(member).toHaveTextContent("Can edit");
  click(member);
  const access = within(
    await screen.findByRole("menu", { name: account.email }),
  );
  expect(access.getByText("Can edit")).toBeChecked();
  click(access.getByText("Remove access"));
  await waitFor(() => {
    expect(screen.queryByText(account.email)).not.toBeInTheDocument();
  });
});

test("Retrying an invitation keeps the editor role until the invitation succeeds", async () => {
  const email = "editor@example.test";
  let limited = true;
  let invitations: ArtifactEmailInvitation[] = [];
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations });
  });
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [] });
    },
  );
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    if (limited) {
      return respond(429, {
        error: { code: "RATE_LIMITED", message: "Try inviting again later" },
      });
    }
    expect(body).toStrictEqual({ email, role: "editor" });
    const invitation: ArtifactEmailInvitation = {
      invitationId: crypto.randomUUID(),
      email,
      role: "editor",
    };
    invitations = [invitation];
    return respond(202, { invitation });
  });

  await openOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const role = getButtonByName("Invitation role");
  const user = userEvent.setup();
  input.focus();
  await user.paste(email);
  await user.click(role);
  const menu = await screen.findByRole("menu", { name: "Invitation role" });
  click(within(menu).getByText("Can edit"));
  const invite = getButtonByName("Invite");
  click(invite);
  await screen.findByText("Could not update sharing. Try again shortly.");
  expect(input).toHaveValue(email);
  expect(role).toHaveTextContent("Can edit");
  expect(invite).toBeEnabled();

  limited = false;
  click(invite);
  await expect(screen.findByLabelText(email)).resolves.toHaveTextContent(
    "Can edit",
  );
  expect(input).toHaveValue("");
  expect(role).toHaveTextContent("Can view");
});

test("public links have one role and switching back restores the invitation controls", async () => {
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, {
      invitations: [],
      shares: [
        { userId: "invitee", email: "invitee@example.test", role: "editor" },
      ],
    });
  });
  const changes: unknown[] = [];
  context.mocks.api(
    artifactAccessContract.updateVisibility,
    ({ body, respond }) => {
      changes.push(body);
      return respond(200, {
        ...permissions(body.visibility),
        audienceRole: body.audienceRole ?? "viewer",
      });
    },
  );
  const trigger = await openOwnerMenu("private");
  const inviteRole = await screen.findByLabelText("Invitation role");
  const recipient = screen.getByLabelText("Share with people");
  expect(recipient).toBeVisible();
  expect(
    recipient.closest('[data-slot="command-input-wrapper"]'),
  ).toContainElement(inviteRole);
  await expect(
    screen.findByLabelText("invitee@example.test"),
  ).resolves.toHaveTextContent("Can edit");
  chooseAudience(trigger, "Workspace");
  await waitFor(() => {
    expect(trigger).toHaveAccessibleDescription(
      "Acme members and invited people",
    );
  });
  expect(
    screen.getByLabelText("Workspace", {
      selector: 'button:not([role="combobox"])',
    }),
  ).toHaveTextContent("Can view");
  expect(inviteRole).toBeVisible();
  chooseAudience(trigger, "Anyone");
  const publicRole = await screen.findByLabelText("Anyone", {
    selector: 'button:not([role="combobox"])',
  });
  expect(publicRole).toHaveTextContent("Can view");
  expect(trigger).toHaveAccessibleDescription("Anyone with the link");
  expect(screen.queryByLabelText("Invitation role")).toBeNull();
  expect(screen.queryByText("invitee@example.test")).toBeNull();
  click(publicRole);
  const publicMenu = within(
    await screen.findByRole("menu", { name: "Anyone" }),
  );
  click(publicMenu.getByText("Can edit"));
  await waitFor(() => {
    return expect(changes).toContainEqual({
      visibility: "public",
      audienceRole: "editor",
      expectedVisibility: "public",
    });
  });
  chooseAudience(trigger, "Invited people");
  await expect(
    screen.findByLabelText("invitee@example.test"),
  ).resolves.toHaveTextContent("Can edit");
});

test("an owner can invite an external email and manage its pending invitation", async () => {
  const invitation: ArtifactEmailInvitation = {
    invitationId: "55000000-0000-4000-8000-000000000778",
    email: "external@example.test",
    role: "viewer",
  };
  let invitations: ArtifactEmailInvitation[] = [];
  context.mocks.api(
    artifactAccessContract.searchShareAccounts,
    ({ respond }) => {
      return respond(200, { accounts: [] });
    },
  );
  context.mocks.api(artifactAccessContract.listShares, ({ respond }) => {
    return respond(200, { shares: [], invitations });
  });
  context.mocks.api(artifactAccessContract.addShare, ({ body, respond }) => {
    expect(body).toStrictEqual({ email: invitation.email, role: "viewer" });
    invitations = [invitation];
    return respond(202, { invitation });
  });
  context.mocks.api(
    artifactAccessContract.updateInvitationRole,
    ({ params, body, respond }) => {
      expect(params.invitationId).toBe(invitation.invitationId);
      invitations = [{ ...invitation, role: body.role }];
      return respond(200, { role: body.role });
    },
  );
  context.mocks.api(
    artifactAccessContract.removeInvitation,
    ({ params, respond }) => {
      invitations = [];
      return respond(200, { removed: params.invitationId });
    },
  );
  await openOwnerMenu("private");
  const input = await screen.findByLabelText("Share with people");
  const user = userEvent.setup();
  input.focus();
  await user.paste(invitation.email);
  await user.keyboard("{Enter}");
  const recipient = await screen.findByLabelText(invitation.email);
  expect(recipient).toHaveTextContent("Can view");
  expect(screen.getByText("Invitation pending")).toBeInTheDocument();
  click(recipient);
  click(
    within(
      await screen.findByRole("menu", { name: invitation.email }),
    ).getByText("Can edit"),
  );
  await waitFor(() => {
    return expect(recipient).toHaveTextContent("Can edit");
  });
  click(recipient);
  click(
    within(
      await screen.findByRole("menu", { name: invitation.email }),
    ).getByText("Remove access"),
  );
  await waitFor(() => {
    return expect(screen.queryByText(invitation.email)).not.toBeInTheDocument();
  });
});

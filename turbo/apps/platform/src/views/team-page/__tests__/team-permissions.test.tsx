import { orgContract } from "@okouai/api-contracts/contracts/org-routes";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { mockNow } from "../../../lib/time.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { permissionMetadataFixture } from "./team-page-test-helpers.ts";
import {
  memberPolicies,
  policyTime,
  expiresInHours,
} from "./member-policy-fixture.ts";
import {
  mockConnectorPermissionRules,
  openConnectorPermissions,
  showPermissionsDialog,
  permissionRow,
  allowDuration,
  policyButton,
  chooseAllowDuration,
  dialogAction,
  otherEndpoints,
  expandPermissionGroup,
} from "./permission-editor-test-helpers.ts";

const context = testContext();

const annotation = "annotations|create";

test.each([
  {
    id: "team-permissions-001",
    initial: "deny",
    duration: "24h",
    label: "Allow for 24h",
  },
  {
    id: "team-permissions-006",
    initial: "allow",
    duration: "always",
    label: "Allow always",
  },
] as const)(
  "$id applying an Axiom duration changes only the annotation rule",
  async ({ initial, duration, label }) => {
    mockNow(new Date(policyTime), context.signal);
    const others =
      initial === "deny"
        ? []
        : [
            {
              permission: "datasets|read",
              action: "allow" as const,
              expiresAt: expiresInHours(48),
            },
            {
              permission: "retired|write",
              action: "deny" as const,
              expiresAt: null,
            },
            {
              permission: "expired|read",
              action: "allow" as const,
              expiresAt: expiresInHours(-24),
            },
          ];
    const data = memberPolicies(
      context,
      permissionMetadataFixture("axiom", "Axiom", [
        annotation,
        "datasets|read",
      ]),
      [
        {
          permission: annotation,
          action: initial,
          expiresAt: initial === "allow" ? expiresInHours(1) : null,
        },
        ...others,
      ],
    );
    const dialog = await openConnectorPermissions(context, "Axiom");
    const row = permissionRow(dialog, annotation);
    expect(
      policyButton(row, initial === "deny" ? "Deny" : "Allow"),
    ).toHaveAttribute("aria-pressed", "true");
    expect(allowDuration(row, annotation)?.textContent ?? null).toBe(
      initial === "allow" ? "1 hour" : null,
    );
    if (initial === "deny") {
      click(policyButton(row, "Allow"));
    }
    await chooseAllowDuration(row, annotation, label);
    click(dialogAction(dialog, "Apply"));
    await waitFor(() => {
      return expect(screen.queryByRole("dialog")).toBeNull();
    });
    expect(data.changes).toStrictEqual([
      {
        target: { kind: "builtin", connectorSlug: "axiom" },
        mode: "patch",
        grants: [
          { permission: annotation, action: "allow", expiresIn: duration },
        ],
      },
    ]);
    const savedDialog = await showPermissionsDialog("Axiom");
    expect(
      allowDuration(permissionRow(savedDialog, annotation), annotation),
    ).toHaveTextContent(duration === "24h" ? "24 hours" : "Always");
    expect([...data.saved.values()]).toStrictEqual([
      {
        permission: annotation,
        action: "allow",
        expiresAt: duration === "always" ? null : expiresInHours(24),
      },
      ...others,
    ]);
  },
);

test("team-permissions-008 restoring unknown Cloudflare endpoints returns to their own deny default", async () => {
  const metadata = permissionMetadataFixture(
    "cloudflare",
    "Cloudflare",
    ["zones.read"],
    { permissionDefault: "allow", unknownPolicy: "deny" },
  );
  mockConnectorPermissionRules(context, metadata, []);
  const dialog = await openConnectorPermissions(context, "Cloudflare");
  const known = policyButton(permissionRow(dialog, "zones.read"), "Allow");
  const endpoints = otherEndpoints(dialog);
  const allow = policyButton(endpoints, "Allow");
  const deny = policyButton(endpoints, "Deny");
  const restore = dialogAction(dialog, "Restore");
  expect(known).toHaveAttribute("aria-pressed", "true");
  expect(restore).toBeDisabled();
  expect(allow).toHaveAttribute("aria-pressed", "false");
  expect(deny).toHaveAttribute("aria-pressed", "true");
  click(allow);
  expect(restore).toBeEnabled();
  expect(allow).toHaveAttribute("aria-pressed", "true");
  expect(known).toHaveAttribute("aria-pressed", "true");
  click(restore);
  expect(restore).toBeDisabled();
  expect(deny).toHaveAttribute("aria-pressed", "true");
  expect(allow).toHaveAttribute("aria-pressed", "false");
  expect(known).toHaveAttribute("aria-pressed", "true");
});

test.each([
  { id: "permission-editor-002", action: "deny" },
  { id: "permission-editor-003", action: "allow" },
] as const)(
  "$id changing one saved Slack rule preserves the other seven-day grants",
  async ({ action }) => {
    mockNow(new Date(policyTime), context.signal);
    const names = ["bookmarks:read", "channels:list", "channels:read"];
    const original = names.map((permission) => {
      return {
        permission,
        action: "allow" as const,
        expiresAt: expiresInHours(168),
      };
    });
    const data = memberPolicies(
      context,
      permissionMetadataFixture("slack", "Slack", names, {
        categories: Object.fromEntries(
          names.map((name) => {
            return [name, "Read"];
          }),
        ),
        displayOrder: ["Read"],
      }),
      original,
    );
    const dialog = await openConnectorPermissions(context, "Slack");
    expandPermissionGroup(dialog, "Read", 3);
    const bookmarks = permissionRow(dialog, "bookmarks:read");
    expect(allowDuration(bookmarks, "bookmarks:read")).toHaveTextContent(
      "7 days",
    );
    if (action === "allow") {
      await chooseAllowDuration(bookmarks, "bookmarks:read", "Allow always");
    } else {
      click(policyButton(bookmarks, "Deny"));
    }
    expect(
      policyButton(bookmarks, action === "allow" ? "Allow" : "Deny"),
    ).toHaveAttribute("aria-pressed", "true");
    expect(
      allowDuration(bookmarks, "bookmarks:read")?.textContent ?? null,
    ).toBe(action === "allow" ? "Always" : null);
    expect(
      allowDuration(permissionRow(dialog, "channels:list"), "channels:list"),
    ).toHaveTextContent("7 days");
    click(dialogAction(dialog, "Apply"));
    await waitFor(() => {
      return expect(screen.queryByRole("dialog")).toBeNull();
    });
    expect(data.changes).toStrictEqual([
      {
        target: { kind: "builtin", connectorSlug: "slack" },
        mode: "patch",
        grants: [
          {
            permission: "bookmarks:read",
            action,
            ...(action === "allow" ? { expiresIn: "always" } : {}),
          },
        ],
      },
    ]);
    const reread = await showPermissionsDialog("Slack");
    expandPermissionGroup(reread, "Read", 3);
    expect(
      policyButton(
        permissionRow(reread, "bookmarks:read"),
        action === "allow" ? "Allow" : "Deny",
      ),
    ).toHaveAttribute("aria-pressed", "true");
    expect(
      allowDuration(permissionRow(reread, "channels:list"), "channels:list"),
    ).toHaveTextContent("7 days");
    expect([...data.saved.values()]).toStrictEqual([
      { permission: "bookmarks:read", action, expiresAt: null },
      ...original.slice(1),
    ]);
  },
);

test("tool grants use the HTTP editor duration for groups and individual tools", async () => {
  const metadata = {
    ...permissionMetadataFixture(
      "gmail",
      "Gmail",
      ["trash_message", "create_filter"],
      {
        categories: { trash_message: "Write", create_filter: "Write" },
        displayOrder: ["Write"],
      },
    ),
    permissionType: "tool" as const,
  };
  const data = memberPolicies(context, metadata, []);
  const dialog = await openConnectorPermissions(context, "Gmail");
  expandPermissionGroup(dialog, "Write", 2);
  const trash = permissionRow(dialog, "trash_message");
  click(policyButton(trash, "Allow"));
  click(policyButton(permissionRow(dialog, "create_filter"), "Allow"));
  expect(allowDuration(dialog, "Write")).toHaveTextContent("Always");
  await chooseAllowDuration(dialog, "Write", "Allow for 1h");
  expect(allowDuration(dialog, "Write")).toHaveTextContent("1h");
  await chooseAllowDuration(dialog, "Write", "Allow always");
  await chooseAllowDuration(trash, "trash_message", "Allow for 7d");
  await chooseAllowDuration(trash, "trash_message", "Allow always");
  expect(allowDuration(dialog, "Write")).toHaveTextContent("Always");
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(data.changes).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      permissionType: "tool",
      mode: "patch",
      grants: [
        { permission: "trash_message", action: "allow", expiresIn: "always" },
        { permission: "create_filter", action: "allow", expiresIn: "always" },
      ],
    },
  ]);
});

test("a filtered tool reset replaces all grants, including the hidden personal entry", async () => {
  const metadata = {
    ...permissionMetadataFixture("gmail", "Gmail", [
      "trash_message",
      "create_filter",
    ]),
    permissionType: "tool" as const,
  };
  const applied = mockConnectorPermissionRules(context, metadata, [
    { permission: "create_filter", action: "allow", expiresAt: null },
  ]);
  let preflights = 0;
  context.mocks.api(orgContract.reverification, ({ respond }) => {
    preflights++;
    return respond(200, { enabled: false, required: false });
  });
  const dialog = await openConnectorPermissions(context, "Gmail");
  expect(within(dialog).queryByText("Other endpoints")).toBeNull();
  await fill(within(dialog).getByRole("textbox"), "trash_message");
  expect(within(dialog).queryByText("create_filter")).toBeNull();
  click(dialogAction(dialog, "Restore"));
  const trash = permissionRow(dialog, "trash_message");
  click(policyButton(trash, "Allow"));
  expect(allowDuration(trash, "trash_message")).toHaveTextContent("Always");
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(preflights).toBe(1);
  expect(applied).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      permissionType: "tool",
      mode: "replace",
      grants: [{ permission: "trash_message", action: "allow" }],
    },
  ]);
});

test("restoring Cloudflare rules and editing them replaces old grants with only the new exceptions", async () => {
  mockNow(new Date(policyTime), context.signal);
  const metadata = permissionMetadataFixture(
    "cloudflare",
    "Cloudflare",
    ["zones.read", "zones.edit"],
    { permissionDefault: "allow", unknownPolicy: "deny" },
  );
  const applied = mockConnectorPermissionRules(context, metadata, [
    { permission: "zones.edit", action: "deny", expiresAt: null },
    { permission: "__unknown__", action: "allow", expiresAt: null },
  ]);
  const dialog = await openConnectorPermissions(context, "Cloudflare");
  click(dialogAction(dialog, "Restore"));
  const edit = permissionRow(dialog, "zones.edit");
  expect(policyButton(edit, "Allow")).toHaveAttribute("aria-pressed", "true");
  expect(policyButton(otherEndpoints(dialog), "Deny")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  click(policyButton(edit, "Deny"));
  await chooseAllowDuration(
    permissionRow(dialog, "zones.read"),
    "zones.read",
    "Allow for 1h",
  );
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(applied).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: "cloudflare" },
      mode: "replace",
      grants: [
        { permission: "zones.edit", action: "deny" },
        { permission: "zones.read", action: "allow", expiresIn: "1h" },
      ],
    },
  ]);
});

test("Apply turns off when edits after Restore recreate all saved connector rules", async () => {
  const metadata = permissionMetadataFixture(
    "cloudflare",
    "Cloudflare",
    ["zones.edit"],
    { permissionDefault: "allow", unknownPolicy: "deny" },
  );
  mockConnectorPermissionRules(context, metadata, [
    { permission: "__unknown__", action: "allow", expiresAt: null },
    { permission: "zones.edit", action: "deny", expiresAt: null },
  ]);
  const dialog = await openConnectorPermissions(context, "Cloudflare");
  const apply = dialogAction(dialog, "Apply");
  click(dialogAction(dialog, "Restore"));
  expect(apply).toBeEnabled();
  click(policyButton(permissionRow(dialog, "zones.edit"), "Deny"));
  expect(apply).toBeEnabled();
  click(policyButton(otherEndpoints(dialog), "Allow"));
  expect(apply).toBeDisabled();
});

test("restoring a timed allow as permanent enables Apply until the member cancels", async () => {
  mockNow(new Date(policyTime), context.signal);
  const metadata = permissionMetadataFixture("axiom", "Axiom", [annotation]);
  memberPolicies(context, metadata, [
    { permission: annotation, action: "allow", expiresAt: expiresInHours(1) },
  ]);
  const dialog = await openConnectorPermissions(context, "Axiom");
  click(dialogAction(dialog, "Restore"));
  const row = permissionRow(dialog, annotation);
  click(policyButton(row, "Allow"));
  expect(allowDuration(row, annotation)).toHaveTextContent("Always");
  expect(dialogAction(dialog, "Apply")).toBeEnabled();

  click(dialogAction(dialog, "Cancel"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  const reopened = await showPermissionsDialog("Axiom");
  expect(
    allowDuration(permissionRow(reopened, annotation), annotation),
  ).toHaveTextContent("1 hour");
  expect(dialogAction(reopened, "Apply")).toBeDisabled();
});

import {
  connectorPermissionsContract,
  type ApplyConnectorPermissions,
} from "@okouai/api-contracts/contracts/connector-permissions";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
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
    label: "Allow for 24 hours",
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
    supportsUnknownEndpoints: false,
  };
  const data = memberPolicies(context, metadata, []);
  const dialog = await openConnectorPermissions(context, "Gmail");
  expandPermissionGroup(dialog, "Write", 2);
  const trash = permissionRow(dialog, "trash_message");
  click(policyButton(trash, "Allow"));
  click(policyButton(permissionRow(dialog, "create_filter"), "Allow"));
  expect(allowDuration(dialog, "Write")).toHaveTextContent("Always");
  await chooseAllowDuration(dialog, "Write", "Allow for 1 hour");
  expect(allowDuration(dialog, "Write")).toHaveTextContent("1h");
  await chooseAllowDuration(dialog, "Write", "Allow always");
  await chooseAllowDuration(trash, "trash_message", "Allow for 7 days");
  await chooseAllowDuration(trash, "trash_message", "Allow always");
  expect(allowDuration(dialog, "Write")).toHaveTextContent("Always");
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(data.changes).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      mode: "patch",
      grants: [
        { permission: "trash_message", action: "allow", expiresIn: "always" },
        { permission: "create_filter", action: "allow", expiresIn: "always" },
      ],
    },
  ]);
});

test.each([
  { source: "notification", failures: 0 },
  { source: "recovered notification", failures: 0 },
  { source: "rejected save", failures: 1 },
])(
  "a remote reset via $source removes a personal tool without losing other edits",
  async ({ source, failures }) => {
    const metadata = {
      ...permissionMetadataFixture("gmail", "Gmail", [
        "trash_message",
        "create_filter",
      ]),
      supportsUnknownEndpoints: false,
    };
    const data = memberPolicies(context, metadata, [
      { permission: "create_filter", action: "allow", expiresAt: null },
    ]);
    const dialog = await openConnectorPermissions(context, "Gmail");
    click(policyButton(permissionRow(dialog, "create_filter"), "Deny"));
    click(policyButton(permissionRow(dialog, "trash_message"), "Allow"));

    data.saved.delete("create_filter");
    metadata.permissions = metadata.permissions.slice(0, 1);
    metadata.permissionCount = 1;
    const rejected: ApplyConnectorPermissions[] = [];
    if (source === "recovered notification") {
      context.mocks.api(connectorCatalogContract.permissions, ({ respond }) => {
        return respond(503, {
          error: { code: "UNAVAILABLE", message: "Catalog unavailable" },
        });
      });
      context.mocks.ably.trigger("connectorPermissionUpdated");
      await within(dialog).findByText("Failed to load permission metadata");
      context.mocks.api(connectorCatalogContract.permissions, ({ respond }) => {
        return respond(200, { permissions: metadata });
      });
    }
    if (source !== "rejected save") {
      context.mocks.ably.trigger("connectorPermissionUpdated");
    } else {
      context.mocks.api(
        connectorPermissionsContract.apply,
        ({ body, respond }) => {
          if (
            body.grants.some((grant) => {
              return grant.permission === "create_filter";
            })
          ) {
            rejected.push(body);
            return respond(400, {
              error: {
                code: "BAD_REQUEST",
                message: "Unknown connector permission",
              },
            });
          }
          data.changes.push(body);
          return respond(200, { target: body.target, grants: [] });
        },
      );
      click(dialogAction(dialog, "Apply"));
    }
    await waitFor(() => {
      expect(within(dialog).queryByText("create_filter")).toBeNull();
      expect(
        policyButton(permissionRow(dialog, "trash_message"), "Allow"),
      ).toHaveAttribute("aria-pressed", "true");
    });
    expect(rejected).toHaveLength(failures);
    expect(data.changes).toHaveLength(0);
    click(dialogAction(dialog, "Apply"));
    await waitFor(() => {
      expect(data.changes).toStrictEqual([
        {
          target: { kind: "builtin", connectorSlug: "gmail" },
          mode: "patch",
          grants: [{ permission: "trash_message", action: "allow" }],
        },
      ]);
    });
  },
);

test("an in-flight refresh keeps bulk edits scoped to the tools originally shown", async () => {
  const metadata = {
    ...permissionMetadataFixture("gmail", "Gmail", [
      "trash_message",
      "create_filter",
    ]),
    supportsUnknownEndpoints: false,
  };
  const data = memberPolicies(context, metadata, []);
  const dialog = await openConnectorPermissions(context, "Gmail");
  click(policyButton(dialog, "Allow"));
  await chooseAllowDuration(
    permissionRow(dialog, "trash_message"),
    "trash_message",
    "Allow for 1 hour",
  );
  const refresh = context.mocks.deferred<void>();
  context.mocks.api(
    connectorCatalogContract.permissions,
    async ({ respond }) => {
      await refresh.promise;
      return respond(200, {
        permissions: {
          ...permissionMetadataFixture("gmail", "Gmail", [
            "trash_message",
            "create_filter",
            "delete_filter",
          ]),
          supportsUnknownEndpoints: false,
        },
      });
    },
  );
  data.saved.set("delete_filter", {
    permission: "delete_filter",
    action: "deny",
    expiresAt: null,
  });
  context.mocks.ably.trigger("connectorPermissionUpdated");
  await waitFor(() => {
    expect(dialogAction(dialog, "Apply")).toBeDisabled();
  });
  expect(
    allowDuration(permissionRow(dialog, "trash_message"), "trash_message"),
  ).toHaveTextContent("1h");
  refresh.resolve();
  await within(dialog).findByText("delete_filter");
  expect(
    policyButton(permissionRow(dialog, "delete_filter"), "Deny"),
  ).toHaveAttribute("aria-pressed", "true");
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    expect(data.changes).toStrictEqual([
      {
        target: { kind: "builtin", connectorSlug: "gmail" },
        mode: "patch",
        grants: [
          { permission: "trash_message", action: "allow", expiresIn: "1h" },
          { permission: "create_filter", action: "allow" },
        ],
      },
    ]);
  });
});

test("Restore removes a personal tool that expires while the drawer is open", async () => {
  mockNow(new Date(policyTime), context.signal);
  const metadata = {
    ...permissionMetadataFixture("gmail", "Gmail", ["create_filter"], {
      permissionDefault: "deny",
    }),
    supportsUnknownEndpoints: false,
  };
  const expiresAt = expiresInHours(1);
  const applied = mockConnectorPermissionRules(context, metadata, [
    { permission: "create_filter", action: "allow", expiresAt },
  ]);
  const dialog = await openConnectorPermissions(context, "Gmail");
  const row = permissionRow(dialog, "create_filter");
  expect(policyButton(row, "Allow")).toHaveAttribute("aria-pressed", "true");

  mockNow(new Date(expiresAt), context.signal);
  await fill(within(dialog).getByRole("textbox"), "create_filter");
  expect(policyButton(row, "Deny")).toHaveAttribute("aria-pressed", "true");
  expect(dialogAction(dialog, "Restore")).toBeEnabled();
  click(dialogAction(dialog, "Restore"));
  expect(dialogAction(dialog, "Apply")).toBeEnabled();
  click(dialogAction(dialog, "Apply"));
  await waitFor(() => {
    return expect(screen.queryByRole("dialog")).toBeNull();
  });
  expect(applied).toStrictEqual([
    {
      target: { kind: "builtin", connectorSlug: "gmail" },
      mode: "replace",
      grants: [],
    },
  ]);
});

test("a filtered tool reset replaces all grants, including the hidden personal entry", async () => {
  const metadata = {
    ...permissionMetadataFixture("gmail", "Gmail", [
      "trash_message",
      "create_filter",
    ]),
    supportsUnknownEndpoints: false,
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
    "Allow for 1 hour",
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

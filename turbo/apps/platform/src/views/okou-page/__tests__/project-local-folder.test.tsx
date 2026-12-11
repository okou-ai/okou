import { nodeTunnelContract } from "@okouai/api-contracts/contracts/node-tunnel";
import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { chatListThread } from "./chat-list-test-helpers.ts";
import { mockChatLifecycle } from "./chat-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";

const context = testContext();
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const DEVICE_ID = "22222222-2222-4222-8222-222222222222";
const TIMESTAMP = "2026-12-10T05:00:00.000Z";

function installDesktopDevice(options?: { readonly accessAllowed?: boolean }) {
  const allowed = options?.accessAllowed ?? true;
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Ethan's MacBook Pro",
          accessAllowed: allowed,
          accessExpiresAt: allowed ? "2099-01-01T00:00:00.000Z" : null,
          connections: [
            {
              id: CONNECTION_ID,
              kind: "desktop",
              displayName: "Ethan's MacBook Pro",
              lastSeenAt: TIMESTAMP,
              sshDependencyIds: [],
            },
          ],
        },
      ],
    });
  });
}

test("creates a local-folder Project from the sidebar dialog and omits the standalone composer workspace button", async () => {
  installDesktopDevice();
  let capturedBody: {
    readonly name: string;
    readonly connectionId?: string;
    readonly path?: string;
  } | null = null;

  await projectEditor(context, [], { path: "chat" });
  context.mocks.api(projectsContract.create, ({ body, respond }) => {
    capturedBody = {
      name: body.name,
      connectionId: body.connectionId,
      path: body.path,
    };
    return respond(201, {
      id: body.id,
      name: body.name,
      connectionId: body.connectionId ?? null,
      path: body.path ?? null,
      createdAt: TIMESTAMP,
      updatedAt: TIMESTAMP,
    });
  });

  // Standalone composer workspace trigger is no longer rendered.
  expect(queryFastControl("button", "Workspace")).toBeNull();

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou-app",
  );
  click(await findFastControl("button", "Done", dialog));

  // Selecting a folder auto-fills an empty project name from its basename.
  expect(within(dialog).getByLabelText("Project name")).toHaveValue("okou-app");

  click(await findFastControl("button", "Save", dialog));
  await waitFor(() => {
    expect(capturedBody).toStrictEqual({
      name: "okou-app",
      connectionId: CONNECTION_ID,
      path: "/Users/ethan/dev/okou-app",
    });
  });
});

test("reports an offline computer from the node tunnel instead of falling back to the directory pipe", async () => {
  installDesktopDevice();
  context.mocks.api(nodeTunnelContract.createTicket, ({ respond }) => {
    return respond(409, {
      error: { code: "HOST_OFFLINE", message: "The computer is offline" },
    });
  });
  await projectEditor(context, [], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });
  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));

  await expect(
    within(dialog).findByText("Computer is offline."),
  ).resolves.toBeInTheDocument();
});

test("warns and disables Save when selecting a folder already linked to an existing Project", async () => {
  installDesktopDevice();
  const existing = {
    ...project("Okou Repo"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/dev/okou",
  };
  await projectEditor(context, [existing], { path: "chat" });

  click(await findFastControl("button", "Create Project"));
  const dialog = await screen.findByRole("dialog", { name: "Create Project" });

  click(await findFastControl("button", "Attach local folder", dialog));
  click(await findFastControl("button", "Ethan's MacBook Pro", dialog));
  click(await findFastControl("button", "Enter path", dialog));
  await fill(
    within(dialog).getByLabelText("Folder path"),
    "/Users/ethan/dev/okou",
  );
  click(await findFastControl("button", "Done", dialog));

  const alert = await within(dialog).findByRole("alert");
  expect(alert).toHaveTextContent(
    'This folder is already linked to "Okou Repo".',
  );
  await expect(
    findFastControl("button", "Save", dialog),
  ).resolves.toBeDisabled();

  click(await findFastControl("button", "Open project", dialog));
  await waitFor(() => {
    expect(location.pathname).toBe(`/projects/${existing.id}`);
  });
});

test("renders a segmented Project and read-only local folder chip on a new chat and clears both on remove", async () => {
  installDesktopDevice({ accessAllowed: true });
  const localProject = {
    ...project("Health"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/Downloads",
  };
  await projectEditor(context, [localProject], {
    path: `/projects/${localProject.id}`,
  });

  const removeButton = await findFastControl("button", "Remove Health");
  const folderSegment = await screen.findByTestId(
    "composer-project-local-folder",
  );
  expect(folderSegment).toHaveTextContent("Downloads");
  expect(folderSegment.closest("button")).toBeNull();

  const user = userEvent.setup();
  await user.hover(folderSegment);
  await waitFor(() => {
    expect(
      screen.getByText("Ethan's MacBook Pro · /Users/ethan/Downloads"),
    ).toBeInTheDocument();
    expect(screen.getByText("Access active")).toBeInTheDocument();
  });

  click(removeButton);
  await waitFor(() => {
    expect(location.pathname).toBe("/");
    expect(
      screen.queryByTestId("composer-project-local-folder"),
    ).not.toBeInTheDocument();
  });
});

test("renders a read-only local folder pill in an existing thread belonging to a local-folder Project", async () => {
  installDesktopDevice({ accessAllowed: false });
  const localProject = {
    ...project("Skill Test"),
    connectionId: CONNECTION_ID,
    path: "/Users/ethan/workspace/skill-test",
  };
  const thread = chatListThread(901, "Inspect skills", {
    projectId: localProject.id,
  });
  mockChatLifecycle(context, { threadId: thread.id });
  await projectEditor(context, [localProject], {
    threads: [thread],
    path: `/chats/${thread.id}`,
  });

  const folderPill = await screen.findByTestId("composer-project-local-folder");
  expect(folderPill).toHaveTextContent("skill-test");
  expect(folderPill.closest("button")).toBeNull();
  expect(queryFastControl("button", "Workspace")).toBeNull();

  const user = userEvent.setup();
  await user.hover(folderPill);
  await waitFor(() => {
    expect(
      screen.getByText(
        "Ethan's MacBook Pro · /Users/ethan/workspace/skill-test",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Needs access")).toBeInTheDocument();
  });
});

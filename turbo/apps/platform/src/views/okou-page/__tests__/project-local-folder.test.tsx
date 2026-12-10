import { projectsContract } from "@okouai/api-contracts/contracts/projects";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { screen, waitFor, within } from "@testing-library/react";
import { expect, test } from "vitest";
import { click, fill } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";
import { project, projectEditor } from "./project-editor-fixtures.ts";

const context = testContext();
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const DEVICE_ID = "22222222-2222-4222-8222-222222222222";
const TIMESTAMP = "2026-12-10T05:00:00.000Z";

function installDesktopDevice() {
  context.mocks.api(remoteDevicesContract.list, ({ respond }) => {
    return respond(200, {
      devices: [
        {
          id: DEVICE_ID,
          displayName: "Ethan's MacBook Pro",
          accessAllowed: true,
          accessExpiresAt: "2026-12-10T06:00:00.000Z",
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

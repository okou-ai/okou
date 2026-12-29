import { findFastControl } from "./chat-message-experience-test-helpers.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { connectorCatalogContract } from "@okouai/api-contracts/contracts/connector-catalog";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { connectorAccountFixture } from "../../../mocks/handlers/connector-account-fixtures.ts";
import { googleDriveCatalogItem } from "./chat-navigation-artifact-test-helpers.ts";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/contracts/artifact-google-drive";
import { HttpResponse } from "msw";
import { screen, within, waitFor } from "@testing-library/react";
import { test, expect } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { initSentry } from "../../../lib/sentry.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  artifactFile,
  ATTACHMENT_RUN_ID,
  ATTACHMENT_THREAD_ID,
  mockAttachmentChat,
  findNamedButton,
  findNamedMenuItem,
} from "./chat-attachment-test-helpers.ts";
import {
  promptEvent,
  assistantEvent,
  completedEvent,
} from "./chat-run-test-fixtures.ts";

const context = testContext();
const account = "7feb9e18-d255-4c2b-a6e8-6b16e8c86e35";
const artifact = "146fff03-5d26-4a88-be43-39d9c5163dec";
const path = "/chats/" + ATTACHMENT_THREAD_ID;

function installArtifactConversation(
  filename: string,
  sync: ReturnType<typeof artifactFile>["googleDriveSync"],
  destination = account,
) {
  const file = artifactFile(filename, {
    artifactId: artifact,
    id: crypto.randomUUID(),
    ...(sync &&
    !(sync.status === "disconnected" && sync.recovery.action === "connect")
      ? { googleDriveConnectionId: destination }
      : {}),
    googleDriveSync: sync,
  });
  const runId = ATTACHMENT_RUN_ID;
  mockAttachmentChat(context, {
    artifacts: [file],
    chatEvents: [
      promptEvent({ id: runId, runId, seqId: 1, text: "Inspect the delivery" }),
      assistantEvent({
        id: crypto.randomUUID(),
        runId,
        seqId: 2,
        text: "[Review the file](" + file.url + ")",
      }),
      completedEvent({ id: crypto.randomUUID(), runId, seqId: 3 }),
    ],
  });
  context.mocks.http.get(file.url, () => {
    return HttpResponse.text("Freight manifest");
  });
  return file;
}

async function preview({ openInDrive = false } = {}) {
  await setupPage({
    context,
    path,
    featureSwitches: {
      [FeatureSwitchKey.ArtifactOpenInGoogleDrive]: openInDrive,
    },
    host: "app.okou.ai",
  });
  const link = await screen.findByText("Review the file");
  click(link);
  return screen.findByTestId("artifact-sidebar");
}

async function options(dialog: HTMLElement) {
  click(await findNamedButton("Download artifact", dialog));
  return screen.findByRole("menu");
}
const slidesUrl = "https://docs.google.com/presentation/d/cargo-route/edit";
const docsUrl = "https://docs.google.com/document/d/cargo-note/edit";
const originalUrl = "https://drive.google.com/file/d/shipping-original/view";
const providerUrl = "https://accounts.example.test/authorize/cargo";
const noScope = {
  error: {
    code: "GOOGLE_DRIVE_SCOPE_REQUIRED",
    message: "Drive access expired. No file was uploaded.",
  },
  recovery: { action: "reconnect" as const, connectionId: account },
} as const;
const addAccount = {
  status: "disconnected" as const,
  recovery: { action: "connect" as const },
} as const;
const documentResult = {
  id: "cargo-note",
  name: "Cargo note",
  mimeType: "application/vnd.google-apps.document",
  webViewLink: docsUrl,
} as const;

function authorization(
  intent: "add" | "reconnect",
  connectorSlug = "google-drive",
) {
  const attempt = crypto.randomUUID();
  const popup = Object.assign(context.mocks.browser.authWindow(), {
    location: { href: "about:blank" },
  });
  const browser = context.mocks.browser.open(popup);
  const completion = context.mocks.deferred<void>();
  const receipt = context.mocks.deferred<void>();
  const pendingReceipt = context.mocks.deferred<void>();
  const target = {
    kind: "builtin" as const,
    connectorSlug,
  };
  context.mocks.api(connectorCatalogContract.get, ({ params, respond }) => {
    return params.connectorSlug === target.connectorSlug
      ? respond(200, {
          connector: {
            ...googleDriveCatalogItem("not-connected"),
            slug: connectorSlug,
          },
        })
      : respond(404, {
          error: { code: "NOT_FOUND", message: "Unknown connector" },
        });
  });
  context.mocks.api(
    builtinConnectorOauthStartContract.start,
    ({ body, params, respond }) => {
      return params.connectorSlug === target.connectorSlug &&
        body.account.intent === intent &&
        (body.account.intent !== "reconnect" ||
          body.account.connectionId === account)
        ? respond(200, {
            authorizationUrl: providerUrl,
            oauthAttemptId: attempt,
          })
        : respond(400, {
            error: {
              code: "BAD_REQUEST",
              message: "Incorrect Drive account intent",
            },
          });
    },
  );
  context.mocks.api(
    connectorAccountsContract.oauthCompletion,
    async ({ params, respond }) => {
      pendingReceipt.resolve();
      await completion.promise;
      receipt.resolve();
      return params.attemptId === attempt
        ? respond(200, { connectionId: account })
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown authorization" },
          });
    },
  );
  context.mocks.api(
    connectorAccountsContract.connection,
    ({ params, respond }) => {
      return params.connectionId === account
        ? respond(200, connectorAccountFixture(target, { id: account }))
        : respond(404, {
            error: { code: "NOT_FOUND", message: "Unknown account" },
          });
    },
  );
  return {
    popup,
    complete: () => {
      completion.resolve();
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: target.connectorSlug,
      });
    },
    async announcePendingAuthorization() {
      await waitFor(() => {
        expect(popup.location.href).toBe(providerUrl);
      });
      context.mocks.ably.trigger("connector:changed", {
        connectorSlug: target.connectorSlug,
      });
      await pendingReceipt.promise;
    },
    receiptReturned: receipt.promise,
    browser,
  };
}

async function choose(dialog: HTMLElement, name: string) {
  const menu = await options(dialog);
  const item = await findNamedMenuItem(name, menu);
  await waitFor(() => {
    expect(item).not.toHaveAttribute("aria-disabled", "true");
  });
  click(item);
}

function googleNoteUpload() {
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, params, respond }) => {
      return params.artifactId === artifact &&
        body.chatThreadId === ATTACHMENT_THREAD_ID &&
        body.connectionId === account &&
        body.mode === "google"
        ? respond(200, documentResult)
        : respond(400, {
            error: { code: "BAD_REQUEST", message: "Incorrect Docs target" },
          });
    },
  );
}

test("with the switch off a saved original remains a disabled status", async () => {
  installArtifactConversation("shipping.pdf", {
    status: "synced",
    id: "shipping-original",
    name: "shipping.pdf",
    originalUploaded: true,
    webViewLink: originalUrl,
  });
  const menu = await options(await preview());
  await expect(
    findNamedMenuItem("Synced to Google Drive", menu),
  ).resolves.toHaveAttribute("aria-disabled", "true");
});

test("a previously uploaded original opens in Drive from the download menu", async () => {
  installArtifactConversation("shipping.pdf", {
    status: "synced",
    id: "shipping-original",
    name: "shipping.pdf",
    originalUploaded: true,
    webViewLink: originalUrl,
  });
  const menu = await options(await preview({ openInDrive: true }));
  const open = await findNamedMenuItem("Open in Google Drive", menu);
  expect(open).toHaveAttribute("href", originalUrl);
  expect(open).toHaveAttribute("target", "_blank");
  expect(open).not.toHaveAttribute("aria-disabled", "true");
});

test("a saved document opens its editable copy and original separately", async () => {
  installArtifactConversation("shipping.txt", {
    status: "synced",
    ...documentResult,
    originalUploaded: true,
    originalWebViewLink: originalUrl,
  });
  const menu = await options(await preview({ openInDrive: true }));
  await expect(
    findNamedMenuItem("Open in Google Docs", menu),
  ).resolves.toHaveAttribute("href", docsUrl);
  await expect(
    findNamedMenuItem("Open in Google Drive", menu),
  ).resolves.toHaveAttribute("href", originalUrl);
});

test("a Docs link alone only opens the editable copy when both files are saved", async () => {
  installArtifactConversation("shipping.txt", {
    status: "synced",
    ...documentResult,
    originalUploaded: true,
  });
  const menu = await options(await preview({ openInDrive: true }));
  await expect(
    findNamedMenuItem("Open in Google Docs", menu),
  ).resolves.toHaveAttribute("href", docsUrl);
  await expect(
    findNamedMenuItem("Synced to Google Drive", menu),
  ).resolves.toHaveAttribute("aria-disabled", "true");
});

test("chat-navigation-artifact-drive-003 syncing without an editor URL yields a plain confirmation", async () => {
  const file = installArtifactConversation("receipt.pdf", {
    status: "not_synced",
  });
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ params, body, respond }) => {
      return params.artifactId === artifact &&
        body.chatThreadId === ATTACHMENT_THREAD_ID &&
        body.connectionId === account &&
        body.mode === "original"
        ? respond(200, {
            id: "remote-receipt",
            name: file.filename,
            webViewLink: null,
          })
        : respond(400, {
            error: {
              code: "BAD_REQUEST",
              message: "Wrong receipt destination",
            },
          });
    },
  );
  const panel = await preview({ openInDrive: true });
  const menu = await options(panel);
  click(await findNamedMenuItem("Upload to Google Drive", menu));
  const success = await screen.findByText("Synced to Google Drive");
  const toast = success.closest<HTMLElement>("[data-sonner-toast]")!;
  expect(toast).toBeInTheDocument();
  expect(within(toast).queryByText("View it")).toBeNull();
  await expect(
    findNamedMenuItem("Synced to Google Drive", await options(panel)),
  ).resolves.toHaveAttribute("aria-disabled", "true");
});

test("a full Drive keeps the newly authorized account available for retry without reporting an exception", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  installArtifactConversation("report.txt", addAccount);
  const auth = authorization("add");
  const message =
    "Your Google Drive storage is full. Free up space or switch to another account, then try again.";
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond }) => {
      return respond(400, {
        error: { code: "GOOGLE_DRIVE_STORAGE_FULL", message },
      });
    },
  );
  const dialog = await preview();
  await choose(dialog, "Upload to Google Docs");
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  auth.complete();
  await expect(screen.findByText(message)).resolves.toBeInTheDocument();
  expect(screen.queryByText("Synced to Google Drive")).not.toBeInTheDocument();
  googleNoteUpload();
  await choose(dialog, "Upload to Google Docs");
  await expect(
    screen.findByText("Synced to Google Drive"),
  ).resolves.toBeInTheDocument();
  expect(auth.browser.calls).toHaveLength(1);
  expect(sentry.reports).not.toContainEqual(
    expect.objectContaining({
      type: "exception",
      error: expect.objectContaining({ message }),
    }),
  );
});

test("an unconfirmed save waits for manual retry on the same Drive account", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  const file = installArtifactConversation("receipt.pdf", {
    status: "not_synced",
  });
  const message =
    "The upload could not be confirmed. Check Google Drive before trying again.";
  const attempts: (string | undefined)[] = [];
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, respond }) => {
      attempts.push(body.connectionId);
      return attempts.length === 1
        ? respond(503, {
            error: { code: "GOOGLE_DRIVE_UPLOAD_UNCONFIRMED", message },
          })
        : respond(200, {
            id: "existing-receipt",
            name: file.filename,
            webViewLink:
              "https://drive.google.com/file/d/existing-receipt/view",
          });
    },
  );
  const dialog = await preview();
  await choose(dialog, "Upload to Google Drive");
  await screen.findByText(message);
  expect(screen.queryByText("Synced to Google Drive")).not.toBeInTheDocument();
  expect(attempts).toStrictEqual([account]);
  await choose(dialog, "Upload to Google Drive");
  await screen.findByText("Synced to Google Drive");
  await expect(findFastControl("link", "View it")).resolves.toHaveAttribute(
    "href",
    "https://drive.google.com/file/d/existing-receipt/view",
  );
  expect(attempts).toStrictEqual([account, account]);
  expect(sentry.reports).not.toContainEqual(
    expect.objectContaining({
      type: "exception",
      error: expect.objectContaining({ message }),
    }),
  );
});

test("an unexpected Drive upload refusal still reports an exception", async () => {
  const sentry = context.mocks.sentry();
  initSentry();
  installArtifactConversation("report.pdf", { status: "not_synced" });
  const message = "Google Drive upload failed with HTTP 403";
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond }) => {
      return respond(400, { error: { code: "BAD_REQUEST", message } });
    },
  );
  await choose(await preview(), "Upload to Google Drive");
  await expect(screen.findByText(message)).resolves.toBeInTheDocument();
  await waitFor(() => {
    expect(sentry.reports).toContainEqual(
      expect.objectContaining({
        type: "exception",
        error: expect.objectContaining({ message }),
      }),
    );
  });
});

test("chat-navigation-artifact-drive-005 a file without Drive metadata still downloads", async () => {
  const file = installArtifactConversation("receipt.pdf", undefined);
  const browser = context.mocks.browser.blobDownload();
  const menu = await options(await preview());
  const disabled = await findNamedMenuItem("Connect Google Drive", menu);
  expect(disabled).toHaveAttribute("aria-disabled", "true");
  click(await findNamedMenuItem("Download", menu));
  await waitFor(() => {
    expect(browser.downloads.at(-1)?.filename).toBe(file.filename);
  });
  await expect(browser.downloads.at(-1)!.blob!.text()).resolves.toBe(
    "Freight manifest",
  );
});

test("chat-navigation-artifact-drive-008 scope recovery restores the explicit Docs action before conversion", async () => {
  installArtifactConversation("route-notes.txt", { status: "not_synced" });
  const auth = authorization("reconnect");
  let permitted = false;
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, respond }) => {
      return !permitted
        ? respond(403, noScope)
        : body.connectionId === account && body.mode === "google"
          ? respond(200, documentResult)
          : respond(400, {
              error: {
                code: "BAD_REQUEST",
                message: "Wrong conversion account",
              },
            });
    },
  );
  const dialog = await preview();
  await choose(dialog, "Upload to Google Docs");
  await screen.findByText(/No file was uploaded/);
  expect(
    auth.browser.calls.map((opened) => {
      return opened.url;
    }),
  ).toStrictEqual([]);
  await choose(dialog, "Reconnect Google Drive");
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  permitted = true;
  auth.complete();
  const menu = await options(dialog);
  const retry = await findNamedMenuItem("Upload to Google Docs", menu);
  await waitFor(() => {
    expect(retry).not.toHaveAttribute("aria-disabled", "true");
  });
  expect(within(menu).queryByText("Open in Google Docs")).toBeNull();
  expect(screen.queryByText("Synced to Google Drive")).toBeNull();
  click(retry);
  await screen.findByText("Synced to Google Drive");
  await expect(
    findNamedMenuItem("Open in Google Docs", await options(dialog)),
  ).resolves.toHaveAttribute("href", docsUrl);
});

test("chat-navigation-artifact-drive-009 recovering the original upload preserves the imported document", async () => {
  installArtifactConversation("original.txt", {
    status: "synced",
    ...documentResult,
  });
  const auth = authorization("reconnect");
  let granted = false;
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, respond }) => {
      return !granted
        ? respond(403, noScope)
        : body.connectionId === account && body.mode === "original"
          ? respond(200, {
              id: "source-note",
              name: "original.txt",
              webViewLink: null,
            })
          : respond(400, {
              error: { code: "BAD_REQUEST", message: "Wrong original upload" },
            });
    },
  );
  const dialog = await preview();
  const initial = await options(dialog);
  await expect(
    findNamedMenuItem("Open in Google Docs", initial),
  ).resolves.toHaveAttribute("href", docsUrl);
  click(await findNamedMenuItem("Upload to Google Drive", initial));
  await screen.findByText(/No file was uploaded/);
  const recovery = await options(dialog);
  await expect(
    findNamedMenuItem("Open in Google Docs", recovery),
  ).resolves.toHaveAttribute("href", docsUrl);
  const reconnect = await findNamedMenuItem("Reconnect Google Drive", recovery);
  expect(within(recovery).getAllByText("Reconnect Google Drive")).toHaveLength(
    1,
  );
  click(reconnect);
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  granted = true;
  auth.complete();
  const restored = await options(dialog);
  await expect(
    findNamedMenuItem("Open in Google Docs", restored),
  ).resolves.toHaveAttribute("href", docsUrl);
  click(await findNamedMenuItem("Upload to Google Drive", restored));
  await screen.findByText("Synced to Google Drive");
  await expect(
    findNamedMenuItem("Open in Google Docs", await options(dialog)),
  ).resolves.toHaveAttribute("href", docsUrl);
});

test("chat-navigation-artifact-drive-010 a dismissed recovery cannot finish the abandoned upload", async () => {
  installArtifactConversation("scope-note.txt", { status: "not_synced" });
  const auth = authorization("reconnect");
  let repaired = false;
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond }) => {
      return repaired ? respond(200, documentResult) : respond(403, noScope);
    },
  );
  const dialog = await preview();
  await choose(dialog, "Upload to Google Docs");
  await screen.findByText(/No file was uploaded/);
  await choose(dialog, "Reconnect Google Drive");
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  await auth.announcePendingAuthorization();
  click(await findNamedButton("Close artifact", dialog));
  await waitFor(() => {
    expect(auth.popup.closed).toBeTruthy();
  });
  repaired = true;
  auth.complete();
  await auth.receiptReturned;
  expect(screen.queryByTestId("artifact-sidebar")).toBeNull();
  click(await screen.findByText("Review the file"));
  const menu = await options(await screen.findByTestId("artifact-sidebar"));
  await expect(
    findNamedMenuItem("Reconnect Google Drive", menu),
  ).resolves.toBeInTheDocument();
  expect(within(menu).queryByText("Open in Google Docs")).toBeNull();
  expect(screen.queryByText("Synced to Google Drive")).toBeNull();
});

test("chat-navigation-artifact-drive-014 the authorized preview supports saving and downloading its original", async () => {
  const file = installArtifactConversation("package.pdf", addAccount);
  const auth = authorization("add");
  const browser = context.mocks.browser.blobDownload();
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, respond }) => {
      return body.connectionId === account && body.mode === "original"
        ? respond(200, {
            id: "shipping-original",
            name: file.filename,
            webViewLink: originalUrl,
          })
        : respond(403, {
            error: {
              code: "FORBIDDEN",
              message: "Unexpected Drive destination",
            },
          });
    },
  );
  const dialog = await preview();
  await choose(dialog, "Connect Google Drive");
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  auth.complete();
  await screen.findByText("Synced to Google Drive");
  const menu = await options(dialog);
  await expect(
    findNamedMenuItem("Upload to Google Drive", menu),
  ).resolves.not.toHaveAttribute("aria-disabled", "true");
  click(await findNamedMenuItem("Download", menu));
  await waitFor(() => {
    expect(browser.downloads.at(-1)?.filename).toBe(file.filename);
  });
  await expect(browser.downloads.at(-1)!.blob!.text()).resolves.toBe(
    "Freight manifest",
  );
});

test("chat-navigation-artifact-drive-016 an existing Slides editor remains readable while saving the original", async () => {
  installArtifactConversation("routing.pptx", {
    status: "synced",
    id: "route-slides",
    name: "Routing slides",
    mimeType: "application/vnd.google-apps.presentation",
    webViewLink: slidesUrl,
  });
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, respond }) => {
      return body.mode === "original" && body.connectionId === account
        ? respond(200, {
            id: "original-route",
            name: "routing.pptx",
            webViewLink: null,
          })
        : respond(400, {
            error: { code: "BAD_REQUEST", message: "Wrong original upload" },
          });
    },
  );
  const dialog = await preview();
  const initial = await options(dialog);
  await expect(
    findNamedMenuItem("Open in Google Slides", initial),
  ).resolves.toHaveAttribute("href", slidesUrl);
  click(await findNamedMenuItem("Upload to Google Drive", initial));
  await screen.findByText("Synced to Google Drive");
  await expect(
    findNamedMenuItem("Open in Google Slides", await options(dialog)),
  ).resolves.toHaveAttribute("href", slidesUrl);
});

test("chat-navigation-artifact-drive-021 authorizing conversion replaces the Docs upload with its editor", async () => {
  installArtifactConversation("routing.txt", addAccount);
  const auth = authorization("add");
  googleNoteUpload();
  const dialog = await preview();
  await choose(dialog, "Upload to Google Docs");
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  auth.complete();
  await screen.findByText("Synced to Google Drive");
  const menu = await options(dialog);
  await expect(
    findNamedMenuItem("Open in Google Docs", menu),
  ).resolves.toHaveAttribute("href", docsUrl);
  expect(within(menu).queryByText("Upload to Google Docs")).toBeNull();
});

test("Closing a pending Drive upload leaves the reopened artifact ready for download", async () => {
  const file = installArtifactConversation("delivery.pdf", addAccount);
  const auth = authorization("add");
  const download = context.mocks.browser.blobDownload();
  const began = context.mocks.deferred<void>(),
    aborted = context.mocks.deferred<void>();
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    async ({ request, respond }) => {
      request.signal.addEventListener(
        "abort",
        () => {
          return aborted.resolve();
        },
        {
          once: true,
        },
      );
      began.resolve();
      await aborted.promise;
      return respond(200, {
        id: "cancelled-delivery",
        name: file.filename,
        webViewLink: null,
      });
    },
  );
  const first = await preview();
  await choose(first, "Connect Google Drive");
  await waitFor(() => {
    return expect(auth.popup.location.href).toBe(providerUrl);
  });
  auth.complete();
  await began.promise;
  click(await findNamedButton("Close artifact", first));
  await aborted.promise;
  click(await screen.findByText("Review the file"));
  const reopened = await screen.findByTestId("artifact-sidebar");
  const menu = await options(reopened);
  click(await findNamedMenuItem("Download", menu));
  await waitFor(() => {
    return expect(download.downloads.at(-1)?.filename).toBe(file.filename);
  });
  expect(screen.queryByText("Synced to Google Drive")).not.toBeInTheDocument();
});

test.each([
  ["Dispatch", account],
  ["Research", "9c0ed3e6-1639-4e47-a132-1589414fab93"],
])(
  "The saved %s Drive destination supplies its file link during an inventory outage",
  async (folder, connection) => {
    const file = installArtifactConversation(
      "manifest.txt",
      {
        status: "not_synced",
      },
      connection,
    );
    const browser = context.mocks.browser.blobDownload();
    const outage = {
      error: {
        code: "SERVICE_UNAVAILABLE",
        message: "Account records unavailable",
      },
    };
    context.mocks.api(connectorAccountsContract.connections, ({ respond }) => {
      return respond(503, outage);
    });
    context.mocks.api(connectorCatalogContract.get, ({ respond }) => {
      return respond(503, outage);
    });
    context.mocks.api(
      artifactGoogleDriveContract.uploadFromChat,
      ({ params, body, respond }) => {
        return body.connectionId === connection &&
          params.artifactId === artifact &&
          body.chatThreadId === ATTACHMENT_THREAD_ID
          ? respond(200, {
              id: "saved-manifest",
              name: file.filename,
              webViewLink: "https://drive.google.com/open?id=" + folder,
            })
          : respond(403, {
              error: { code: "FORBIDDEN", message: "Choose the saved account" },
            });
      },
    );
    const panel = await preview();
    await choose(panel, "Upload to Google Drive");
    await screen.findByText("Synced to Google Drive");
    await expect(findFastControl("link", "View it")).resolves.toHaveAttribute(
      "href",
      "https://drive.google.com/open?id=" + folder,
    );
    const menu = await options(panel);
    click(await findNamedMenuItem("Download", menu));
    await waitFor(() => {
      return expect(browser.downloads.at(-1)?.filename).toBe(file.filename);
    });
  },
);

test("chat-navigation-artifact-drive-017 the repaired Drive account receives both versions from one preview", async () => {
  const file = installArtifactConversation("shipping-note.txt", {
    status: "disconnected",
    recovery: {
      action: "reconnect",
      connectionId: account,
      connectorSlug: "google-workspace-drive-mcp",
    },
  });
  const grant = authorization("reconnect", "google-workspace-drive-mcp");
  const files: string[] = [];
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ body, params, respond }) => {
      if (
        body.chatThreadId !== ATTACHMENT_THREAD_ID ||
        params.artifactId !== artifact ||
        body.connectionId !== account
      ) {
        return respond(403, {
          error: {
            code: "FORBIDDEN",
            message: "File belongs to the repaired account",
          },
        });
      }
      if (body.mode === "google") {
        files.push(documentResult.id);
        return respond(200, documentResult);
      }
      files.push(file.filename);
      return respond(200, {
        id: "shipping-original",
        name: file.filename,
        mimeType: "text/plain",
        webViewLink: originalUrl,
      });
    },
  );

  const panel = await preview({ openInDrive: true });
  await choose(panel, "Upload to Google Docs");
  await grant.announcePendingAuthorization();
  expect(grant.popup.location.href).toBe(providerUrl);
  expect(files).toStrictEqual([]);
  grant.complete();
  await screen.findByText("Synced to Google Drive");
  const actions = await options(panel);
  await expect(
    findNamedMenuItem("Open in Google Docs", actions),
  ).resolves.toHaveAttribute("href", docsUrl);
  click(await findNamedMenuItem("Upload to Google Drive", actions));
  await waitFor(() => {
    expect(files).toStrictEqual([documentResult.id, file.filename]);
  });
  const afterUpload = await options(panel);
  await expect(
    findNamedMenuItem("Open in Google Docs", afterUpload),
  ).resolves.toHaveAttribute("href", docsUrl);
  await expect(
    findNamedMenuItem("Open in Google Drive", afterUpload),
  ).resolves.toHaveAttribute("href", originalUrl);
});

const reviewError = Object.freeze({
  code: "GOOGLE_DRIVE_REVIEW_REQUIRED",
  message: "Review this Google Drive action to continue.",
});

test("Drive waits for the Google choice and resumes only the selected file and account", async () => {
  const file = installArtifactConversation("receipt.pdf", {
    status: "not_synced",
  });
  const requestId = crypto.randomUUID();
  const saved: unknown[] = [];
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond, body }) => {
      saved.push(body);
      if (body.answer) {
        return respond(200, {
          id: "receipt",
          name: file.filename,
          webViewLink: null,
        });
      }
      return respond(403, {
        error: reviewError,
        approval: {
          requestId,
          email: "work@example.test",
          toolName: "create_file",
          payload: {
            v: 1,
            source: "google-workspace-drive-mcp",
            message: "Save this file to Google Drive?",
            requestedSchema: {
              type: "object",
              properties: {
                approval_choice: {
                  type: "string",
                  enum: ["ALLOW_ONCE", "DENY_ONCE"],
                },
              },
              required: ["approval_choice"],
            },
          },
        },
      });
    },
  );
  await choose(await preview(), "Upload to Google Drive");
  const dialog = await screen.findByRole("dialog", {
    name: "Upload to Google Drive",
  });
  expect(within(dialog).getByText("work@example.test")).toBeInTheDocument();
  expect(saved).toHaveLength(1);
  click(await findFastControl("button", "Allow once", dialog));
  await screen.findByText("Synced to Google Drive");
  const first = {
    chatThreadId: ATTACHMENT_THREAD_ID,
    mode: "original",
    connectionId: account,
  };
  expect(saved).toStrictEqual([
    first,
    { ...first, answer: { requestId, choice: "ALLOW_ONCE" } },
  ]);
});

test("large files wait for confirmation of a separate matching Drive connection", async () => {
  const file = installArtifactConversation("report.pdf", {
    status: "not_synced",
  });
  const regular = crypto.randomUUID();
  const saved: unknown[] = [];
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond, body }) => {
      saved.push(body);
      if (body.authorizedConnectionId === regular) {
        return respond(200, {
          id: "report",
          name: file.filename,
          webViewLink: null,
        });
      }
      return respond(403, {
        error: reviewError,
        oauth: {
          action: "confirm",
          email: "work@example.test",
          connectionId: regular,
        },
      });
    },
  );
  await choose(await preview(), "Upload to Google Drive");
  const dialog = await screen.findByRole("dialog", {
    name: "Upload to Google Drive",
  });
  expect(within(dialog).getByText("work@example.test")).toBeInTheDocument();
  expect(saved).toHaveLength(1);
  click(await findFastControl("button", "Upload to Google Drive", dialog));
  await screen.findByText("Synced to Google Drive");
  expect(saved).toHaveLength(2);
  expect(saved[1]).toMatchObject({
    connectionId: account,
    authorizedConnectionId: regular,
  });
});

test("a large upload asks before linking the ordinary account and retains the selected MCP destination", async () => {
  const workspace = crypto.randomUUID();
  const file = installArtifactConversation(
    "report.pdf",
    { status: "not_synced" },
    workspace,
  );
  const auth = authorization("add");
  const attempts: unknown[] = [];
  context.mocks.api(
    artifactGoogleDriveContract.uploadFromChat,
    ({ respond, body }) => {
      attempts.push(body);
      if (body.authorizedConnectionId) {
        return respond(200, {
          id: "report",
          name: file.filename,
          webViewLink: null,
        });
      }
      return respond(403, {
        error: reviewError,
        oauth: { action: "connect", email: "work@example.test" },
      });
    },
  );
  await choose(await preview(), "Upload to Google Drive");
  const dialog = await screen.findByRole("dialog", {
    name: "Connect Google Drive",
  });
  expect(auth.browser.calls).toHaveLength(0);
  click(await findFastControl("button", "Connect Google Drive", dialog));
  await waitFor(() => {
    expect(auth.popup.location.href).toBe(providerUrl);
  });
  expect(attempts).toHaveLength(1);
  auth.complete();
  await screen.findByText("Synced to Google Drive");
  expect(attempts).toHaveLength(2);
  expect(attempts[1]).toMatchObject({
    connectionId: workspace,
    authorizedConnectionId: account,
  });
});

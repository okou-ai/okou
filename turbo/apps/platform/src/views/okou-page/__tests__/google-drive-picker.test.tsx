import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { screen, within, waitFor } from "@testing-library/react";
import { expect, test, vi } from "vitest";
import { click, setupPage } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { clickComposerAddMenuItem } from "./chat-composer-add-menu-test-helpers.ts";
import {
  findFastControl,
  queryFastControl,
} from "./chat-message-experience-test-helpers.ts";

const context = testContext();
const config = Object.freeze({
  clientId: "demo-client",
  appId: "123456789",
  developerKey: "demo-browser-key",
});

/** Only Google's browser SDK is replaced, never Okou signals or components. */
function installGoogleSdk(outcome: "picked" | "cancel" | "denied" = "picked") {
  class DocsView {
    constructor(_id: string) {}
    setIncludeFolders(_enabled: boolean) {
      return this;
    }
    setSelectFolderEnabled(_enabled: boolean) {
      return this;
    }
    setEnableDrives(_enabled: boolean) {
      return this;
    }
    setMode(_mode: string) {
      return this;
    }
  }
  class PickerBuilder {
    private callback:
      ((response: google.picker.ResponseObject) => void) | undefined;
    setAppId(_id: string) {
      return this;
    }
    setDeveloperKey(_key: string) {
      return this;
    }
    setOAuthToken(_token: string) {
      return this;
    }
    setOrigin(_origin: string) {
      return this;
    }
    setLocale(_locale: string) {
      return this;
    }
    enableFeature(_feature: string) {
      return this;
    }
    addView(_view: DocsView) {
      return this;
    }
    setCallback(callback: (response: google.picker.ResponseObject) => void) {
      this.callback = callback;
      return this;
    }
    build() {
      return {
        setVisible: () => {
          this.callback?.({
            action: outcome === "cancel" ? "cancel" : "picked",
            docs: [
              {
                id: "selected-file",
                name: "Planning brief",
                mimeType: "application/pdf",
              },
            ],
          });
        },
        dispose: () => {},
      };
    }
  }
  const authorize = vi.fn<
    (
      options: google.accounts.oauth2.TokenClientConfig,
    ) => google.accounts.oauth2.TokenClient
  >((options) => {
    return {
      requestAccessToken: () => {
        options.callback({
          access_token: "test-only-browser-token",
          expires_in: "3600",
          hd: "",
          prompt: "select_account",
          token_type: "Bearer",
          scope: options.scope,
          state: "",
          error: outcome === "denied" ? "access_denied" : "",
          error_description: "",
          error_uri: "",
        });
      },
    };
  });
  vi.stubGlobal("gapi", {});
  vi.stubGlobal("google", {
    accounts: {
      oauth2: {
        initTokenClient: authorize,
        hasGrantedAllScopes: (
          response: google.accounts.oauth2.TokenResponse,
          scope: string,
        ) => {
          return response.scope.split(" ").includes(scope);
        },
      },
    },
    picker: {
      DocsView,
      PickerBuilder,
      ViewId: { DOCS: "all" },
      DocsViewMode: { LIST: "list" },
      Feature: { MULTISELECT_ENABLED: "multiselect" },
      Action: { CANCEL: "cancel", PICKED: "picked" },
    },
  });
  return authorize;
}

async function openDemo() {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.GoogleDrivePicker]: true },
  });
  await clickComposerAddMenuItem("Google Drive (demo)");
  return await screen.findByRole("dialog", {
    name: "Google Drive picker demo",
  });
}

test("the default-off add menu keeps local attachments without showing the demo", async () => {
  await setupPage({
    context,
    path: "/",
    featureSwitches: { [FeatureSwitchKey.GoogleDrivePicker]: false },
  });
  click(await findFastControl("button", "Add"));
  const menu = await screen.findByRole("menu", { name: "Add" });
  await expect(
    findFastControl("menuitem", "Attach", menu),
  ).resolves.toBeInTheDocument();
  expect(
    queryFastControl("menuitem", "Google Drive (demo)", menu),
  ).not.toBeInTheDocument();
});

test("the enabled demo shows selected metadata and requests only per-file browser authorization", async () => {
  const authorize = installGoogleSdk();
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
  const dialog = await openDemo();
  expect(
    within(dialog).getByText(/does not import files into your chat/),
  ).toBeInTheDocument();
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    dialog,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
  });
  click(launch);
  const result = await screen.findByText("Planning brief");
  expect(result.closest("a")).toHaveAttribute(
    "href",
    "https://drive.google.com/file/d/selected-file/view",
  );
  expect(screen.getByText("application/pdf")).toBeInTheDocument();
  expect(authorize).toHaveBeenCalledWith(
    expect.objectContaining({
      scope: "https://www.googleapis.com/auth/drive.file",
      include_granted_scopes: false,
    }),
  );
  await expect(
    screen.findByLabelText("Attach", { selector: 'input[type="file"]' }),
  ).resolves.toBeInTheDocument();
});

test("canceling Google's picker returns to the demo with a usable selection button", async () => {
  installGoogleSdk("cancel");
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
  const dialog = await openDemo();
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    dialog,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
  });
  click(launch);
  const returned = await screen.findByRole("dialog", {
    name: "Google Drive picker demo",
  });
  await expect(
    findFastControl("button", "Open Google Drive picker", returned),
  ).resolves.toBeEnabled();
});

test("declined Google authorization returns to the demo with a retryable error", async () => {
  installGoogleSdk("denied");
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(200, config);
  });
  const dialog = await openDemo();
  const launch = await findFastControl(
    "button",
    "Open Google Drive picker",
    dialog,
  );
  await waitFor(() => {
    expect(launch).toBeEnabled();
  });
  click(launch);
  await expect(screen.findByRole("alert")).resolves.toHaveTextContent(
    "Could not open Google Drive",
  );
  await expect(
    findFastControl("button", "Open Google Drive picker"),
  ).resolves.toBeEnabled();
});

test("missing Cloud configuration is reported without substituting a fake picker", async () => {
  context.mocks.api(googleDrivePickerContract.getConfig, ({ respond }) => {
    return respond(503, {
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
  });
  const dialog = await openDemo();
  await expect(within(dialog).findByRole("alert")).resolves.toHaveTextContent(
    "Google Picker is not configured or could not load",
  );
  await expect(
    findFastControl("button", "Try again", dialog),
  ).resolves.toBeEnabled();
});

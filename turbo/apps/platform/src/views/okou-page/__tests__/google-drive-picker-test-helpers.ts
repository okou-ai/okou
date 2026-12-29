import { fireEvent } from "@testing-library/react";
import { expect, vi } from "vitest";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";
import { installGoogleSdkBootstrap } from "../../../test/google-sdk-bootstrap.ts";

const GOOGLE_API_SCRIPT = "https://apis.google.com/js/api.js";
const GOOGLE_IDENTITY_SCRIPT = "https://accounts.google.com/gsi/client";
const PICKER_MODULE_SCRIPT =
  "https://apis.google.com/_/scs/test/m=picker/cb=gapi.loaded_0";

/** Controllable external Picker callbacks and provider UI, not application UI. */
export function installGoogleSdk(
  context: TestContext,
  {
    loaded = true,
    resourceKey = true,
    precedingFiles = [],
    token = "picker-account-b",
  }: {
    readonly loaded?: boolean;
    readonly resourceKey?: boolean;
    readonly precedingFiles?: readonly google.picker.DocumentObject[];
    readonly token?: string;
  } = {},
) {
  const picked: google.picker.ResponseObject = {
    action: "picked",
    docs: [
      ...precedingFiles,
      {
        id: "selected-file",
        name: "Planning brief",
        ...(resourceKey
          ? { resourceKey: "planning-resource-key" }
          : { sizeBytes: 128 }),
        mimeType: "application/pdf",
      },
    ],
  };
  const accessTokens: string[] = [];
  const scriptRequests: string[] = [];
  const googleScripts = new Map<string, string>([
    [GOOGLE_API_SCRIPT, "Picker script"],
    [GOOGLE_IDENTITY_SCRIPT, "Identity script"],
    [PICKER_MODULE_SCRIPT, "module download"],
  ]);
  let pickerCallback:
    ((response: google.picker.ResponseObject) => void) | undefined;
  const provider = document.createElement("div");
  context.signal.addEventListener(
    "abort",
    () => {
      provider.remove();
    },
    { once: true },
  );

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
    setOAuthToken(token: string) {
      accessTokens.push(token);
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
      pickerCallback = callback;
      return this;
    }
    build() {
      const popup = document.createElement("section");
      popup.setAttribute("role", "dialog");
      popup.setAttribute("aria-label", "Google file picker");
      for (const [label, response] of [
        ["Select Planning brief", picked],
        ["Cancel", { action: "cancel" }],
      ] as const) {
        const button = document.createElement("button");
        button.textContent = label;
        button.addEventListener("click", () => {
          this.callback?.(response);
        });
        popup.append(button);
      }
      return {
        setVisible: (visible: boolean) => {
          if (visible) {
            document.body.append(provider);
            provider.append(popup);
          } else {
            popup.remove();
          }
        },
        dispose: () => {
          popup.remove();
        },
      };
    }
  }
  const initTokenClient = vi.fn<typeof google.accounts.oauth2.initTokenClient>(
    (config: google.accounts.oauth2.TokenClientConfig) => {
      return {
        requestAccessToken(
          options?: google.accounts.oauth2.OverridableTokenClientConfig,
        ) {
          expect(options?.prompt).toBe("select_account");
          config.callback?.({
            access_token: token,
            expires_in: "3600",
          } as google.accounts.oauth2.TokenResponse);
        },
      };
    },
  );
  const accounts = {
    oauth2: {
      initTokenClient,
      hasGrantedAllScopes: () => {
        return true;
      },
    },
  };
  const picker = {
    DocsView,
    PickerBuilder,
    ViewId: { DOCS: "all" },
    DocsViewMode: { LIST: "list" },
    Feature: { MULTISELECT_ENABLED: "multiselect" },
    Action: { CANCEL: "cancel", PICKED: "picked" },
  };
  let moduleCallback: (() => void) | undefined;
  const api = {
    load: vi.fn<(name: string, options: gapi.LoadConfig) => void>(
      (_name, options) => {
        vi.stubGlobal("google", { ...window.google, picker });
        options.callback();
      },
    ),
  };

  vi.stubGlobal("gapi", loaded ? api : undefined);
  vi.stubGlobal("google", loaded ? { accounts, picker } : undefined);
  const append = document.head.append.bind(document.head);
  vi.spyOn(document.head, "append").mockImplementation((...nodes) => {
    for (const node of nodes) {
      if (node instanceof HTMLScriptElement && googleScripts.has(node.src)) {
        // Keep browser script nodes/listeners, without fetching Google code.
        scriptRequests.push(node.src);
        node.type = "application/json";
      }
    }
    append(...nodes);
  });
  installGoogleSdkBootstrap(context.signal);

  return {
    accessTokens,
    scriptRequests,
    initTokenClient,
    finishScripts(
      failure?:
        | "Picker script"
        | "Identity script"
        | "module download"
        | "incomplete module",
    ) {
      if (failure === "module download") {
        // gapi remembers the request even when the browser fails to fetch it.
        // Only running the requested script can complete that callback.
        api.load.mockImplementation((_name, options) => {
          if (moduleCallback) {
            return;
          }
          moduleCallback = options.callback;
          const script = document.createElement("script");
          script.src = PICKER_MODULE_SCRIPT;
          document.head.append(script);
          queueMicrotask(() => {
            fireEvent.error(script);
            script.remove();
          });
        });
      } else if (failure === "incomplete module") {
        api.load.mockImplementationOnce((_name, options) => {
          vi.stubGlobal("google", { ...window.google, picker: {} });
          options.callback();
        });
      }
      const scripts =
        document.head.querySelectorAll<HTMLScriptElement>("script[src]");
      for (const script of scripts) {
        const name = googleScripts.get(script.src);
        if (!name) {
          continue;
        }
        if (name === failure) {
          fireEvent.error(script);
          continue;
        }
        if (name === "module download") {
          vi.stubGlobal("google", { ...window.google, picker });
          moduleCallback?.();
        } else if (name === "Picker script") {
          vi.stubGlobal("gapi", api);
        } else {
          vi.stubGlobal("google", { ...window.google, accounts });
        }
        fireEvent.load(script);
      }
    },
    selectAfterDisposal: () => {
      if (!pickerCallback) {
        throw new Error("Google has not received a Picker callback");
      }
      pickerCallback(picked);
    },
  };
}

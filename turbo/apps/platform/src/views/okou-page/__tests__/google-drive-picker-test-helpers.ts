import { fireEvent, waitFor } from "@testing-library/react";
import { expect, vi } from "vitest";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

const GOOGLE_API_SCRIPT = "https://apis.google.com/js/api.js";
const GOOGLE_IDENTITY_SCRIPT = "https://accounts.google.com/gsi/client";

/** Controllable external Picker callbacks and provider UI, not application UI. */
export function installGoogleSdk(
  context: TestContext,
  {
    loaded = true,
    token = "picker-account-b",
    accountTokens,
  }: {
    readonly loaded?: boolean;
    readonly token?: string;
    readonly accountTokens?: Readonly<Record<string, string>>;
  } = {},
) {
  const picked: google.picker.ResponseObject = {
    action: "picked",
    docs: [
      {
        id: "selected-file",
        name: "Planning brief",
        resourceKey: "planning-resource-key",
        mimeType: "application/pdf",
      },
    ],
  };
  const accessTokens: string[] = [];
  const scriptRequests: string[] = [];
  const moduleRequested = context.mocks.deferred<gapi.LoadConfig>();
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
          expect(options?.prompt).toBe(
            config.login_hint ? "" : "select_account",
          );
          config.callback?.({
            access_token: accountTokens?.[config.login_hint ?? ""] ?? token,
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
  const api = {
    load: (_name: string, options: gapi.LoadConfig) => {
      moduleRequested.resolve(options);
    },
  };

  vi.stubGlobal("gapi", loaded ? api : undefined);
  vi.stubGlobal("google", loaded ? { accounts, picker } : undefined);
  const append = document.head.append.bind(document.head);
  vi.spyOn(document.head, "append").mockImplementation((...nodes) => {
    for (const node of nodes) {
      if (
        node instanceof HTMLScriptElement &&
        [GOOGLE_API_SCRIPT, GOOGLE_IDENTITY_SCRIPT].includes(node.src)
      ) {
        // Keep browser script nodes/listeners, without fetching Google code.
        // Only the gapi script and Picker module have completion controls.
        scriptRequests.push(node.src);
        node.type = "application/json";
      }
    }
    append(...nodes);
  });

  return {
    accessTokens,
    scriptRequests,
    initTokenClient,
    script: async () => {
      return await waitFor(() => {
        const script = document.head.querySelector<HTMLScriptElement>(
          `script[src="${GOOGLE_API_SCRIPT}"]`,
        );
        if (!script) {
          throw new Error("Expected the Google API SDK script request");
        }
        return script;
      });
    },
    loadApi: (script: HTMLScriptElement) => {
      vi.stubGlobal("gapi", api);
      fireEvent.load(script);
    },
    failApi: (script: HTMLScriptElement) => {
      fireEvent.error(script);
    },
    pickerModule: async () => {
      const options = await moduleRequested.promise;
      return () => {
        vi.stubGlobal("google", { accounts, picker });
        options.callback();
      };
    },
    selectAfterDisposal: () => {
      if (!pickerCallback) {
        throw new Error("Google has not received a Picker callback");
      }
      pickerCallback(picked);
    },
  };
}

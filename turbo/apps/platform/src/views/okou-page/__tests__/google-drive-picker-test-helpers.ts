import { fireEvent, waitFor } from "@testing-library/react";
import { vi } from "vitest";
import type { TestContext } from "../../../signals/__tests__/test-helpers.ts";

const GOOGLE_API_SCRIPT = "https://apis.google.com/js/api.js";
const GOOGLE_IDENTITY_SCRIPT = "https://accounts.google.com/gsi/client";

interface GoogleAuthorization {
  readonly scope: string;
  readonly includeGrantedScopes: boolean | undefined;
  readonly grant: () => void;
  readonly deny: () => void;
}

/** Controllable external Google callbacks, with a disposable provider UI. */
export function installGoogleSdk(
  context: TestContext,
  { loaded = true }: { readonly loaded?: boolean } = {},
) {
  const picked: google.picker.ResponseObject = {
    action: "picked",
    docs: [
      {
        id: "selected-file",
        name: "Planning brief",
        mimeType: "application/pdf",
      },
    ],
  };
  let authorization = context.mocks.deferred<GoogleAuthorization>();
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
  const accounts = {
    oauth2: {
      initTokenClient: (options: google.accounts.oauth2.TokenClientConfig) => {
        const respond = (error: string) => {
          options.callback({
            access_token: "test-only-browser-token",
            expires_in: "3600",
            hd: "",
            prompt: "select_account",
            token_type: "Bearer",
            scope: options.scope,
            state: "",
            error,
            error_description: "",
            error_uri: "",
          });
        };
        return {
          requestAccessToken: () => {
            authorization.resolve({
              scope: options.scope,
              includeGrantedScopes: options.include_granted_scopes,
              grant: () => {
                respond("");
              },
              deny: () => {
                respond("access_denied");
              },
            });
          },
        };
      },
      hasGrantedAllScopes: (
        response: google.accounts.oauth2.TokenResponse,
        scope: string,
      ) => {
        return response.scope.split(" ").includes(scope);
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
  if (!loaded) {
    const append = document.head.append.bind(document.head);
    vi.spyOn(document.head, "append").mockImplementation((...nodes) => {
      for (const node of nodes) {
        if (
          node instanceof HTMLScriptElement &&
          [GOOGLE_API_SCRIPT, GOOGLE_IDENTITY_SCRIPT].includes(node.src)
        ) {
          // Keep real script nodes/listeners without letting happy-dom fetch
          // or execute Google code. Tests deliver the browser load event.
          node.type = "application/json";
        }
      }
      append(...nodes);
    });
  }

  return {
    get authorization() {
      return authorization.promise;
    },
    nextAuthorization: () => {
      authorization = context.mocks.deferred<GoogleAuthorization>();
      return authorization.promise;
    },
    script: async (kind: "api" | "identity") => {
      const src = kind === "api" ? GOOGLE_API_SCRIPT : GOOGLE_IDENTITY_SCRIPT;
      return await waitFor(() => {
        const script = document.head.querySelector<HTMLScriptElement>(
          `script[src="${src}"]`,
        );
        if (!script) {
          throw new Error(`Expected the ${kind} Google SDK script request`);
        }
        return script;
      });
    },
    loadApi: (script: HTMLScriptElement) => {
      vi.stubGlobal("gapi", api);
      fireEvent.load(script);
    },
    loadIdentity: (script: HTMLScriptElement) => {
      vi.stubGlobal("google", { accounts });
      fireEvent.load(script);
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

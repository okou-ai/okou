import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "./auth.ts";
import { searchParams$ } from "./route.ts";
import { onRef } from "./utils.ts";

// Only editable display metadata can be carried back to the same editor.
// Passwords, private keys, certificate inputs and access policies stay in their form.
const fieldNames = [
  "displayName",
  "host",
  "port",
  "credentialName",
  "username",
  "accessName",
  "tailscaleName",
  "tailscaleTags",
] as const;

type Field = (typeof fieldNames)[number];
interface FormDraft {
  readonly version: string;
  readonly formId: string;
  readonly route?: string;
  readonly restoredFor?: object;
  readonly values: Partial<Record<Field, string>>;
}

const draft$ = state<FormDraft | null>(null);
const directoryObject$ = computed((get) => {
  const params = get(searchParams$);
  const resource = params.get("remoteResource");
  const scopedResource =
    resource && !resource.startsWith("ssh:") && !resource.startsWith("vnc:")
      ? resource
      : null;
  return (
    scopedResource ??
    params.get("remoteCredential") ??
    params.get("networkEdit") ??
    (params.has("network") ? "new-network" : null)
  );
});

const clearDraftOnUnmount$ = command(
  ({ set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(draft$, null);
      },
      { once: true },
    );
  },
);

// Each selected object and signed-in session owns one callback ref.
export const remoteDraftBoundary$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(directoryObject$);
  return onRef(clearDraftOnUnmount$);
});

export function remoteFormVersion(dialog: {
  readonly kind: string;
  readonly connection?: {
    readonly id: string;
    readonly generation: number;
  } | null;
  readonly credential?: {
    readonly id: string;
    readonly revision: number;
  } | null;
  readonly config?: { readonly id: string; readonly revision: number } | null;
}) {
  if (dialog.connection) {
    return [
      dialog.kind,
      dialog.connection.id,
      dialog.connection.generation,
    ].join(":");
  }
  const record = dialog.credential ?? dialog.config;
  return record
    ? [dialog.kind, record.id, record.revision].join(":")
    : dialog.kind;
}

function editableField(form: HTMLFormElement, name: Field) {
  const input = form.elements.namedItem(name);
  return input instanceof HTMLInputElement &&
    !input.matches(":disabled") &&
    (input.type === "text" || input.type === "number")
    ? input
    : null;
}

export const rememberRemoteFormDraft$ = command(
  ({ set }, form: HTMLFormElement) => {
    const version = form.dataset.draftVersion;
    if (version === undefined) {
      return;
    }
    const values: FormDraft["values"] = {};
    for (const name of fieldNames) {
      const field = editableField(form, name);
      if (field) {
        values[name] = field.value;
      }
    }
    set(draft$, {
      version,
      formId: form.id,
      route: form.dataset.draftRoute,
      values,
    });
  },
);

export const restoreRemoteFormDraft$ = command(
  ({ get, set }, form: HTMLFormElement, dialog: object | null) => {
    const draft = get(draft$);
    if (
      !dialog ||
      !draft ||
      draft.formId !== form.id ||
      draft.version !== form.dataset.draftVersion
    ) {
      return;
    }
    if (draft.restoredFor && draft.restoredFor !== dialog) {
      set(draft$, null);
      return;
    }
    // StrictMode can reattach a form ref. Replay only in the editor that resumed this draft.
    if (!draft.restoredFor) {
      set(draft$, { ...draft, restoredFor: dialog });
    }
    const sameRoute = draft.route === form.dataset.draftRoute;
    for (const name of fieldNames) {
      if (
        !sameRoute &&
        (name === "host" || name === "port" || name === "username")
      ) {
        continue;
      }
      const field = editableField(form, name);
      const value = draft.values[name];
      if (field && value !== undefined) {
        field.value = value;
      }
    }
    // VNC also tracks its destination in the route editor for live validation.
    return sameRoute ? draft.values.host : undefined;
  },
);

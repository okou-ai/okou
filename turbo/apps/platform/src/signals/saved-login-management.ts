import { command } from "ccstate";
import { createSshCredentialRequestSchema } from "@okouai/api-contracts/validators/ssh-credentials";
import { createVncCredentialRequestSchema } from "@okouai/api-contracts/validators/vnc-credentials";
import { accept } from "../lib/accept.ts";
import {
  remoteLoginPicker$,
  savedLoginAction$,
  setSavedLoginAction$,
  type RemoteLoginProtocol,
  type SavedLoginDraft,
} from "./remote-login.ts";
import {
  applySshLoginRename$,
  chooseSshCredential$,
  invalidateSsh$,
  sshClients$,
  sshCredentialEditor$,
  sshCredentialFromForm,
} from "./ssh.ts";
import {
  applyVncLoginRename$,
  chooseVncCredential$,
  invalidateVnc$,
  vncClients$,
  vncCredentialSelection$,
  vncCredentialFromForm,
  vncProfile$,
} from "./vnc.ts";
import { onRef, resetSignal } from "./utils.ts";

const resetSave$ = resetSignal();
export const mountSavedLoginForm$ = onRef(
  command(({ set }, form: HTMLFormElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        form.reset();
        set(resetSave$);
      },
      { once: true },
    );
  }),
);

function loginName(form: HTMLFormElement) {
  const input = form.elements.namedItem("credentialName");
  if (!(input instanceof HTMLInputElement)) {
    throw new Error("Missing credential name");
  }
  return input.value.trim();
}

const saveOptions = { showErrorToast: false } as const;
const createStatuses = [201, 204, 400, 404, 409, 500] as const;
interface SaveResult {
  readonly status: number;
  readonly code?: string;
}
function assertActiveLogin(
  current: SavedLoginDraft | null,
  action: SavedLoginDraft,
) {
  if (current?.instanceId !== action.instanceId) {
    throw new DOMException("Saved login dialog closed", "AbortError");
  }
}

const createLogin$ = command(
  async (
    { get },
    protocol: RemoteLoginProtocol,
    action: SavedLoginDraft,
    form: HTMLFormElement,
    signal: AbortSignal,
  ): Promise<SaveResult> => {
    const fetchOptions = { signal };
    if (protocol === "ssh") {
      const { credentials } = await get(sshClients$);
      signal.throwIfAborted();
      assertActiveLogin(get(savedLoginAction$), action);
      const body = createSshCredentialRequestSchema.safeParse(
        sshCredentialFromForm(form, { method: action.sshMethod }),
      );
      if (!body.success) {
        return { status: 400 };
      }
      const result = await accept(
        credentials.create({
          body: { ...body.data, id: action.instanceId },
          fetchOptions,
        }),
        [...createStatuses],
        signal,
        saveOptions,
      );
      return result.status === 201 || result.status === 204
        ? { status: result.status }
        : { status: result.status, code: result.body.error.code };
    }
    const { credentials } = await get(vncClients$);
    signal.throwIfAborted();
    assertActiveLogin(get(savedLoginAction$), action);
    const body = createVncCredentialRequestSchema.safeParse(
      vncCredentialFromForm(form, get(vncProfile$)),
    );
    if (!body.success) {
      return { status: 400 };
    }
    const result = await accept(
      credentials.create({
        body: { ...body.data, id: action.instanceId },
        fetchOptions,
      }),
      [...createStatuses],
      signal,
      saveOptions,
    );
    return result.status === 201 || result.status === 204
      ? { status: result.status }
      : { status: result.status, code: result.body.error.code };
  },
);

const changeLogin$ = command(
  async (
    { get, set },
    protocol: RemoteLoginProtocol,
    action: Extract<SavedLoginDraft, { readonly credential: unknown }>,
    form: HTMLFormElement,
    signal: AbortSignal,
  ): Promise<SaveResult> => {
    const { credentials } =
      protocol === "ssh" ? await get(sshClients$) : await get(vncClients$);
    signal.throwIfAborted();
    assertActiveLogin(get(savedLoginAction$), action);
    const { id, revision } = action.credential;
    const request = {
      params: { credentialId: id },
      body: { expectedRevision: revision },
      fetchOptions: { signal },
    };
    if (action.kind === "delete") {
      const result = await accept(
        credentials.delete(request),
        [204, 400, 404, 409, 500],
        signal,
        saveOptions,
      );
      signal.throwIfAborted();
      assertActiveLogin(get(savedLoginAction$), action);
      if (result.status !== 204) {
        return { status: result.status, code: result.body.error.code };
      }
      const selected =
        protocol === "ssh"
          ? get(sshCredentialEditor$).selection
          : get(vncCredentialSelection$);
      if (selected === id) {
        set(
          protocol === "ssh" ? chooseSshCredential$ : chooseVncCredential$,
          "new",
        );
      }
      return { status: 204 };
    }
    const result = await accept<
      Awaited<ReturnType<typeof credentials.update>>,
      200 | 400 | 404 | 409 | 500
    >(
      credentials.update({
        ...request,
        body: { ...request.body, name: loginName(form) },
      }),
      [200, 400, 404, 409, 500],
      signal,
      saveOptions,
    );
    signal.throwIfAborted();
    assertActiveLogin(get(savedLoginAction$), action);
    if (result.status !== 200) {
      return { status: result.status, code: result.body.error.code };
    }
    set(
      protocol === "ssh" ? applySshLoginRename$ : applyVncLoginRename$,
      revision,
      result.body,
    );
    return { status: 200 };
  },
);

export const dismissPickedLogin$ = command(
  ({ get, set }, uncertain: boolean) => {
    const protocol = get(remoteLoginPicker$);
    if (uncertain && protocol) {
      set(protocol === "ssh" ? invalidateSsh$ : invalidateVnc$);
    }
    set(setSavedLoginAction$, null);
  },
);

export const savePickedLogin$ = command(
  async ({ get, set }, form: HTMLFormElement, parentSignal: AbortSignal) => {
    const action = get(savedLoginAction$);
    const protocol = get(remoteLoginPicker$);
    if (!action || !protocol) {
      return;
    }
    const signal = set(resetSave$, parentSignal);
    const result =
      action.kind === "create"
        ? await set(createLogin$, protocol, action, form, signal)
        : await set(changeLogin$, protocol, action, form, signal);
    signal.throwIfAborted();
    if (get(savedLoginAction$)?.instanceId !== action.instanceId) {
      return;
    }
    if (result.status < 300 || result.status === 404 || result.status === 409) {
      set(protocol === "ssh" ? invalidateSsh$ : invalidateVnc$);
    }
    if (result.status < 300) {
      set(setSavedLoginAction$, null);
    }
    return result;
  },
);

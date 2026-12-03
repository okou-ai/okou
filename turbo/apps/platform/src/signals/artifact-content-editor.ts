import { sha256 } from "@noble/hashes/sha2.js";
import { command, state, computed } from "ccstate";
import { createElement } from "react";
import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import type { EditableArtifactContent } from "@okouai/api-contracts/contracts/artifact-access";
import { apiClient$ } from "./api-client.ts";
import { clerk$ } from "./auth.ts";
import { navigateTo$, pathParams$ } from "./route.ts";
import { i18n } from "../i18n/index.ts";
import { updatePage$ } from "./react-router.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { fetchResource, uploadResource } from "../lib/resource-fetch.ts";
import { accept } from "../lib/accept.ts";
import { ArtifactContentEditor } from "../views/shared-artifact-page/artifact-content-editor.tsx";

type EditorFeedback = "conflict" | "revoked" | "failed" | "saved" | null;

async function checksum(file: Blob, signal: AbortSignal) {
  const digest = sha256.create();
  const chunkSize = 4 * 1024 * 1024;
  for (let offset = 0; offset < file.size; offset += chunkSize) {
    signal.throwIfAborted();
    digest.update(
      new Uint8Array(
        await file.slice(offset, offset + chunkSize).arrayBuffer(),
      ),
    );
  }
  signal.throwIfAborted();
  return Array.from(digest.digest(), (byte) => {
    return byte.toString(16).padStart(2, "0");
  }).join("");
}

type EditableFile = Extract<EditableArtifactContent, { kind: "file" }>;

export function createArtifactContentEditor(
  content: EditableFile,
  initialText: string | null,
) {
  const text$ = state(initialText);
  const savedText$ = state(initialText);
  const files$ = state<readonly File[]>([]);
  const feedback$ = state<EditorFeedback>(null);
  const revision$ = state(content.revision);
  const prepared$ = state<string | null>(null);
  const dirty$ = computed((get) => {
    return (
      get(files$).length > 0 ||
      (get(text$) !== get(savedText$) && get(text$) !== null)
    );
  });
  const select$ = command(({ set }, files: readonly File[]) => {
    set(files$, files);
    set(prepared$, null);
    set(feedback$, null);
  });
  const change$ = command(({ set }, text: string) => {
    set(text$, text);
    set(files$, []);
    set(prepared$, null);
    set(feedback$, null);
  });
  const save$ = command(async ({ get, set }, signal: AbortSignal) => {
    if (!get(dirty$)) {
      return;
    }
    set(feedback$, null);
    const api = get(apiClient$)(artifactAccessContract);
    const params = { artifactId: content.artifactId };
    let editId = get(prepared$);
    if (!editId) {
      const body =
        get(files$)[0] ??
        new File([get(text$) ?? ""], content.filename, {
          type: content.contentType,
        });
      const digest = await checksum(body, signal);
      signal.throwIfAborted();
      const prepared = await accept(
        api.prepareContentEdit({
          params,
          body: {
            baseRevision: get(revision$),
            content: { kind: "file", size: body.size, sha256: digest },
          },
          fetchOptions: { signal },
        }),
        [200, 403, 404, 409],
        signal,
      );
      if (prepared.status !== 200) {
        set(feedback$, prepared.status === 409 ? "conflict" : "revoked");
        return;
      }
      const [upload] = prepared.body.uploads;
      if (prepared.body.uploads.length !== 1 || upload?.path !== "/") {
        throw new Error("Expected one signed upload for the file revision");
      }
      const status = await uploadResource(
        upload.url,
        body,
        upload.headers,
        {
          file_id: content.artifactId,
          file_size: body.size,
          part_number: 1,
          part_count: 1,
          attempt: 1,
        },
        signal,
      );
      if (status < 200 || status >= 300) {
        throw new Error("Could not upload artifact revision");
      }
      editId = prepared.body.editId;
      set(prepared$, editId);
    }
    const committed = await accept(
      api.commitContentEdit({
        params: { ...params, editId },
        body: undefined,
        fetchOptions: { signal },
      }),
      [200, 403, 404, 409],
      signal,
    );
    if (committed.status !== 200) {
      set(feedback$, committed.status === 409 ? "conflict" : "revoked");
      return;
    }
    set(revision$, committed.body.revision);
    if (get(files$).length) {
      set(text$, null);
    }
    set(savedText$, get(text$));
    set(files$, []);
    set(prepared$, null);
    set(feedback$, "saved");
  });
  return {
    content,
    text$,
    files$,
    feedback$,
    dirty$,
    select$,
    change$,
    save$,
  };
}
export type ArtifactContentEditorSession = ReturnType<
  typeof createArtifactContentEditor
>;

const loadEditor$ = command(
  async (
    _,
    item: EditableFile | null,
    replacement: ArtifactContentEditorSession | null,
    signal: AbortSignal,
  ) => {
    if (
      !item ||
      (item.size ?? Infinity) > 2 * 1024 * 1024 ||
      !(
        /^text\//i.test(item.contentType) ||
        /\.(md|txt|json|csv|ya?ml)$/i.test(item.filename)
      )
    ) {
      return replacement;
    }
    const original = await fetchResource(item.url, {}, signal);
    signal.throwIfAborted();
    if (!original.ok) {
      throw new Error("Could not read the original artifact text");
    }
    const text = await original.text();
    signal.throwIfAborted();
    return createArtifactContentEditor(item, text);
  },
);
export const setupArtifactContentEditor$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const artifactId = String(get(pathParams$)?.artifactId ?? "");
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const api = get(apiClient$)(artifactAccessContract);
    const response = await accept(
      api.getEditableContent({
        params: { artifactId },
        fetchOptions: { signal, cache: "no-store" },
      }),
      [200, 400, 401, 403, 404],
      signal,
    );
    const item = response.status === 200 ? response.body : null;
    if (item && clerk.user && clerk.organization) {
      await accept(
        api.visitEditorLink({
          params: { artifactId },
          body: undefined,
          fetchOptions: { signal },
        }),
        [200, 401, 403, 404],
        signal,
      );
    }
    signal.throwIfAborted();
    if (item?.kind === "site") {
      const prompt = i18n.t(
        ($) => {
          return $.artifacts.editor.sitePrompt;
        },
        { site: item.publicSlug, revision: item.revision },
      );
      await set(
        navigateTo$,
        "/",
        { searchParams: new URLSearchParams({ prompt }), replace: true },
        signal,
      );
      return;
    }
    const replacement = item ? createArtifactContentEditor(item, null) : null;
    const loading = set(loadEditor$, item, replacement, signal);
    const editor$ = computed(() => {
      return loading;
    });
    set(
      updatePage$,
      createElement(ArtifactContentEditor, { editor$, replacement }),
    );
    await set(hideAppSkeleton$, signal);
  },
);

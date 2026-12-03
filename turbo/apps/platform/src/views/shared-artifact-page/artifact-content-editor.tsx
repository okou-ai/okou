import type { Computed } from "ccstate";
import { useLoadableSet } from "ccstate-react/experimental";
import { useLoadable, useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button, buttonVariants } from "@okouai/ui";
import { Loader2 } from "lucide-react";
import type { ArtifactContentEditorSession } from "../../signals/artifact-content-editor.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

function EditorForm({
  session,
  sourceReadFailed,
}: {
  readonly session: ArtifactContentEditorSession;
  readonly sourceReadFailed: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const dirty = useGet(session.dirty$);
  const text = useGet(session.text$);
  const files = useGet(session.files$);
  const latestFeedback = useGet(session.feedback$);
  const select = useSet(session.select$);
  const change = useSet(session.change$);
  const [operation, save] = useLoadableSet(session.save$);
  const saving = operation.state === "loading";
  const feedback = operation.state === "hasError" ? "failed" : latestFeedback;
  const messages = {
    conflict: t(($) => {
      return $.artifacts.editor.conflict;
    }),
    revoked: t(($) => {
      return $.artifacts.editor.revoked;
    }),
    failed: t(($) => {
      return $.artifacts.editor.failed;
    }),
    saved: t(($) => {
      return $.artifacts.editor.saved;
    }),
  };
  const folder = session.content.kind === "site";
  return (
    <main className="mx-auto flex min-h-dvh w-full max-w-3xl flex-col gap-5 px-5 py-8">
      <header className="flex items-start justify-between gap-4 border-b pb-4">
        <div>
          <p className="text-sm text-muted-foreground">
            {t(($) => {
              return $.artifacts.editor.edit;
            })}
          </p>
          <h1 className="break-words text-xl font-semibold">
            {session.content.title}
          </h1>
        </div>
        <a
          className={buttonVariants({ variant: "neutral", size: "sm" })}
          href={session.content.viewUrl}
        >
          {t(($) => {
            return $.artifacts.editor.original;
          })}
        </a>
      </header>
      {sourceReadFailed && !files.length && feedback !== "saved" && (
        <p role="alert" className="text-sm">
          {t(($) => {
            return $.artifacts.editor.sourceReadFailed;
          })}
        </p>
      )}
      {text !== null && !files.length && (
        <textarea
          className="min-h-80 w-full flex-1 resize-y rounded-lg border bg-background p-4 font-mono text-sm"
          aria-label={t(($) => {
            return $.artifacts.editor.content;
          })}
          value={text}
          disabled={saving}
          onChange={(event) => {
            return change(event.currentTarget.value);
          }}
        />
      )}
      <label className="flex flex-col gap-2 text-sm font-medium">
        {folder
          ? t(($) => {
              return $.artifacts.editor.folder;
            })
          : t(($) => {
              return $.artifacts.editor.replacement;
            })}
        <input
          type="file"
          multiple={folder}
          {...(folder ? { webkitdirectory: "" } : {})}
          disabled={saving}
          className="rounded-lg border bg-background p-2 text-sm file:mr-3 file:rounded-md file:border-0 file:bg-nested-fill file:px-2 file:py-1"
          onChange={(event) => {
            return select(Array.from(event.currentTarget.files ?? []));
          }}
        />
      </label>
      {feedback && (
        <p role={feedback === "saved" ? "status" : "alert"} className="text-sm">
          {messages[feedback]}
        </p>
      )}
      <div>
        <Button
          disabled={
            !dirty ||
            saving ||
            feedback === "revoked" ||
            feedback === "conflict"
          }
          onClick={() => {
            return detach(save(signal), Reason.DomCallback);
          }}
        >
          {saving && <Loader2 className="size-4 animate-spin" />}
          {t(($) => {
            return $.artifacts.editor.save;
          })}
        </Button>
      </div>
    </main>
  );
}
export function ArtifactContentEditor({
  editor$,
  replacement,
}: {
  readonly editor$: Computed<Promise<ArtifactContentEditorSession | null>>;
  readonly replacement: ArtifactContentEditorSession | null;
}) {
  const { t } = useTranslation();
  const result = useLoadable(editor$);
  if (result.state === "loading") {
    return (
      <main aria-busy="true" className="mx-auto max-w-3xl px-5 py-8">
        <div className="h-36 animate-pulse rounded-lg bg-muted" />
      </main>
    );
  }
  const session = result.state === "hasData" ? result.data : replacement;
  return session ? (
    <EditorForm
      session={session}
      sourceReadFailed={result.state === "hasError"}
    />
  ) : (
    <main className="mx-auto max-w-xl px-5 py-12">
      <h1 className="text-xl font-semibold">
        {t(($) => {
          return $.artifacts.editor.unavailable;
        })}
      </h1>
    </main>
  );
}

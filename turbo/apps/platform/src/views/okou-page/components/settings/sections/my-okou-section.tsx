import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  Button,
  buttonVariants,
  Skeleton,
  surfaceVariants,
} from "@okouai/ui";
import { skillsInMyOkou$ } from "../../../../../signals/external/feature-switch.ts";
import { ROUTES } from "../../../../../signals/route-paths.ts";
import { Link } from "../../../../router/link.tsx";
import {
  myOkouSignals$,
  type MyOkouSignals,
} from "../../../../../signals/my-okou.ts";
import {
  closeSettingsModal$,
  myOkouTab$,
  setMyOkouTab$,
  settingsActionSignal$,
} from "../../../../../signals/okou-page/settings/settings-dialog.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { TiptapInstructionsEditor } from "../../../tiptap-instructions-editor.tsx";
import { UnsavedBar } from "../../../unsaved-bar.tsx";
import { InstructionsConflict } from "../../../instructions-conflict.tsx";

import { ProactiveSection } from "./proactive-section.tsx";

export function MyOkouSection() {
  const { t } = useTranslation();
  const tab = useGet(myOkouTab$);
  const skillsInMyOkou = useGet(skillsInMyOkou$);
  const closeSettings = useSet(closeSettingsModal$);
  const setTab = useSet(setMyOkouTab$);
  const signal = useGet(settingsActionSignal$);
  return (
    <Tabs
      value={tab}
      onValueChange={(tab) => {
        if (signal && (tab === "proactive" || tab === "instructions")) {
          detach(setTab(tab, signal), Reason.DomCallback);
        }
      }}
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <TabsList
          aria-label={t(($) => {
            return $.myOkou.title;
          })}
        >
          <TabsTrigger value="proactive">
            {t(($) => {
              return $.settings.dialog.sections.proactiveLearning.title;
            })}
          </TabsTrigger>
          <TabsTrigger value="instructions">
            {t(($) => {
              return $.myOkou.instructions;
            })}
          </TabsTrigger>
        </TabsList>
        {skillsInMyOkou && (
          <Link
            pathname={ROUTES.workflows}
            beforeNavigate={closeSettings}
            className={buttonVariants({ variant: "outline", size: "sm" })}
          >
            {t(($) => {
              return $.workflows.list.title;
            })}
            <ArrowRight aria-hidden="true" size={14} />
          </Link>
        )}
      </div>
      <TabsContent value="proactive" className="mt-4">
        <ProactiveSection />
      </TabsContent>
      <TabsContent value="instructions" className="mt-4">
        <InstructionsSection />
      </TabsContent>
    </Tabs>
  );
}

function InstructionsSection() {
  const signals = useGet(myOkouSignals$);

  return (
    <section>
      {signals ? (
        <PersonalInstructions signals={signals} />
      ) : (
        <LoadingInstructions />
      )}
    </section>
  );
}

function LoadingInstructions() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-busy="true"
      aria-label={t(($) => {
        return $.settings.shared.loading;
      })}
    >
      <div
        aria-hidden="true"
        className={surfaceVariants({
          className: "overflow-hidden",
        })}
      >
        <div className="min-h-[200px] space-y-4 px-4 py-5">
          <Skeleton className="h-5 w-40" />
          <Skeleton className="h-3 w-full" />
          <Skeleton className="h-3 w-5/6" />
          <Skeleton className="h-3 w-2/3" />
        </div>
        <div className="mx-4 border-t border-t-gray-400 pt-2 pb-3">
          <Skeleton className="h-4 w-28" />
        </div>
      </div>
    </div>
  );
}

function PersonalInstructions({
  signals,
}: {
  readonly signals: MyOkouSignals;
}) {
  const { t } = useTranslation();
  const saved = useLastLoadable(signals.saved$);
  const draft = useGet(signals.draft$);
  const saveConflict = useGet(signals.conflict$);
  const conflict =
    saveConflict ||
    (draft !== null &&
      saved.state === "hasData" &&
      draft.version !== saved.data.version);
  const discard = useSet(signals.discard$);
  const signal = useGet(settingsActionSignal$);
  const [result, save] = useLoadableSet(signals.save$);
  const [reloadResult, reloadLatest] = useLoadableSet(signals.reloadLatest$);
  const saving = result.state === "loading" || reloadResult.state === "loading";
  const dirty = draft !== null;
  if (!signal) {
    return null;
  }
  return (
    <div className="flex flex-col">
      <PersonalInstructionsEditor signals={signals} disabled={saving} />
      {draft !== null &&
        (result.state === "hasError" || reloadResult.state === "hasError") && (
          <p role="alert" className="mt-3 text-sm text-destructive">
            {t(($) => {
              return $.myOkou.saveError;
            })}
          </p>
        )}
      {conflict && (
        <InstructionsConflict
          loading={saving}
          onReload={() => {
            detach(reloadLatest(signal), Reason.DomCallback);
          }}
        />
      )}
      <InstructionsHints dirty={dirty} />
      {(dirty || saving) && (
        <UnsavedBar
          pinning="scrollport"
          saving={saving}
          saveDisabled={conflict || saved.state !== "hasData"}
          onDiscard={() => {
            if (conflict) {
              detach(reloadLatest(signal), Reason.DomCallback);
            } else {
              discard();
            }
          }}
          onSave={() => {
            detach(save(signal), Reason.DomCallback);
          }}
          saveLabel={
            saving
              ? t(($) => {
                  return $.myOkou.saving;
                })
              : t(($) => {
                  return $.myOkou.save;
                })
          }
          discardLabel={t(($) => {
            return $.myOkou.discard;
          })}
          message={t(($) => {
            return $.myOkou.unsaved;
          })}
        />
      )}
    </div>
  );
}

function PersonalInstructionsEditor({
  signals,
  disabled,
}: {
  readonly signals: MyOkouSignals;
  readonly disabled: boolean;
}) {
  const { t } = useTranslation();
  const saved = useLastLoadable(signals.saved$);
  const draft = useGet(signals.draft$);
  const revision = useGet(signals.revision$);
  const edit = useSet(signals.edit$);
  const retry = useSet(signals.retry$);
  const content =
    draft?.content ?? (saved.state === "hasData" ? saved.data.content : "");
  return (
    <>
      {saved.state === "loading" ? (
        <LoadingInstructions />
      ) : saved.state === "hasError" ? (
        <div role="alert" className="space-y-3 text-sm text-destructive">
          <p>
            {t(($) => {
              return $.myOkou.loadError;
            })}
          </p>
          <Button
            variant="outline"
            onClick={() => {
              retry();
            }}
          >
            {t(($) => {
              return $.myOkou.retry;
            })}
          </Button>
        </div>
      ) : (
        <TiptapInstructionsEditor
          key={`${revision}:${draft?.version ?? saved.data.version}`}
          initialContent={content}
          onChange={(value) => {
            edit(value, saved.data);
          }}
          disabled={disabled}
          ariaLabel={t(($) => {
            return $.myOkou.instructions;
          })}
          placeholder={t(($) => {
            return $.myOkou.placeholder;
          })}
          footerHint={t(($) => {
            return $.myOkou.markdown;
          })}
        />
      )}
    </>
  );
}

function InstructionsHints({ dirty }: { readonly dirty: boolean }) {
  const { t } = useTranslation();
  return (
    <>
      <p className="mt-3 text-sm text-muted-foreground">
        {t(($) => {
          return $.myOkou.timing;
        })}
      </p>
      {dirty && (
        <p className="mt-3 text-xs text-muted-foreground">
          {t(($) => {
            return $.myOkou.draftKept;
          })}
        </p>
      )}
    </>
  );
}

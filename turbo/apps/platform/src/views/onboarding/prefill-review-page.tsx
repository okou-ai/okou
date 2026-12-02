import { Button, Input, Textarea } from "@okouai/ui";
import { MARKETING_HANDOFF_PROMPT_MAX_CHARS } from "@okouai/api-contracts/validators/marketing-handoffs";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import type { PrefillReview } from "../../signals/onboarding/prefill-review.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

export function PrefillReviewPage({ review }: { review: PrefillReview }) {
  const { t } = useTranslation();
  const form = useGet(review.form$);
  const setForm = useSet(review.form$);
  const busy = useGet(review.busy$);
  const [result, submit] = useLoadableSet(review.submit$);
  const signal = useGet(pageSignal$);
  return (
    <main className="mx-auto flex min-h-screen max-w-2xl flex-col justify-center px-6 py-12">
      <h1 className="mb-6 text-2xl font-semibold">
        {t(($) => {
          return $.chat.newChat;
        })}
      </h1>
      {review.unavailable && (
        <p role="alert" className="mb-4 text-sm">
          {t(($) => {
            return $.onboarding.prefillUnavailable;
          })}
        </p>
      )}
      <form
        onSubmit={(event) => {
          event.preventDefault();
          detach(submit(signal), Reason.DomCallback);
        }}
      >
        <fieldset disabled={busy} className="flex flex-col gap-5">
          <label className="grid gap-2">
            {t(($) => {
              return $.activity.context.prompt;
            })}
            <Textarea
              rows={6}
              maxLength={MARKETING_HANDOFF_PROMPT_MAX_CHARS}
              value={form.prompt}
              onChange={(e) => {
                return setForm({ ...form, prompt: e.target.value });
              }}
            />
          </label>
          {review.files.length > 0 && (
            <fieldset className="grid gap-2">
              <legend>
                {t(($) => {
                  return $.chat.attachments.title;
                })}
              </legend>
              {review.files.map((file, index) => {
                return (
                  <label key={index} className="flex items-center gap-2">
                    <input
                      type="checkbox"
                      checked={form.indices.includes(index)}
                      onChange={(e) => {
                        return setForm({
                          ...form,
                          indices: e.target.checked
                            ? [...form.indices, index].sort((a, b) => {
                                return a - b;
                              })
                            : form.indices.filter((i) => {
                                return i !== index;
                              }),
                        });
                      }}
                    />
                    {file.filename}
                  </label>
                );
              })}
            </fieldset>
          )}
          {review.models.length > 0 && (
            <label className="grid gap-2">
              {t(($) => {
                return $.chat.composer.slashActions.model;
              })}
              <select
                className="rounded-md border bg-background p-2"
                value={form.model}
                onChange={(e) => {
                  return setForm({ ...form, model: e.target.value });
                }}
              >
                <option value="">
                  {t(($) => {
                    return $.settings.models.picker.inheritDefault;
                  })}
                </option>
                {review.models.map((model) => {
                  return (
                    <option key={model.value} value={model.value}>
                      {model.label}
                    </option>
                  );
                })}
              </select>
            </label>
          )}
          <label className="grid gap-2">
            {t(($) => {
              return $.chat.connectors.title;
            })}
            <Input
              value={form.connector}
              maxLength={200}
              pattern="[a-z0-9][a-z0-9\-]*(,[a-z0-9][a-z0-9\-]*)*"
              onChange={(e) => {
                return setForm({ ...form, connector: e.target.value });
              }}
            />
          </label>
          {result.state === "hasError" && (
            <p role="alert">
              {t(($) => {
                return $.onboarding.prefillSendFailed;
              })}
            </p>
          )}
          <Button
            type="submit"
            className="self-end"
            disabled={!form.prompt.trim() && !form.indices.length}
          >
            {t(($) => {
              return $.chat.actions.send;
            })}
          </Button>
        </fieldset>
      </form>
    </main>
  );
}

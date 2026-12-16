import { peopleContract } from "@okouai/api-contracts/client/people";
import type {
  PeopleForm,
  PeopleFormAnswers,
  PeopleFormAnswerValue,
  PeopleFormField,
} from "@okouai/api-contracts/contracts/people";
import {
  PEOPLE_FORM_PATH,
  parsePeopleFormRefParams,
} from "@okouai/core/people-workspace";
import { command, computed, state, type Command, type Computed } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { runChatActionCallback$ } from "./action-callback.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

export interface PeopleFormDescriptor {
  readonly formId: string;
  readonly originalUrl: string;
  readonly href: string;
}

export interface PeopleFormSignals extends PeopleFormDescriptor {
  readonly form$: Computed<Promise<PeopleForm | null>>;
  readonly draft$: Computed<Readonly<Record<string, PeopleFormAnswerValue>>>;
  readonly tagInputs$: Computed<Readonly<Record<string, string>>>;
  readonly submitting$: Computed<boolean>;
  readonly error$: Computed<string | null>;
  readonly setFieldValue$: Command<
    void,
    [key: string, value: PeopleFormAnswerValue]
  >;
  readonly setTagInput$: Command<void, [key: string, value: string]>;
  readonly toggleMultiOption$: Command<void, [key: string, value: string]>;
  readonly addTag$: Command<void, [key: string, tag: string]>;
  readonly removeTag$: Command<void, [key: string, tag: string]>;
  readonly submit$: Command<Promise<PeopleForm | null>, [AbortSignal]>;
  readonly dismiss$: Command<Promise<PeopleForm | null>, [AbortSignal]>;
  readonly refresh$: Command<void, []>;
}

export type PeopleFormCardSignalsRegistry = CardSignalsRegistry<
  PeopleFormDescriptor,
  PeopleFormSignals
>;

export function parsePeopleFormUrl(
  link: TrustedPlatformLink,
): PeopleFormDescriptor | null {
  const { url, value } = link;
  if (url.pathname !== PEOPLE_FORM_PATH || url.username || url.password) {
    return null;
  }
  const formId = parsePeopleFormRefParams(url.searchParams, url.hash);
  return formId === null
    ? null
    : { formId, originalUrl: value, href: `${url.pathname}${url.search}` };
}

function buildInitialDraft(
  fields: readonly PeopleFormField[],
): Record<string, PeopleFormAnswerValue> {
  const initial: Record<string, PeopleFormAnswerValue> = {};
  for (const field of fields) {
    if (field.defaultValue !== undefined) {
      initial[field.key] = Array.isArray(field.defaultValue)
        ? [...field.defaultValue]
        : field.defaultValue;
    } else if (field.type === "multi_select" || field.type === "tags") {
      initial[field.key] = [];
    } else {
      initial[field.key] = "";
    }
  }
  return initial;
}

function formatSubmittedAnswersSummary(
  form: PeopleForm,
  answers: PeopleFormAnswers,
): string {
  const lines = form.fields
    .map((field) => {
      const value = answers[field.key];
      if (value === undefined) {
        return null;
      }
      if (Array.isArray(value)) {
        if (value.length === 0) {
          return null;
        }
        const labels = value.map((v) => {
          return (
            field.options?.find((opt) => {
              return opt.value === v;
            })?.label ?? v
          );
        });
        return `- ${field.label}: ${labels.join(", ")}`;
      }
      if (typeof value === "string" && value.trim().length === 0) {
        return null;
      }
      const display =
        typeof value === "string"
          ? (field.options?.find((opt) => {
              return opt.value === value;
            })?.label ?? value)
          : String(value);
      return `- ${field.label}: ${display}`;
    })
    .filter((line): line is string => {
      return line !== null;
    });

  return [
    `Submitted criteria form "${form.title}" (formId: ${form.id}):`,
    ...lines,
  ].join("\n");
}

function createFormMutationCommands(deps: {
  readonly form$: Computed<Promise<PeopleForm | null>>;
  readonly draft$: Computed<Readonly<Record<string, PeopleFormAnswerValue>>>;
  readonly override$: ReturnType<typeof state<PeopleForm | null>>;
  readonly submittingState$: ReturnType<typeof state<boolean>>;
  readonly errorState$: ReturnType<typeof state<string | null>>;
  readonly ensureDefaults$: Command<void, [PeopleForm]>;
}) {
  const {
    form$,
    draft$,
    override$,
    submittingState$,
    errorState$,
    ensureDefaults$,
  } = deps;

  const submit$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<PeopleForm | null> => {
      const form = await get(form$);
      signal.throwIfAborted();
      if (!form || form.status !== "pending") {
        return form;
      }
      set(ensureDefaults$, form);
      const answers: PeopleFormAnswers = {
        ...buildInitialDraft(form.fields),
        ...get(draft$),
      };

      set(submittingState$, true);
      set(errorState$, null);
      const result = await accept(
        get(apiClient$)(peopleContract).submitForm({
          params: { formId: form.id },
          body: { answers },
          fetchOptions: { signal },
        }),
        [200],
        signal,
      ).finally(() => {
        set(submittingState$, false);
      });
      signal.throwIfAborted();
      set(override$, result.body.form);
      const summary = formatSubmittedAnswersSummary(result.body.form, answers);
      await set(
        runChatActionCallback$,
        {
          threadId: result.body.form.chatThreadId,
          callbackPrompt: summary,
        },
        signal,
      );
      return result.body.form;
    },
  );

  const dismiss$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<PeopleForm | null> => {
      const form = await get(form$);
      signal.throwIfAborted();
      if (!form || form.status !== "pending") {
        return form;
      }
      set(submittingState$, true);
      set(errorState$, null);
      const result = await accept(
        get(apiClient$)(peopleContract).dismissForm({
          params: { formId: form.id },
          body: undefined,
          fetchOptions: { signal },
        }),
        [200],
        signal,
      ).finally(() => {
        set(submittingState$, false);
      });
      signal.throwIfAborted();
      set(override$, result.body.form);
      return result.body.form;
    },
  );

  return { submit$, dismiss$ };
}

export function createPeopleFormSignals(
  descriptor: PeopleFormDescriptor,
): PeopleFormSignals {
  const version$ = state(0);
  const override$ = state<PeopleForm | null>(null);
  const draftEdits$ = state<Record<string, PeopleFormAnswerValue>>({});
  const tagInputsState$ = state<Record<string, string>>({});
  const submittingState$ = state(false);
  const errorState$ = state<string | null>(null);

  const fetched$ = computed(async (get): Promise<PeopleForm | null> => {
    get(version$);
    const result = await accept(
      get(apiClient$)(peopleContract).getForm({
        params: { formId: descriptor.formId },
      }),
      [200, 404],
    );
    if (result.status === 404) {
      return null;
    }
    return result.body.form;
  });

  const form$ = computed((get): Promise<PeopleForm | null> => {
    const overridden = get(override$);
    if (overridden !== null) {
      return Promise.resolve(overridden);
    }
    return get(fetched$);
  });

  const resolvedDefaults$ = state<Record<string, PeopleFormAnswerValue>>({});
  const ensureDefaults$ = command(({ get, set }, form: PeopleForm) => {
    if (Object.keys(get(resolvedDefaults$)).length === 0) {
      set(resolvedDefaults$, buildInitialDraft(form.fields));
    }
  });

  const draft$ = computed(
    (get): Readonly<Record<string, PeopleFormAnswerValue>> => {
      return { ...get(resolvedDefaults$), ...get(draftEdits$) };
    },
  );

  const { submit$, dismiss$ } = createFormMutationCommands({
    form$,
    draft$,
    override$,
    submittingState$,
    errorState$,
    ensureDefaults$,
  });

  return {
    ...descriptor,
    form$,
    draft$,
    tagInputs$: computed((get) => {
      return get(tagInputsState$);
    }),
    submitting$: computed((get) => {
      return get(submittingState$);
    }),
    error$: computed((get) => {
      return get(errorState$);
    }),
    setFieldValue$: command(
      ({ set }, key: string, value: PeopleFormAnswerValue) => {
        set(errorState$, null);
        set(draftEdits$, (prev) => {
          return { ...prev, [key]: value };
        });
      },
    ),
    setTagInput$: command(({ set }, key: string, value: string) => {
      set(tagInputsState$, (prev) => {
        return { ...prev, [key]: value };
      });
    }),
    toggleMultiOption$: command(({ get, set }, key: string, value: string) => {
      set(errorState$, null);
      const current = get(draft$)[key];
      const list = Array.isArray(current) ? current : [];
      const next = list.includes(value)
        ? list.filter((item) => {
            return item !== value;
          })
        : [...list, value];
      set(draftEdits$, (prev) => {
        return { ...prev, [key]: next };
      });
    }),
    addTag$: command(({ get, set }, key: string, tag: string) => {
      const trimmed = tag.trim();
      if (!trimmed) {
        return;
      }
      set(errorState$, null);
      set(tagInputsState$, (prev) => {
        return { ...prev, [key]: "" };
      });
      const current = get(draft$)[key];
      const list = Array.isArray(current) ? current : [];
      if (!list.includes(trimmed)) {
        set(draftEdits$, (prev) => {
          return { ...prev, [key]: [...list, trimmed] };
        });
      }
    }),
    removeTag$: command(({ get, set }, key: string, tag: string) => {
      set(errorState$, null);
      const current = get(draft$)[key];
      const list = Array.isArray(current) ? current : [];
      set(draftEdits$, (prev) => {
        return {
          ...prev,
          [key]: list.filter((item) => {
            return item !== tag;
          }),
        };
      });
    }),
    submit$,
    dismiss$,
    refresh$: command(({ set }) => {
      set(override$, null);
      set(version$, (v) => {
        return v + 1;
      });
    }),
  };
}

export function createPeopleFormCardSignalsRegistry(): PeopleFormCardSignalsRegistry {
  return createCardSignalsRegistry(
    (descriptor) => {
      return descriptor.formId;
    },
    (descriptor) => {
      return createPeopleFormSignals(descriptor);
    },
  );
}

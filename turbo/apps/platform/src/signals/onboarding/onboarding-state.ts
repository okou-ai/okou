import type { MarketingHandoffFile } from "@okouai/api-contracts/contracts/marketing-handoffs";
import {
  MARKETING_HANDOFF_MAX_FILE_BYTES,
  MARKETING_HANDOFF_MAX_FILES,
  MARKETING_HANDOFF_PROMPT_MAX_CHARS,
} from "@okouai/api-contracts/validators/marketing-handoffs";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  createDraftSignals,
  uploadFileToStorage$,
  type AttachmentFileInfo,
} from "../okou-page/chat-draft.ts";
import { pageVersion$ } from "../page-signal.ts";
import { locale$ } from "../locale.ts";
import { pastedTextFile$ } from "../pasted-text.ts";
import { defaultOnboardingOutputFormat } from "./onboarding-default-output-format.ts";
import {
  ONBOARDING_OUTPUT_FORMATS,
  onboardingOutputSuffix,
  type StartingPromptOutput,
  type OnboardingOutputFormat,
} from "./onboarding-output-format.ts";

export type OnboardingFile =
  MarketingHandoffFile | (AttachmentFileInfo & { readonly filename: string });

export function onboardingFileKey(file: OnboardingFile): string {
  return `${"id" in file ? file.id : file.hash}:${file.filename}`;
}

export interface OnboardingDraft {
  readonly prompt: string;
  readonly files: OnboardingFile[];
  readonly outputs: readonly OnboardingOutputFormat[];
  readonly multipleOutputs: boolean;
}

function emptyOnboardingDraft(): OnboardingDraft {
  return { prompt: "", outputs: [], multipleOutputs: false, files: [] };
}

const internalOnboardingDraft$ = state<OnboardingDraft>(emptyOnboardingDraft());

export const onboardingDraft$ = computed((get) => {
  return get(internalOnboardingDraft$);
});

export const onboardingPromptOutputs$ = computed(
  (get): readonly StartingPromptOutput[] => {
    get(locale$);
    return get(onboardingDraft$).outputs.map((format) => {
      const instruction = i18n.t(($) => {
        return $.onboarding.sourcesFirst.outputFormats.options[format]
          .instruction;
      });
      return { format, suffix: `\n\n${instruction}` };
    });
  },
);

export const onboardingPromptCharacterCount$ = computed((get) => {
  return (
    get(onboardingDraft$).prompt.length +
    get(onboardingPromptOutputs$).reduce((total, output) => {
      return total + onboardingOutputSuffix(output).length;
    }, 0)
  );
});

export const onboardingPromptTooLong$ = computed((get) => {
  return (
    get(onboardingPromptCharacterCount$) > MARKETING_HANDOFF_PROMPT_MAX_CHARS
  );
});

interface PastedFileUpload {
  readonly file: File;
  readonly attempt: string;
  readonly result: Promise<void>;
}

// Keep the source File until upload succeeds or the user explicitly removes it.
// A rejected operation must not silently discard text whose native paste we own.
const pastedFileUploads$ = state<PastedFileUpload[]>([]);
const pasteRejection$ = state<{
  readonly filename: string;
  readonly reason: "size" | "count";
} | null>(null);
export const onboardingPasteRejection$ = computed((get) => {
  return get(pasteRejection$);
});
export const hasUnresolvedOnboardingPastedFiles$ = computed((get) => {
  return get(pastedFileUploads$).length > 0;
});
export const onboardingPastedFileUploads$ = computed((get) => {
  return get(pastedFileUploads$).map((upload) => {
    return {
      file: upload.file,
      result$: computed(() => {
        return upload.result;
      }),
    };
  });
});

// The first request must not replace the member's saved workspace composer.
export const onboardingRequestDraft$ = computed((get) => {
  get(pageVersion$);
  get(authenticatedSessionKey$);
  return createDraftSignals();
});

const uploadOnboardingPastedFile$ = command(
  async (
    { get, set },
    file: File,
    attempt: string,
    signal: AbortSignal,
  ): Promise<void> => {
    const owner = get(authenticatedSessionKey$);
    const result = await set(
      uploadFileToStorage$,
      file,
      undefined,
      true,
      signal,
    );
    signal.throwIfAborted();
    if (owner !== get(authenticatedSessionKey$)) {
      throw new DOMException("Session changed", "AbortError");
    }
    if (
      !get(pastedFileUploads$).some((upload) => {
        return upload.file === file && upload.attempt === attempt;
      })
    ) {
      return;
    }
    set(internalOnboardingDraft$, (current) => {
      return {
        ...current,
        files: [...current.files, { ...result, filename: file.name }],
      };
    });
    set(pastedFileUploads$, (uploads) => {
      return uploads.filter((upload) => {
        return upload.file !== file;
      });
    });
  },
);

export const retryOnboardingPastedFile$ = command(
  ({ get, set }, file: File, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    if (
      !get(pastedFileUploads$).some((upload) => {
        return upload.file === file;
      })
    ) {
      return Promise.resolve();
    }
    const attempt = crypto.randomUUID();
    const result = set(uploadOnboardingPastedFile$, file, attempt, signal);
    set(pastedFileUploads$, (uploads) => {
      return uploads.map((upload) => {
        return upload.file === file ? { file, attempt, result } : upload;
      });
    });
    return result;
  },
);

/** A non-null operation means the textarea must prevent the native paste. */
export const pasteOnboardingText$ = command(
  (
    { get, set },
    text: string,
    hasFileItems: boolean,
    signal: AbortSignal,
  ): Promise<void> | null => {
    signal.throwIfAborted();
    set(pasteRejection$, null);
    const file = set(pastedTextFile$, text, hasFileItems);
    if (!file) {
      return null;
    }
    if (file.size > MARKETING_HANDOFF_MAX_FILE_BYTES) {
      set(pasteRejection$, { filename: file.name, reason: "size" });
      return null;
    }
    if (
      get(onboardingDraft$).files.length + get(pastedFileUploads$).length >=
      MARKETING_HANDOFF_MAX_FILES
    ) {
      set(pasteRejection$, { filename: file.name, reason: "count" });
      return null;
    }
    const attempt = crypto.randomUUID();
    const result = set(uploadOnboardingPastedFile$, file, attempt, signal);
    set(pastedFileUploads$, (uploads) => {
      return [...uploads, { file, attempt, result }];
    });
    return result;
  },
);

export const removeOnboardingPastedFile$ = command(({ set }, file: File) => {
  set(pastedFileUploads$, (uploads) => {
    return uploads.filter((upload) => {
      return upload.file !== file;
    });
  });
});

export const removeOnboardingFile$ = command(
  ({ set }, file: OnboardingFile) => {
    set(internalOnboardingDraft$, (current) => {
      return {
        ...current,
        files: current.files.filter((candidate) => {
          return onboardingFileKey(candidate) !== onboardingFileKey(file);
        }),
      };
    });
  },
);

export const editOnboardingPrompt$ = command(({ set }, prompt: string) => {
  set(internalOnboardingDraft$, (current) => {
    return { ...current, prompt };
  });
});

export const selectOnboardingPromptOutput$ = command(
  ({ set }, outputs: readonly OnboardingOutputFormat[]): void => {
    set(internalOnboardingDraft$, (current) => {
      return { ...current, outputs };
    });
  },
);

export const clearOnboardingPasteState$ = command(({ set }) => {
  set(pastedFileUploads$, []);
  set(pasteRejection$, null);
});

export const resetOnboardingDraft$ = command(({ set }) => {
  set(internalOnboardingDraft$, emptyOnboardingDraft());
  set(clearOnboardingPasteState$);
});

/** Select a task-shaped default once, independently of the editable task. */
export const hydrateOnboardingRoute$ = command(
  (
    { set },
    searchParams: URLSearchParams,
    handoff?: { prompt: string; files: MarketingHandoffFile[] },
  ) => {
    set(resetOnboardingDraft$);
    const prompt = handoff?.prompt ?? searchParams.get("prompt");
    if (prompt === null) {
      return;
    }
    const copy = i18n.t(
      ($) => {
        return $.onboarding.sourcesFirst.outputFormats;
      },
      { returnObjects: true },
    );
    // Strip known trailing instructions so a shared request submits each once.
    let task = prompt;
    const embedded: OnboardingOutputFormat[] = [];
    const trailingFormat = () => {
      return ONBOARDING_OUTPUT_FORMATS.find((candidate) => {
        return task.endsWith(`\n\n${copy.options[candidate].instruction}`);
      });
    };
    for (let format = trailingFormat(); format; format = trailingFormat()) {
      task = task.slice(0, -copy.options[format].instruction.length - 2);
      if (!embedded.includes(format)) {
        embedded.unshift(format);
      }
    }
    const requested = (searchParams.get("outputFormats") ?? "").split(",");
    const explicit = ONBOARDING_OUTPUT_FORMATS.filter((format) => {
      return requested.includes(format);
    });
    const preferred = explicit.length ? explicit : embedded;
    const defaultFormat = task.trim()
      ? defaultOnboardingOutputFormat(task)
      : null;
    const outputs = preferred.length
      ? preferred
      : defaultFormat
        ? [defaultFormat]
        : [];
    set(internalOnboardingDraft$, {
      prompt: task,
      outputs,
      multipleOutputs: preferred.length > 1,
      files: handoff?.files ?? [],
    });
  },
);

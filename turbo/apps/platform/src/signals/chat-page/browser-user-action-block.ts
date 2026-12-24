import {
  BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_BYTES,
  BROWSER_USER_ACTION_MAX_FILES,
  BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH,
  BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH,
  BROWSER_USER_ACTION_MAX_VALUE_LENGTH,
} from "@okouai/api-contracts/validators/browser-user-actions";
import { browserUserActionsContract } from "@okouai/api-contracts/client/browser-user-actions";
import type {
  BrowserUserActionApplyRequest,
  BrowserUserActionPrepareFileUploadRequest,
  BrowserUserActionResponse,
} from "@okouai/api-contracts/contracts/browser-user-actions";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";

import { accept } from "../../lib/accept.ts";
import { ApiError } from "../../lib/api-error.ts";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { setAblyLoop$ } from "../realtime.ts";
import { onRef, settle } from "../utils.ts";
import {
  runChatActionCallback$,
  type ChatActionCallbackIds,
} from "./action-callback.ts";
import {
  chatActionIdMatches,
  type ChatActionContext,
  type ChatActionParseResult,
} from "./chat-action-context.ts";
import {
  createCardSignalsRegistry,
  type CardSignalsRegistry,
} from "./card-signal-map.ts";
import type { TrustedPlatformLink } from "./trusted-platform-url.ts";

const REQUEST_TOKEN_PATTERN = /^vm0_browser_user_action_[A-Za-z0-9_-]{43}$/u;
export const BROWSER_INPUT_CANCELLATION_PROMPT =
  "The user cancelled the browser input request.";

type BrowserInputAction = Extract<
  BrowserUserActionResponse,
  { readonly kind: "input" }
>;
type BrowserUserAction = BrowserInputAction;

export interface BrowserUserActionDescriptor {
  readonly requestToken: string;
  readonly threadId: string;
  readonly callbackPrompt: string;
  readonly originalUrl: string;
}

export type BrowserUserActionRequestState =
  | { readonly kind: "action"; readonly action: BrowserUserAction }
  | { readonly kind: "expired" }
  | { readonly kind: "unavailable" };

interface BrowserSelectChoiceDraft {
  readonly optionIndexes: readonly number[];
  readonly optionSetFingerprint: string;
}

interface BrowserCheckboxDraft {
  readonly checked: boolean;
  readonly observedChecked: boolean;
}

interface BrowserRadioDraft {
  readonly memberIndex: number;
  readonly observedSelectedIndex: number;
  readonly groupFingerprint: string;
}

interface BrowserRangeDraft {
  readonly observedValue: string;
  readonly observedMin?: string;
  readonly observedMax?: string;
  readonly observedStep?: string;
  readonly value: string;
}

interface BrowserColorDraft {
  readonly observedColor: string;
  readonly value: string;
}

interface BrowserFileDraft {
  readonly files: readonly File[];
  readonly observedFingerprint: string;
}

// A request owns one draft. Each field retains its own observation so a
// website recheck cannot apply an edit to a different control.
export interface BrowserFieldDraft {
  readonly text?: string;
  readonly select?: BrowserSelectChoiceDraft;
  readonly checkbox?: BrowserCheckboxDraft;
  readonly radio?: BrowserRadioDraft;
  readonly range?: BrowserRangeDraft;
  readonly color?: BrowserColorDraft;
  readonly file?: BrowserFileDraft;
}
type BrowserDraft = ReadonlyMap<string, BrowserFieldDraft>;
type BrowserField = BrowserInputAction["fields"][number];

export interface BrowserUserActionSignals extends BrowserUserActionDescriptor {
  readonly request$: Computed<Promise<BrowserUserActionRequestState>>;
  readonly draft$: Computed<BrowserDraft>;
  readonly updateDraft$: Command<void, [string, BrowserFieldDraft]>;
  /**
   * The website check for a pending input form, or null when the website
   * cannot take this input. Evaluated only while a pending form reads it.
   */
  readonly entry$: Computed<Promise<BrowserInputEntry>>;
  readonly refreshEntry$: Command<void, []>;
  readonly subscribe$: Command<void, [AbortSignal]>;
  readonly clearDraftRef$: Command<
    (() => void) | undefined,
    [HTMLDivElement | null]
  >;
  readonly formRef$: Command<
    (() => void) | undefined,
    [HTMLFormElement | null]
  >;
  readonly submit$: Command<Promise<void>, [BrowserInputAction, AbortSignal]>;
  readonly cancel$: Command<Promise<void>, [AbortSignal]>;
}

export type BrowserInputEntry =
  | { readonly kind: "ready"; readonly action: BrowserInputAction }
  | { readonly kind: "unavailable" }
  /** The website refused submitted values; only a fresh check can recover. */
  | { readonly kind: "rejected" };

async function preflightBrowserUserAction(
  client: ApiClientFactory,
  descriptor: BrowserUserActionDescriptor,
): Promise<BrowserInputEntry> {
  const checked = await accept(
    client(browserUserActionsContract).preflight({
      params: { requestToken: descriptor.requestToken },
      body: {},
    }),
    [200, 403, 404, 409, 410, 502, 503],
  );
  return checked.status === 200 &&
    actionMatches(checked.body, descriptor) &&
    checked.body.kind === "input" &&
    checked.body.state === "pending"
    ? { kind: "ready", action: checked.body }
    : { kind: "unavailable" };
}

function createEntrySignals(descriptor: BrowserUserActionDescriptor): Pick<
  BrowserUserActionSignals,
  "entry$" | "refreshEntry$"
> & {
  readonly rejectEntry$: Command<void, []>;
} {
  // Opening the form asks for a fresh check; thread notifications
  // re-read the request without touching the website.
  const check$ = state({ revision: 0, rejected: false });
  const entry$ = computed(async (get): Promise<BrowserInputEntry> => {
    const { rejected } = get(check$);
    const client = get(apiClient$);
    return rejected
      ? { kind: "rejected" }
      : await preflightBrowserUserAction(client, descriptor);
  });
  const refreshEntry$ = command(({ set }) => {
    set(check$, ({ revision }) => {
      return { revision: revision + 1, rejected: false };
    });
  });
  const rejectEntry$ = command(({ set }) => {
    set(check$, ({ revision }) => {
      return { revision, rejected: true };
    });
  });
  return { entry$, refreshEntry$, rejectEntry$ };
}

type BrowserUserActionCardSignalsRegistry = CardSignalsRegistry<
  BrowserUserActionDescriptor,
  BrowserUserActionSignals
>;

function hasExactQuery(url: URL): boolean {
  const expected = ["threadId", "callbackPrompt"] as const;
  return (
    [...url.searchParams.keys()].every((key) => {
      return expected.includes(key as (typeof expected)[number]);
    }) &&
    expected.every((key) => {
      return url.searchParams.getAll(key).length === 1;
    })
  );
}

function hasValidBrowserUserActionClaims(
  threadId: string,
  context: ChatActionContext | undefined,
): boolean {
  return (
    chatActionIdMatches(threadId, threadId) &&
    (!context || chatActionIdMatches(threadId, context.threadId))
  );
}

function hasValidBrowserUserActionParts(args: {
  readonly requestToken: string;
  readonly callbackPrompt: string;
  readonly threadId: string;
  readonly url: URL;
  readonly context: ChatActionContext | undefined;
}): boolean {
  return (
    REQUEST_TOKEN_PATTERN.test(args.requestToken) &&
    hasExactQuery(args.url) &&
    hasValidBrowserUserActionClaims(args.threadId, args.context) &&
    args.callbackPrompt.trim() !== "" &&
    args.callbackPrompt.length <= BROWSER_USER_ACTION_MAX_CALLBACK_PROMPT_LENGTH
  );
}

export function parseBrowserUserActionUrl(
  { url, value }: TrustedPlatformLink,
  context?: ChatActionContext,
): ChatActionParseResult<BrowserUserActionDescriptor> {
  const match = url.pathname.match(/^\/browser\/actions\/([^/]+)$/u);
  if (!match) {
    return url.pathname.startsWith("/browser/actions/")
      ? { status: "invalid", originalUrl: value }
      : { status: "unrelated" };
  }

  const requestToken = match[1] ?? "";
  const threadId = url.searchParams.get("threadId") ?? "";
  const callbackPrompt = url.searchParams.get("callbackPrompt") ?? "";
  if (
    url.hash !== "" ||
    !hasValidBrowserUserActionParts({
      requestToken,
      callbackPrompt,
      threadId,
      url,
      context,
    })
  ) {
    return { status: "invalid", originalUrl: value };
  }

  return {
    status: "valid",
    descriptor: {
      requestToken,
      threadId: context?.threadId ?? threadId,
      callbackPrompt,
      originalUrl: value,
    },
  };
}

function browserUserActionResourceKey(
  descriptor: BrowserUserActionDescriptor,
): string {
  return JSON.stringify([
    descriptor.requestToken,
    descriptor.threadId.toLowerCase(),
    descriptor.callbackPrompt,
  ]);
}

function actionMatches(
  action: BrowserUserActionResponse,
  descriptor: BrowserUserActionDescriptor,
): action is BrowserUserAction {
  return (
    action.requestToken === descriptor.requestToken &&
    chatActionIdMatches(action.threadId, descriptor.threadId)
  );
}

async function readBrowserUserAction(
  client: ApiClientFactory,
  descriptor: BrowserUserActionDescriptor,
): Promise<BrowserUserActionRequestState> {
  const result = await accept(
    client(browserUserActionsContract).get({
      params: { requestToken: descriptor.requestToken },
    }),
    [200, 403, 404, 409, 410],
    undefined,
    { showErrorToast: false },
  );
  if (result.status === 410) {
    return { kind: "expired" };
  }
  if (result.status !== 200 || !actionMatches(result.body, descriptor)) {
    return { kind: "unavailable" };
  }
  return { kind: "action", action: result.body };
}

function createRequestSignals(
  descriptor: BrowserUserActionDescriptor,
  sharedRevision$?: State<number>,
) {
  const revision$ = state(0);
  const request$ = computed(
    async (get): Promise<BrowserUserActionRequestState> => {
      if (sharedRevision$) {
        get(sharedRevision$);
      }
      get(revision$);
      return await readBrowserUserAction(get(apiClient$), descriptor);
    },
  );
  const refresh$ = command(({ set }) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
  });
  return { request$, refresh$ };
}

function createSubscriptionSignals(
  threadId: string,
  refresh$: ReturnType<typeof createRequestSignals>["refresh$"],
) {
  const invalidate$ = command(({ set }) => {
    set(refresh$);
    return false;
  });
  const subscribe$ = command(({ set }, signal: AbortSignal) => {
    set(
      setAblyLoop$,
      {
        scope: "member",
        topic: `browserUserActionChanged:${threadId}`,
        loopCommand$: invalidate$,
      },
      signal,
    );
  });
  return { subscribe$ };
}

function createDraftSignals() {
  const draft$ = state<BrowserDraft>(new Map());
  const ownerCount$ = state(0);
  const updateDraft$ = command(
    ({ set }, key: string, edit: BrowserFieldDraft) => {
      set(draft$, (current) => {
        const field = { ...current.get(key), ...edit };
        if (edit.text !== undefined) {
          field.text = edit.text.slice(0, BROWSER_USER_ACTION_MAX_VALUE_LENGTH);
        }
        return new Map(current).set(key, field);
      });
    },
  );
  const clearDraft$ = command(({ set }) => {
    set(draft$, new Map());
  });
  const releaseForm$ = command(
    ({ get, set }, sensitiveKeys: ReadonlySet<string>) => {
      const count = get(ownerCount$) - 1;
      set(ownerCount$, count);
      if (count === 0) {
        const remaining = new Map(get(draft$));
        for (const [key, field] of remaining) {
          if (field.file || sensitiveKeys.has(key)) {
            const next = { ...field };
            delete next.file;
            if (sensitiveKeys.has(key)) {
              delete next.text;
            }
            remaining.set(key, next);
          }
        }
        set(draft$, remaining);
      }
    },
  );
  const ownForm$ = command(
    ({ set }, form: HTMLFormElement, signal: AbortSignal): void => {
      signal.throwIfAborted();
      const sensitiveKeys = [...form.elements].flatMap((element) => {
        return element instanceof HTMLInputElement &&
          (element.type === "password" ||
            element.autocomplete === "one-time-code") &&
          element.name !== ""
          ? [element.name]
          : [];
      });
      set(ownerCount$, (count) => {
        return count + 1;
      });
      signal.addEventListener(
        "abort",
        () => {
          set(releaseForm$, new Set(sensitiveKeys));
        },
        { once: true },
      );
    },
  );
  const clearDraftOnMount$ = command(
    ({ set }, _element: HTMLDivElement, signal: AbortSignal): void => {
      signal.throwIfAborted();
      set(clearDraft$);
    },
  );
  return {
    draft$: computed((get) => {
      return get(draft$);
    }),
    updateDraft$,
    clearDraft$,
    clearDraftRef$: onRef(clearDraftOnMount$),
    formRef$: onRef(ownForm$),
  };
}

function callbackArgs(
  descriptor: BrowserUserActionDescriptor,
  callbackPrompt: string,
  callbackIds: ChatActionCallbackIds,
) {
  return {
    threadId: descriptor.threadId,
    callbackPrompt,
    callbackIds,
  };
}

interface BrowserUserActionMutationContext {
  readonly descriptor: BrowserUserActionDescriptor;
  readonly request$: BrowserUserActionSignals["request$"];
  readonly write$: ReturnType<typeof createBrowserMutationSignal>;
  readonly draft$: BrowserUserActionSignals["draft$"];
  readonly rejectEntry$: Command<void, []>;
  readonly clearDraft$: Command<void, []>;
  readonly deliverCallback$: Command<
    Promise<void>,
    [string, ChatActionCallbackIds, AbortSignal]
  >;
}

function currentSelectEdit(
  field: BrowserField,
  draft?: BrowserSelectChoiceDraft,
) {
  return draft?.optionSetFingerprint === field.control.optionSetFingerprint
    ? draft?.optionIndexes
    : undefined;
}

export function browserSelectSelection(
  field: BrowserField,
  draft?: BrowserSelectChoiceDraft,
) {
  const observed =
    field.control.options
      ?.filter((option) => {
        return option.selected;
      })
      .map((option) => {
        return option.index;
      }) ?? [];
  const selected = currentSelectEdit(field, draft) ?? observed;
  return { observed, selected };
}

export function browserRadioSelection(
  options: NonNullable<BrowserField["control"]["radioOptions"]>,
  fingerprint: string,
  draft?: BrowserRadioDraft,
) {
  const observed = options.findIndex((option) => {
    return option.selected;
  });
  const edited =
    draft &&
    draft.groupFingerprint === fingerprint &&
    draft.observedSelectedIndex === observed
      ? draft
      : undefined;
  return { observed, edited };
}

export function browserCheckboxSelection(
  field: BrowserField,
  draft?: BrowserCheckboxDraft,
) {
  return draft?.observedChecked === field.control.checked ? draft : undefined;
}

type BrowserValue = BrowserUserActionApplyRequest["values"][number];

function browserSelectSubmissionValue(
  field: BrowserField,
  draft?: BrowserSelectChoiceDraft,
): BrowserValue | null | undefined {
  const { options, optionSetFingerprint, siteRequired } = field.control;
  if (!options || !optionSetFingerprint) {
    return null;
  }
  const edited = currentSelectEdit(field, draft);
  if (edited) {
    if (
      edited.some((index) => {
        return !options[index] || options[index].disabled;
      }) ||
      ((field.required || siteRequired) &&
        edited.every((index) => {
          return options[index]?.empty;
        }))
    ) {
      return null;
    }
    return { key: field.key, optionIndexes: [...edited], optionSetFingerprint };
  }
  // Untouched site-required controls must be usable, but only a field
  // explicitly requested as required sends the website's existing choice.
  if (!field.required) {
    return siteRequired &&
      !options.some((option) => {
        return option.selected && !option.disabled && !option.empty;
      })
      ? null
      : undefined;
  }
  const selected = options.filter((option) => {
    return option.selected;
  });
  if (
    selected.some((option) => {
      return option.disabled;
    }) ||
    selected.every((option) => {
      return option.empty;
    })
  ) {
    return null;
  }
  return {
    key: field.key,
    optionIndexes: selected.map((option) => {
      return option.index;
    }),
    optionSetFingerprint,
  };
}

function browserCheckboxSubmissionValue(
  field: BrowserField,
  draft?: BrowserCheckboxDraft,
): BrowserValue | null | undefined {
  const observedChecked = field.control.checked;
  if (observedChecked === undefined) {
    return null;
  }
  const choice = browserCheckboxSelection(field, draft);
  const checked = choice?.checked ?? observedChecked;
  if ((field.required || field.control.siteRequired) && !checked) {
    return null;
  }
  return choice || field.required
    ? { key: field.key, checked, observedChecked }
    : undefined;
}

function browserRadioSubmissionValue(
  field: BrowserField,
  draft: BrowserRadioDraft | undefined,
  mode: "validate" | "submit",
): BrowserValue | null | undefined {
  const { radioOptions: options, radioGroupFingerprint: groupFingerprint } =
    field.control;
  if (!options || !groupFingerprint) {
    return null;
  }
  const { observed, edited } = browserRadioSelection(
    options,
    groupFingerprint,
    draft,
  );
  if (!edited && !field.required) {
    if (!field.control.siteRequired) {
      return undefined;
    }
    // The site requires a usable selection. Only explicit requests echo it.
    if (mode === "submit") {
      return observed === -1 ? null : undefined;
    }
  }
  const memberIndex = edited?.memberIndex ?? observed;
  if (
    memberIndex < 0 ||
    memberIndex >= options.length ||
    options[memberIndex]?.disabled
  ) {
    return null;
  }
  return {
    key: field.key,
    memberIndex,
    observedSelectedIndex: observed,
    groupFingerprint,
  };
}

function validBrowserFileName(name: string): boolean {
  return ![...name].some((character) => {
    const code = character.codePointAt(0) ?? 0;
    return (
      code <= 31 || code === 127 || character === "/" || character === "\\"
    );
  });
}

export function exceedsBrowserFileLimit(
  field: BrowserField,
  files: readonly File[],
) {
  return (
    files.length >
      (field.control.multiple ? BROWSER_USER_ACTION_MAX_FILES : 1) ||
    files.reduce((sum, file) => {
      return sum + file.size;
    }, 0) > BROWSER_USER_ACTION_MAX_FILE_BYTES
  );
}

function fileDraftIsValid(
  field: BrowserField,
  draft: BrowserFileDraft | undefined,
): boolean {
  const fingerprint = field.control.fileSetFingerprint;
  if (
    !fingerprint ||
    !field.control.files ||
    field.control.accept === undefined
  ) {
    return false;
  }
  if (!draft) {
    return (
      (!field.required && !field.control.siteRequired) ||
      field.control.files.length > 0
    );
  }
  if (draft.observedFingerprint !== fingerprint) {
    return false;
  }
  return (
    draft.files.length > 0 &&
    !exceedsBrowserFileLimit(field, draft.files) &&
    draft.files.every((file) => {
      return (
        file.name.length > 0 &&
        file.name.length <= BROWSER_USER_ACTION_MAX_FILE_NAME_LENGTH &&
        validBrowserFileName(file.name) &&
        file.type.length <= BROWSER_USER_ACTION_MAX_FILE_TYPE_LENGTH &&
        !/[^\x20-\x7e]/u.test(file.type)
      );
    })
  );
}

async function browserFileSubmissionValue(
  field: BrowserField,
  draft: BrowserFileDraft | undefined,
  upload: (fieldKey: string, file: File, index: number) => Promise<void>,
): Promise<
  | Extract<BrowserUserActionApplyRequest["values"][number], { files: unknown }>
  | null
  | undefined
> {
  if (!fileDraftIsValid(field, draft)) {
    return null;
  }
  if (!draft) {
    if (!field.required) {
      return undefined;
    }
    const observedFingerprint = field.control.fileSetFingerprint;
    return observedFingerprint
      ? { key: field.key, operation: "keep", observedFingerprint, files: [] }
      : null;
  }
  return {
    key: field.key,
    operation: "replace",
    observedFingerprint: draft.observedFingerprint,
    files: await Promise.all(
      draft.files.map(async (file, index) => {
        await upload(field.key, file, index);
        return { name: file.name, type: file.type, size: file.size };
      }),
    ),
  };
}

export function currentRangeChoice(
  field: BrowserField,
  choice?: BrowserRangeDraft,
) {
  return choice &&
    choice.observedValue === field.control.rangeValue &&
    choice.observedMin === field.control.min &&
    choice.observedMax === field.control.max &&
    choice.observedStep === field.control.step
    ? choice
    : undefined;
}

function requiredSelectSatisfied(
  field: BrowserField,
  draft?: BrowserSelectChoiceDraft,
) {
  if (!field.required && !field.control.siteRequired) {
    return true;
  }
  const options = field.control.options;
  const { selected } = browserSelectSelection(field, draft);
  return (
    !!options &&
    selected.every((index) => {
      return options[index] && !options[index].disabled;
    }) &&
    selected.some((index) => {
      return !options[index]?.empty;
    })
  );
}

function browserColorValue(
  field: BrowserField,
  choice?: BrowserColorDraft,
): BrowserValue | null | undefined {
  const { colorMode, colorValue } = field.control;
  if (colorMode !== "opaque-srgb" || !colorValue) {
    return null;
  }
  if (!choice) {
    return field.required || field.control.siteRequired ? null : undefined;
  }
  return choice.observedColor === colorValue &&
    /^#[0-9a-f]{6}$/u.test(choice.value)
    ? { key: field.key, ...choice }
    : null;
}

function browserInputValue(
  field: BrowserField,
  draft: BrowserFieldDraft | undefined,
  mode: "validate" | "submit",
): BrowserValue | null | undefined {
  const required = field.required || field.control.siteRequired;
  switch (field.fieldKind) {
    case "range": {
      if (!field.control.rangeValue) {
        return null;
      }
      if (!draft?.range) {
        return required ? null : undefined;
      }
      const choice = currentRangeChoice(field, draft.range);
      return choice && choice.value.length > 0
        ? { key: field.key, ...choice }
        : null;
    }

    case "color": {
      return browserColorValue(field, draft?.color);
    }
    case "radio": {
      return browserRadioSubmissionValue(field, draft?.radio, mode);
    }
    case "checkbox": {
      return browserCheckboxSubmissionValue(field, draft?.checkbox);
    }
    case "select": {
      return browserSelectSubmissionValue(field, draft?.select);
    }
    default: {
      return mode === "submit"
        ? scalarInputValue(field, draft?.text)
        : undefined;
    }
  }
}

/** The DOM validates scalar inputs. Native choices also depend on the
 * website state observed by the current form. Never upload files here. */
export function browserInputFieldsValid(
  action: BrowserInputAction,
  drafts: BrowserDraft,
): boolean {
  return action.fields.every((field) => {
    const draft = drafts.get(field.key);
    if (field.fieldKind === "file") {
      return fileDraftIsValid(field, draft?.file);
    }
    if (field.fieldKind === "select") {
      return requiredSelectSatisfied(field, draft?.select);
    }
    return browserInputValue(field, draft, "validate") !== null;
  });
}

function scalarInputValue(field: BrowserField, text: string | undefined) {
  if (!text) {
    if (field.required || field.control.siteRequired) {
      return null;
    }
    if (
      text === undefined ||
      !["number", "date_time"].includes(field.fieldKind)
    ) {
      return undefined;
    }
  }
  return { key: field.key, value: text };
}

async function uploadBrowserInputFile(
  fieldKey: string,
  file: File,
  index: number,
  prepare: (body: BrowserUserActionPrepareFileUploadRequest) => Promise<{
    readonly uploadUrl: string;
  }>,
  signal: AbortSignal,
): Promise<void> {
  const signed = await prepare({ key: fieldKey, index, size: file.size });
  signal.throwIfAborted();
  const uploaded = await fetchResource(
    signed.uploadUrl,
    {
      method: "PUT",
      body: file,
      headers: { "content-type": "application/octet-stream" },
    },
    signal,
  );
  signal.throwIfAborted();
  if (!uploaded.ok) {
    throw new Error("Browser file upload failed");
  }
}

function browserFileUploader(
  clientFactory: ApiClientFactory,
  requestToken: string,
  signal: AbortSignal,
): (fieldKey: string, file: File, index: number) => Promise<void> {
  const client = clientFactory(browserUserActionsContract);
  return (fieldKey, file, index) => {
    return uploadBrowserInputFile(
      fieldKey,
      file,
      index,
      async (body) => {
        const result = await accept(
          client.prepareFileUpload({
            params: { requestToken },
            body,
            fetchOptions: { signal },
          }),
          [200],
          signal,
        );
        return result.body;
      },
      signal,
    );
  };
}

async function browserInputSubmissionValues(
  action: BrowserInputAction,
  upload: (fieldKey: string, file: File, index: number) => Promise<void>,
  drafts: BrowserDraft,
): Promise<BrowserUserActionApplyRequest["values"] | null> {
  const values: BrowserValue[] = [];
  for (const field of action.fields) {
    const draft = drafts.get(field.key);
    const value =
      field.fieldKind === "file"
        ? await browserFileSubmissionValue(field, draft?.file, upload)
        : browserInputValue(field, draft, "submit");
    if (value === null) {
      return null;
    }
    if (value !== undefined) {
      values.push(value);
    }
  }
  return values;
}

function isInvalidBrowserInputValueResponse(result: {
  readonly status: number;
  readonly body: unknown;
}): boolean {
  if (
    result.status !== 409 ||
    typeof result.body !== "object" ||
    result.body === null ||
    !("error" in result.body)
  ) {
    return false;
  }
  const error = result.body.error;
  return (
    typeof error === "object" &&
    error !== null &&
    "code" in error &&
    error.code === "BROWSER_USER_ACTION_INVALID_VALUE"
  );
}

function browserInputSubmissionError(error: unknown): Error {
  return error instanceof ApiError
    ? error
    : new Error("Browser file could not be read or uploaded");
}

function createBrowserMutationSignal(descriptor: BrowserUserActionDescriptor) {
  return command(
    async (
      { get },
      mutation:
        | {
            readonly kind: "apply";
            readonly values: BrowserUserActionApplyRequest["values"];
          }
        | { readonly kind: "cancel" },
      signal: AbortSignal,
    ) => {
      const client = get(apiClient$)(browserUserActionsContract);
      const options = {
        params: { requestToken: descriptor.requestToken },
        fetchOptions: { signal },
      };
      const request =
        mutation.kind === "apply"
          ? client.apply({ ...options, body: { values: mutation.values } })
          : client.cancel({ ...options, body: {} });
      return await accept(request, [200, 403, 404, 409, 410], signal);
    },
  );
}

function createSubmitSignal({
  descriptor,
  request$,
  write$,
  draft$,
  rejectEntry$,
  clearDraft$,
  deliverCallback$,
}: BrowserUserActionMutationContext): BrowserUserActionSignals["submit$"] {
  // The form submits the action it shows: the checked one, or the requested
  // one while a check of a form without native inputs is still pending.
  const submit$ = command(
    async (
      { get, set },
      action: BrowserInputAction,
      signal: AbortSignal,
    ): Promise<void> => {
      const request = await get(request$);
      signal.throwIfAborted();
      if (
        request.kind !== "action" ||
        request.action.kind !== "input" ||
        request.action.state !== "pending" ||
        action.state !== "pending" ||
        !actionMatches(action, descriptor)
      ) {
        return;
      }
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const prepared = await settle(
        browserInputSubmissionValues(
          action,
          browserFileUploader(get(apiClient$), descriptor.requestToken, signal),
          get(draft$),
        ),
      );
      signal.throwIfAborted();
      if (!prepared.ok) {
        throw browserInputSubmissionError(prepared.error);
      }
      if (!prepared.value) {
        return;
      }
      const result = await set(
        write$,
        { kind: "apply", values: prepared.value },
        signal,
      );
      signal.throwIfAborted();
      if (isInvalidBrowserInputValueResponse(result)) {
        set(rejectEntry$);
        return;
      }
      if (
        result.status !== 200 ||
        !actionMatches(result.body, descriptor) ||
        result.body.kind !== "input"
      ) {
        set(clearDraft$);
        return;
      }
      if (result.body.state !== "pending") {
        set(clearDraft$);
      }
      if (result.body.state === "succeeded") {
        await set(
          deliverCallback$,
          descriptor.callbackPrompt,
          result.body.callbackIds.success,
          signal,
        );
        signal.throwIfAborted();
      }
    },
  );
  return submit$;
}

function createCancelSignal({
  descriptor,
  request$,
  write$,
  clearDraft$,
  deliverCallback$,
}: BrowserUserActionMutationContext): BrowserUserActionSignals["cancel$"] {
  const cancel$ = command(async ({ get, set }, signal: AbortSignal) => {
    const request = await get(request$);
    signal.throwIfAborted();
    if (request.kind !== "action" || request.action.state !== "pending") {
      return;
    }
    const result = await set(write$, { kind: "cancel" }, signal);
    signal.throwIfAborted();
    set(clearDraft$);
    if (
      result.status === 200 &&
      actionMatches(result.body, descriptor) &&
      result.body.kind === request.action.kind &&
      result.body.state === "cancelled"
    ) {
      await set(
        deliverCallback$,
        BROWSER_INPUT_CANCELLATION_PROMPT,
        result.body.callbackIds.cancellation,
        signal,
      );
      signal.throwIfAborted();
    }
  });
  return cancel$;
}

function createMutationSignals({
  descriptor,
  request$,
  draft$,
  clearDraft$,
  rejectEntry$,
}: Pick<
  BrowserUserActionMutationContext,
  "descriptor" | "request$" | "draft$" | "clearDraft$" | "rejectEntry$"
>): Pick<BrowserUserActionSignals, "submit$" | "cancel$"> {
  const write$ = createBrowserMutationSignal(descriptor);
  const deliverCallback$ = command(
    async (
      { set },
      callbackPrompt: string,
      callbackIds: ChatActionCallbackIds,
      signal: AbortSignal,
    ): Promise<void> => {
      await set(
        runChatActionCallback$,
        callbackArgs(descriptor, callbackPrompt, callbackIds),
        signal,
      );
      signal.throwIfAborted();
    },
  );
  const context: BrowserUserActionMutationContext = {
    descriptor,
    request$,
    write$,
    draft$,
    rejectEntry$,
    clearDraft$,
    deliverCallback$,
  };

  return {
    submit$: createSubmitSignal(context),
    cancel$: createCancelSignal(context),
  };
}

export function createBrowserUserActionSignals(
  descriptor: BrowserUserActionDescriptor,
  sharedRevision$?: State<number>,
): BrowserUserActionSignals {
  const requestSignals = createRequestSignals(descriptor, sharedRevision$);
  const subscriptionSignals = createSubscriptionSignals(
    descriptor.threadId,
    requestSignals.refresh$,
  );
  const { rejectEntry$, ...entrySignals } = createEntrySignals(descriptor);
  const draftSignals = createDraftSignals();
  const mutationSignals = createMutationSignals({
    descriptor,
    request$: requestSignals.request$,
    draft$: draftSignals.draft$,
    clearDraft$: draftSignals.clearDraft$,
    rejectEntry$,
  });
  return {
    ...descriptor,
    request$: requestSignals.request$,
    ...subscriptionSignals,
    ...entrySignals,
    ...draftSignals,
    ...mutationSignals,
  };
}

export function createBrowserUserActionCardSignalsRegistry(): BrowserUserActionCardSignalsRegistry {
  const threadSub = createCardSignalsRegistry(
    (threadId: string) => {
      return threadId;
    },
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.revision$
    (threadId: string) => {
      const revision$ = state(0);
      return {
        revision$,
        ...createSubscriptionSignals(
          threadId,
          command(({ set }) => {
            set(revision$, (revision) => {
              return revision + 1;
            });
          }),
        ),
      };
    },
    (entry) => {
      return entry.subscribe$;
    },
  );
  const revisions = new Map<string, State<number>>();
  const registry = createCardSignalsRegistry(
    browserUserActionResourceKey,
    (descriptor) => {
      return createBrowserUserActionSignals(
        descriptor,
        revisions.get(descriptor.threadId),
      );
    },
  );
  return {
    values$: registry.values$,
    register$: command(({ set }, descriptor: BrowserUserActionDescriptor) => {
      if (!revisions.has(descriptor.threadId)) {
        revisions.set(
          descriptor.threadId,
          set(threadSub.register$, descriptor.threadId).revision$,
        );
      }
      return set(registry.register$, descriptor);
    }),
    subscribe$: threadSub.subscribe$,
  };
}

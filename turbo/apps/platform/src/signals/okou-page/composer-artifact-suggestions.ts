import { command, computed, state, type Computed, type State } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  canonicalProjectChatThreads$,
  catchUpChatThreadEventSource$,
} from "../chat-page/chat-thread-event-sourcing.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { projects$ } from "../projects/projects.ts";
import {
  retainProjectArtifactCandidates$,
  type CandidateResult,
  type ProjectArtifactCandidateEntry,
} from "../projects/project-artifact-candidates.ts";
import { rootSignal$ } from "../root-signal.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import {
  SUGGESTIONS_PER_SOURCE,
  rankMentionMatches,
  type ChatThreadSuggestionRange,
  type ComposerChatThreadSuggestion,
} from "./chat-thread-suggestion-domain.ts";

interface ArtifactSuggestionSelection {
  readonly entry: ProjectArtifactCandidateEntry;
  readonly keyword: string;
  readonly account: string | null;
}

function createArtifactQueryChange(
  selection$: State<ArtifactSuggestionSelection | null>,
  scopeProjectId$: Computed<string | null>,
  threadId?: string,
) {
  const resetQuery$ = resetSignal();
  const search$ = command(
    (
      { get, set },
      selection: ArtifactSuggestionSelection,
      signal: AbortSignal,
    ) => {
      signal.throwIfAborted();
      if (get(selection$) === selection) {
        set(selection.entry.setKeyword$, selection.keyword);
      }
    },
  );
  const searchAfterPause$ = debounceCommand(search$, 250);
  return command(
    async (
      { get, set },
      range: ChatThreadSuggestionRange | null,
      signal: AbortSignal,
    ): Promise<void> => {
      const querySignal = set(resetQuery$, signal);
      if (!range) {
        set(selection$, null);
        return;
      }
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      querySignal.throwIfAborted();
      if (!features[FeatureSwitchKey.ProjectArtifactMentions]) {
        set(selection$, null);
        return;
      }
      const projectId = get(scopeProjectId$);
      const anchor =
        threadId ??
        get(canonicalProjectChatThreads$).find((thread) => {
          return thread.projectId === projectId;
        })?.id;
      if (!projectId || !anchor) {
        set(selection$, null);
        return;
      }
      const retained = set(
        retainProjectArtifactCandidates$,
        { projectId, threadId: anchor },
        get(rootSignal$),
      );
      const entry = retained.entry;
      const account = get(authenticatedSessionKey$);
      const current = get(selection$);
      const keyword = range.query.trim();
      const sameQuery =
        current?.entry === entry &&
        current.keyword === keyword &&
        current.account === account;
      const selection = sameQuery ? current : { entry, keyword, account };
      set(selection$, selection);
      const [outcome] = await Promise.allSettled([
        get(entry.candidates$),
      ] as const);
      signal.throwIfAborted();
      querySignal.throwIfAborted();
      if (get(selection$) !== selection) {
        return;
      }
      let result: CandidateResult;
      if (outcome.status === "fulfilled") {
        result = outcome.value;
      } else {
        // A new user attempt can retry a rejected directory without reloading successful ones.
        if (!retained.reused || sameQuery) {
          throw outcome.reason;
        }
        set(entry.invalidate$);
        result = await get(entry.candidates$);
        signal.throwIfAborted();
        querySignal.throwIfAborted();
      }
      if (result.status === "scope_changed") {
        await set(catchUpChatThreadEventSource$, querySignal);
        signal.throwIfAborted();
        querySignal.throwIfAborted();
        if (get(selection$) === selection) {
          set(selection$, null);
        }
        return;
      }
      if (result.data.nextCursor === null) {
        // Prepare the active keyword without I/O in case a live update makes this directory partial.
        set(entry.setKeyword$, keyword);
      } else if (keyword) {
        await set(searchAfterPause$, selection, querySignal);
        signal.throwIfAborted();
        querySignal.throwIfAborted();
      }
    },
  );
}

export interface ArtifactSuggestionRows {
  readonly rows: readonly ComposerChatThreadSuggestion[];
  /**
   * A partial directory's search for this keyword has not answered yet (it
   * waits for the typing pause), so the empty rows are not a result.
   */
  readonly pending: boolean;
}

function noArtifactRows(pending: boolean): ArtifactSuggestionRows {
  return { rows: [], pending };
}

function createArtifactSuggestionRows(
  selection$: State<ArtifactSuggestionSelection | null>,
  scopeProjectId$: Computed<string | null>,
) {
  return computed(async (get): Promise<ArtifactSuggestionRows> => {
    const selection = get(selection$);
    const features = await get(featureSwitches$);
    if (
      !selection ||
      selection.entry.projectId !== get(scopeProjectId$) ||
      selection.account !== get(authenticatedSessionKey$) ||
      !features[FeatureSwitchKey.ProjectArtifactMentions]
    ) {
      return noArtifactRows(false);
    }
    const response = await get(selection.entry.candidates$);
    if (response.status === "scope_changed") {
      return noArtifactRows(false);
    }
    let data = response.data;
    if (data.nextCursor !== null && selection.keyword) {
      if (get(selection.entry.keyword$) !== selection.keyword) {
        return noArtifactRows(true);
      }
      const search = await get(selection.entry.search$);
      if (search.keyword !== selection.keyword) {
        return noArtifactRows(true);
      }
      if (search.result.status === "scope_changed") {
        return noArtifactRows(false);
      }
      data = search.result.data;
    }
    if (
      get(selection$) !== selection ||
      selection.account !== get(authenticatedSessionKey$)
    ) {
      return noArtifactRows(false);
    }
    return {
      rows: rankMentionMatches(
        data.artifacts,
        selection.keyword,
        SUGGESTIONS_PER_SOURCE,
      ).map((artifact) => {
        return {
          kind: "artifact" as const,
          id: artifact.id,
          title: artifact.title,
          sourceChatThread: artifact.sourceChatThread,
        };
      }),
      pending: false,
    };
  });
}

export function createComposerArtifactSuggestions(
  threadId?: string,
  selectedProjectId?: string | null,
) {
  const scopeProjectId$ = computed((get) => {
    const projectId = threadId
      ? get(canonicalProjectChatThreads$).find((thread) => {
          return thread.id === threadId;
        })?.projectId
      : selectedProjectId;
    return projectId &&
      get(projects$).some((project) => {
        return project.id === projectId;
      })
      ? projectId
      : null;
  });
  const scopeKey$ = computed((get) => {
    return JSON.stringify([
      get(authenticatedSessionKey$),
      get(scopeProjectId$),
    ]);
  });
  const selection$ = state<ArtifactSuggestionSelection | null>(null);
  return {
    queryChanged$: createArtifactQueryChange(
      selection$,
      scopeProjectId$,
      threadId,
    ),
    suggestions$: createArtifactSuggestionRows(selection$, scopeProjectId$),
    /** The active @ query includes this Project's artifacts. */
    active$: computed((get) => {
      const selection = get(selection$);
      return (
        selection !== null &&
        selection.entry.projectId === get(scopeProjectId$) &&
        selection.account === get(authenticatedSessionKey$)
      );
    }),
    scopeKey$,
  };
}

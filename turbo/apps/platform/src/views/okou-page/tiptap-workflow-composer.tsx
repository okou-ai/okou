import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import type { ReactNode } from "react";
import type { Editor } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { computersEnabled$ } from "../../signals/computers.ts";
import { EditorDeviceReferences } from "./device-reference.tsx";
import { useEditorState } from "@tiptap/react";
import {
  Button,
  Kbd,
  cn,
  Popover,
  useMediaQuery,
  type KeyboardEventLike,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { captureRecommendedFollowupSelected } from "../../lib/posthog.ts";
import { isMobileTextInputDevice } from "../../lib/visual-viewport-keyboard.ts";
import type { ComposerChatThreadSuggestion } from "../../signals/okou-page/chat-thread-suggestion-domain.ts";
import {
  mergeMentionSuggestions,
  type ComposerChatThreadSuggestionResult,
} from "../../signals/okou-page/composer-chat-thread-suggestions.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import { ComposerMentionSuggestionMenu } from "./chat-thread-suggestion.tsx";
import { SIDEBAR_DESKTOP_MEDIA_QUERY } from "./sidebar-breakpoint.ts";
import {
  reportRecommendedFollowupsShown,
  useRecommendedFollowupSource,
} from "./recommended-followup-source.ts";
import {
  buildComposerSlashWorkflows,
  findWorkflowQueryMatches,
  type ComposerSlashWorkflow,
  type ComposerSlashWorkflowMatch,
} from "../../signals/okou-page/workflow-composer-domain";
import {
  COMPOSER_CREATE_ICONS,
  scrollSlashWorkflowIntoView,
  slashWorkflowOptionId,
  SlashWorkflowMenu,
} from "./slash-workflow.tsx";
import {
  SlashActionsPanel,
  useSlashActionsMenu,
  type SlashActionsOverview,
} from "./slash-actions-overview.tsx";
import {
  SlashTemplatePanel,
  SLASH_PANEL_COLLAPSED_WORKFLOW_COUNT,
  SLASH_PANEL_MANAGE_WORKFLOWS_ID,
  SLASH_PANEL_NEW_WORKFLOW_ID,
  SLASH_PANEL_SHOW_MORE_ID,
  slashActionOptionId,
} from "./slash-template-panel.tsx";
import { slashActionMatches, type SlashAction } from "./slash-actions.ts";
import type { ComposerPasteEvent } from "./composer-input-types.ts";
import {
  useComposerKeyboard,
  type ComposerActions,
} from "./composer-actions.ts";

import { CREATE_WORKFLOW_WITH_CHAT_PROMPT } from "../../signals/chat-page/workflow-prompt-action.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CREATE_TASKS } from "./composer-capabilities.ts";

function isMacKeyboard(): boolean {
  return /Mac|iPhone|iPad|iPod/.test(navigator.userAgent);
}

function serializeTextblockSegment(
  node: ProseMirrorNode,
  from: number,
  to: number,
): string {
  return node.textBetween(from, to, "\n", (leafNode) => {
    return leafNode.type.name === "hardBreak" ? "\n" : "";
  });
}

function resolveMacControlLineNavigation(
  editor: Editor,
  event: KeyboardEvent,
): number | null {
  if (
    !isMacKeyboard() ||
    !event.ctrlKey ||
    event.metaKey ||
    event.altKey ||
    event.shiftKey
  ) {
    return null;
  }
  const key = event.key.toLowerCase();
  if (key !== "a" && key !== "e") {
    return null;
  }
  const { $head } = editor.state.selection;
  const { parent, parentOffset } = $head;
  if (!parent.isTextblock) {
    return null;
  }
  const beforeCaret = serializeTextblockSegment(parent, 0, parentOffset);
  if (key === "a") {
    return $head.start() + beforeCaret.lastIndexOf("\n") + 1;
  }
  const afterCaret = serializeTextblockSegment(
    parent,
    parentOffset,
    parent.content.size,
  );
  const nextBreak = afterCaret.indexOf("\n");
  return (
    $head.start() +
    (nextBreak === -1 ? parent.content.size : parentOffset + nextBreak)
  );
}

function workflowComposerHasContent(editor: Editor): boolean {
  let textblockCount = 0;
  for (let index = 0; index < editor.state.doc.childCount; index++) {
    const node = editor.state.doc.child(index);
    if (!node.isTextblock) {
      continue;
    }
    textblockCount += 1;
    if (node.content.size > 0 || textblockCount > 1) {
      return true;
    }
  }
  return false;
}

function WorkflowComposerPlaceholder({
  composer,
  followup,
  optionsFeedbackPlaceholder,
  showDefaultPlaceholder,
  acceptFollowup,
}: {
  composer: ComposerSignals;
  followup: string;
  optionsFeedbackPlaceholder: string;
  showDefaultPlaceholder: boolean;
  acceptFollowup: () => boolean;
}) {
  const { t } = useTranslation();
  const hasInput = useGet(composer.editor.hasInput$);
  const hasEditorContent = useEditorState({
    editor: composer.editor.editor,
    selector: ({ editor }) => {
      return workflowComposerHasContent(editor);
    },
  });
  const hasTemplateAttachment = useGet(
    composer.template.hasTemplateAttachment$,
  );
  if (
    hasInput ||
    hasEditorContent ||
    (!optionsFeedbackPlaceholder && !followup && !showDefaultPlaceholder)
  ) {
    return null;
  }
  return (
    <div
      className={cn(
        "pointer-events-none absolute right-0 left-0 z-10 px-4 text-[0.9375rem] leading-6 text-muted-foreground/80",
        !optionsFeedbackPlaceholder && followup && "flex items-baseline gap-2",
        hasTemplateAttachment ? "top-[54px]" : "top-0 pt-4",
      )}
    >
      {optionsFeedbackPlaceholder ? (
        <span aria-hidden="true" className="block truncate">
          {optionsFeedbackPlaceholder}
        </span>
      ) : followup ? (
        <>
          <span aria-hidden="true" className="min-w-0 truncate">
            {followup}
          </span>
          <FollowupAcceptButton onAccept={acceptFollowup} />
        </>
      ) : (
        <div aria-hidden="true">
          <span className="block truncate composer-wide:hidden">
            {t(($) => {
              return $.chat.composer.emptyPromptCompact;
            })}
          </span>
          <span className="hidden truncate composer-wide:block">
            {t(($) => {
              return $.chat.composer.emptyPrompt;
            })}
          </span>
        </div>
      )}
    </div>
  );
}

/**
 * The follow-up placeholder's accept action. It sits inline after the
 * suggestion text, so it takes the inline reference chip's 13px label and
 * `rounded-md` radius on the `xs` neutral button's 28px height. On keyboard
 * devices the label is followed by the shared `Kbd`, inset evenly by `pr-1`.
 * The Kbd sits inside a control that takes hover and pressed overlays, so its
 * fill must stay translucent rather than `bg-muted`, which does not read on the
 * gray-50 control surface. It takes the `state-pressed` layer: the 6%
 * `nested-fill` was too faint to read as a keycap there. The border takes the
 * template pill's translucent `border-state-pressed` hairline instead of the
 * control's gray-400. Touch
 * devices have no Tab key, so they keep the plain label.
 */
function FollowupAcceptButton({
  onAccept,
}: {
  readonly onAccept: () => boolean;
}) {
  const { t } = useTranslation();
  const touch = isMobileTextInputDevice();
  return (
    <Button
      type="button"
      variant="neutral"
      size="xs"
      className={cn(
        "pointer-events-auto shrink-0 rounded-md border-state-pressed text-[13px]",
        !touch && "pr-1",
      )}
      aria-label={t(($) => {
        return $.chat.composer.useSuggestion;
      })}
      onClick={onAccept}
    >
      {touch ? (
        t(($) => {
          return $.chat.composer.followupTouchLabel;
        })
      ) : (
        <>
          {t(($) => {
            return $.chat.composer.followupAcceptLabel;
          })}
          <Kbd aria-hidden="true" className="bg-state-pressed">
            {t(($) => {
              return $.chat.composer.followupTabLabel;
            })}
          </Kbd>
        </>
      )}
    </Button>
  );
}

interface TiptapWorkflowComposerProps {
  readonly signals: ComposerSignals;
  readonly onDraftChange: (() => void) | undefined;
  readonly actions: ComposerActions;
  readonly onPaste: (event: ComposerPasteEvent) => void;
}

interface ComposerKeyDownContext {
  readonly composer: ComposerSignals;
  readonly selectedTask: ComposerTask | null;
  readonly selectTask: (task: ComposerTask | null) => void;
  readonly onKeyDown: (event: KeyboardEventLike) => void;
}

interface ComposerSuggestionKeyDownContext {
  readonly suggestionOrder: readonly number[];
  readonly selectedSuggestionIndex: number;
  readonly showSuggestionMenu: boolean;
  readonly setSelectedSuggestionIndex: (index: number) => void;
  readonly closeSuggestionMenu: () => void;
  readonly selectSuggestion: (index: number) => void;
  readonly scrollSuggestionIntoView: (index: number) => void;
  /**
   * Moves the selection into (1) or out of (-1) the list a row opens, and
   * reports whether there was one to cross.
   */
  readonly crossSuggestionSubmenu?: (direction: 1 | -1) => boolean;
}

function eventTargetsNonEditableNodeView(event: Event): boolean {
  return (
    event.target instanceof Element &&
    event.target.closest('[contenteditable="false"]') !== null
  );
}

function shouldRemoveSelectedTask(
  event: KeyboardEvent,
  context: ComposerKeyDownContext,
  showSuggestionMenu: boolean,
): boolean {
  return (
    event.key === "Backspace" &&
    !showSuggestionMenu &&
    context.selectedTask !== null &&
    context.composer.editor.editor.isEmpty
  );
}

function nextSuggestionIndex(
  order: readonly number[],
  selectedIndex: number,
  direction: 1 | -1,
): number | undefined {
  const position = order.indexOf(selectedIndex);
  const nextPosition =
    position === -1
      ? direction > 0
        ? 0
        : order.length - 1
      : Math.max(0, Math.min(position + direction, order.length - 1));
  return order[nextPosition];
}

function crossesSuggestionSubmenu(
  event: KeyboardEvent,
  context: ComposerSuggestionKeyDownContext,
): boolean {
  if (
    !context.crossSuggestionSubmenu ||
    (event.key !== "ArrowRight" && event.key !== "ArrowLeft") ||
    event.shiftKey ||
    event.metaKey ||
    event.ctrlKey ||
    event.altKey
  ) {
    return false;
  }
  return context.crossSuggestionSubmenu(event.key === "ArrowRight" ? 1 : -1);
}

function isPlainTab(event: KeyboardEvent): boolean {
  return (
    event.key === "Tab" &&
    !event.shiftKey &&
    !event.altKey &&
    !event.ctrlKey &&
    !event.metaKey
  );
}

function handleComposerKeyDownCapture(
  event: KeyboardEvent,
  context: ComposerKeyDownContext,
  suggestions?: ComposerSuggestionKeyDownContext,
): boolean {
  // ProseMirror normally gives node views first ownership through stopEvent.
  // React capture runs earlier, so preserve that boundary for their controls.
  if (eventTargetsNonEditableNodeView(event)) {
    return false;
  }
  if (event.isComposing || context.composer.editor.editor.view.composing) {
    return false;
  }
  if (event.keyCode === 229) {
    // A confirming key can arrive after compositionend. Keep it out of editor
    // keymaps without preventing the input method's native confirmation.
    return true;
  }
  if (
    shouldRemoveSelectedTask(
      event,
      context,
      suggestions?.showSuggestionMenu ?? false,
    )
  ) {
    event.preventDefault();
    context.selectTask(null);
    return true;
  }
  if (
    event.key === "Enter" &&
    event.shiftKey &&
    !event.metaKey &&
    !event.ctrlKey &&
    !event.altKey
  ) {
    event.preventDefault();
    context.composer.editor.editor.commands.splitBlock();
    return true;
  }
  const lineNavigationPos = resolveMacControlLineNavigation(
    context.composer.editor.editor,
    event,
  );
  if (lineNavigationPos !== null) {
    event.preventDefault();
    context.composer.editor.editor.commands.setTextSelection(lineNavigationPos);
    return true;
  }
  if (!suggestions?.showSuggestionMenu) {
    context.onKeyDown(event);
    return event.defaultPrevented;
  }
  return handleSuggestionMenuKeyDown(event, suggestions, context.onKeyDown);
}

function handleSuggestionMenuKeyDown(
  event: KeyboardEvent,
  context: ComposerSuggestionKeyDownContext,
  onKeyDown: ComposerKeyDownContext["onKeyDown"],
): boolean {
  if (
    (event.key === "ArrowDown" || event.key === "ArrowUp") &&
    // An open menu with no rows (no match yet) leaves the caret its arrows.
    context.suggestionOrder.length > 0
  ) {
    event.preventDefault();
    const direction = event.key === "ArrowDown" ? 1 : -1;
    const next = nextSuggestionIndex(
      context.suggestionOrder,
      context.selectedSuggestionIndex,
      direction,
    );
    if (next !== undefined) {
      context.setSelectedSuggestionIndex(next);
      context.scrollSuggestionIntoView(next);
    }
    return true;
  }
  if (crossesSuggestionSubmenu(event, context)) {
    // Only a row that opens a list takes the arrow from the caret.
    event.preventDefault();
    return true;
  }
  if (
    (event.key === "Enter" || event.key === "Tab") &&
    context.suggestionOrder.includes(context.selectedSuggestionIndex)
  ) {
    event.preventDefault();
    context.selectSuggestion(context.selectedSuggestionIndex);
    return true;
  }
  if (event.key === "Escape") {
    event.preventDefault();
    context.closeSuggestionMenu();
    return true;
  }
  onKeyDown(event);
  return event.defaultPrevented;
}

interface ComposerSuggestionMenuState {
  readonly open: boolean;
  readonly selectedIndex: number;
  readonly close: (restoreEditorFocus?: boolean) => void;
  readonly workflows: readonly ComposerSlashWorkflowMatch[];
  readonly previewIndex: number | null;
  readonly previewSuggestion: (index: number | null) => void;
  readonly workflowsLoading: boolean;
  readonly reversed: boolean;
  readonly reverseWorkflows: boolean;
  readonly collapseWorkflows: boolean;
  readonly expandWorkflows: () => void;
  readonly showWorkflowActions: boolean;
  readonly newWorkflow: () => void;
  /** The slash-actions overview, when it replaces the panel's own. */
  readonly actionsOverview: SlashActionsOverview | null;
  /** The overview's first and second levels are separate cards. */
  readonly cascade: boolean;
  /** The chat actions a typed slash query names. */
  readonly searchActions: readonly SlashAction[];
  readonly showWorkflows: boolean;
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
  readonly mentionsLoading: boolean;
  readonly showMentions: boolean;
  readonly highlightSuggestion: (index: number) => void;
  readonly selectWorkflow: (workflow: ComposerSlashWorkflow) => void;
  readonly selectChatThread: (chatThread: ComposerChatThreadSuggestion) => void;
  readonly handleKeyDown: (event: KeyboardEvent) => boolean;
}

/** The slash menu's workflow actions and focus handoff. */
function useSlashTemplatePanelActions(
  composer: ComposerSignals,
  close: ComposerSuggestionMenuState["close"],
) {
  const clearSlashRange = useSet(composer.suggestion.clearSlashRange$);
  const insertText = useSet(composer.editor.insertText$);
  const navigate = useSet(detachedNavigateTo$);
  return {
    /**
     * The same request the Workflows page's Create in chat starts a chat with,
     * written where the token was so the user can still edit it before sending.
     */
    newWorkflow(): void {
      clearSlashRange();
      close();
      insertText(CREATE_WORKFLOW_WITH_CHAT_PROMPT);
    },
    /**
     * Leaves the draft as typed. Its debounced save belongs to this page, so
     * an edit made on the way out would not persist past the navigation.
     */
    manageWorkflows(): void {
      close();
      navigate(ROUTES.workflows);
    },
    /** Consumes the token and closes the menu before an action takes over. */
    leave(restoreEditorFocus?: boolean): void {
      clearSlashRange();
      close(restoreEditorFocus);
    },
  };
}

function useCreateSlashActions(
  composer: ComposerSignals,
  query: string | undefined,
  leaveSlash: (restoreEditorFocus?: boolean) => void,
): readonly SlashAction[] {
  const { t } = useTranslation();
  const openCapability = useSet(composer.taskChips.home.openCapability$);
  const pageSignal = useGet(pageSignal$);
  // The slash query ends at the caret, which can be inside a longer token.
  const { empty, $head } = composer.editor.editor.state.selection;
  const nextText = $head.nodeAfter?.text;
  if (!query || !empty || (nextText && !/^\s/u.test(nextText))) {
    return [];
  }
  const labels = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  return CREATE_TASKS.map(({ task }): SlashAction => {
    return {
      id: `create-${task}`,
      Icon: COMPOSER_CREATE_ICONS[task],
      label: labels[task],
      keywords: [task === "visualization" ? "chart" : task],
      hint:
        task === "image"
          ? t(($) => {
              return $.settings.paidTools.tools["image-generation"].description;
            })
          : undefined,
      run: () => {
        leaveSlash(true);
        detach(openCapability(task, pageSignal), Reason.DomCallback);
      },
    };
  }).filter((action) => {
    return slashActionMatches(action, query);
  });
}

function useComposerWorkflowSuggestions(
  composer: ComposerSignals,
  query: string | undefined,
) {
  const workflowsLoadable = useLastLoadable(composer.workflow.workflows$);
  const workspaceSkills = useLastResolved(composer.workflow.workspaceSkills$);
  const recency = useLoadable(composer.suggestion.recentWorkflowIds$);
  const recentIds = recency.state === "hasData" ? recency.data : [];
  // Empty drafts do not need the list; the last loadable can retain that
  // null while a request is in flight.
  const requested =
    workflowsLoadable.state === "hasData" ? workflowsLoadable.data : undefined;
  const workflows = buildComposerSlashWorkflows(
    requested ?? [],
    workspaceSkills ?? null,
  );
  return {
    workflows:
      query === undefined || recency.state === "loading"
        ? []
        : findWorkflowQueryMatches(workflows, query, recentIds),
    loading:
      workflowsLoadable.state === "loading" ||
      requested === null ||
      recency.state === "loading",
  };
}

/**
 * The @-mention menu shows results for the current query. Project and chat
 * rows show as soon as they are ranked; while the Project's artifacts are still
 * loading or being searched for, a placeholder row holds their place. A query
 * with no match keeps the menu open to say so.
 */
function useComposerMentionSuggestions(
  composer: ComposerSignals,
  slashRange: { readonly query: string } | null,
) {
  const chatThreadRange = useGet(
    composer.suggestion.activeChatThreadSuggestionRange$,
  );
  // The last result stays while the same query refreshes (a catalog change or
  // a directory search), so its rows and the selection over them hold still.
  const directory = useLoadable(composer.suggestion.computers$);
  const computers = directory.state === "hasData" ? directory.data : [];
  const merged = useLastResolved(composer.suggestion.chatThreadSuggestions$);
  const mergedState = useLoadableState(
    composer.suggestion.chatThreadSuggestions$,
  );
  const local = useLastResolved(
    composer.suggestion.localChatThreadSuggestions$,
  );
  const artifactsActive = useGet(composer.suggestion.artifactMentionsActive$);
  const scopeKey = useGet(composer.suggestion.chatThreadSuggestionScopeKey$);
  function current(
    result: ComposerChatThreadSuggestionResult | undefined,
  ): result is ComposerChatThreadSuggestionResult {
    return (
      chatThreadRange !== null &&
      result !== undefined &&
      result.query === chatThreadRange.query &&
      result.scopeKey === scopeKey
    );
  }
  let chatThreads: readonly ComposerChatThreadSuggestion[] = [];
  let loading = false;
  let resolved = false;
  if (current(merged)) {
    chatThreads = mergeMentionSuggestions(merged, computers);
    // Artifacts that became part of this query after its first rows (the
    // Project's candidates load once the query starts) are still to come.
    loading =
      merged.artifactsPending === true ||
      (artifactsActive &&
        mergedState === "loading" &&
        !chatThreads.some((row) => {
          return row.kind === "artifact";
        }));
    resolved = true;
  } else if (current(local) && artifactsActive && mergedState !== "hasError") {
    // The query's artifacts are on their way; a failed load keeps the menu's
    // previous behavior and is reported where the query started it.
    chatThreads = mergeMentionSuggestions(local, computers);
    loading = true;
    resolved = true;
  }
  return {
    chatThreads,
    loading,
    showMentions: slashRange === null && chatThreadRange !== null && resolved,
  };
}

interface SuggestionRows {
  readonly showWorkflows: boolean;
  /** The typed query's actions, indexed before the workflows. */
  readonly actions: readonly SlashAction[];
  /** How many rows sit above the workflow suggestions. */
  readonly headCount: number;
  readonly expandIndex: number | null;
  readonly workflows: readonly ComposerSlashWorkflowMatch[];
  /** New workflow and Manage workflows follow the revealed workflows. */
  readonly workflowActions: boolean;
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
}

interface SuggestionRowActions {
  readonly expandWorkflows: () => void;
  readonly newWorkflow: () => void;
  readonly manageWorkflows: () => void;
  readonly insertWorkflow: (workflow: ComposerSlashWorkflow) => void;
  readonly insertChatThread: (chatThread: ComposerChatThreadSuggestion) => void;
}

function buildSuggestionRows({
  collapseWorkflows,
  ...rows
}: Omit<SuggestionRows, "headCount" | "expandIndex"> & {
  readonly collapseWorkflows: boolean;
}): SuggestionRows {
  const headCount = rows.actions.length;
  const expandIndex =
    collapseWorkflows &&
    rows.workflows.length > SLASH_PANEL_COLLAPSED_WORKFLOW_COUNT
      ? headCount + SLASH_PANEL_COLLAPSED_WORKFLOW_COUNT
      : null;
  return { ...rows, headCount, expandIndex };
}

function suggestionRowCount(rows: SuggestionRows): number {
  if (!rows.showWorkflows) {
    return rows.chatThreads.length;
  }
  return rows.expandIndex === null
    ? rows.headCount + rows.workflows.length + (rows.workflowActions ? 2 : 0)
    : rows.expandIndex + 1;
}

/** New workflow or Manage workflows, when the index is one of them. */
function workflowActionRow(
  index: number,
  rows: SuggestionRows,
): "new" | "manage" | undefined {
  if (!rows.workflowActions) {
    return undefined;
  }
  const offset = index - rows.headCount - rows.workflows.length;
  return offset === 0 ? "new" : offset === 1 ? "manage" : undefined;
}

/** The chat action row for an index, if it is one. */
function suggestionActionRow(
  index: number,
  rows: SuggestionRows,
): SlashAction | undefined {
  return rows.actions[index];
}

function selectSlashSuggestionRow(
  index: number,
  rows: SuggestionRows,
  actions: SuggestionRowActions,
): void {
  if (index === rows.expandIndex) {
    // The collapsed overview keeps the first hidden workflow's index.
    // Activating it reveals that row and keeps keyboard selection there.
    actions.expandWorkflows();
    return;
  }
  const chatAction = suggestionActionRow(index, rows);
  if (chatAction) {
    chatAction.run();
    return;
  }
  const action = workflowActionRow(index, rows);
  if (action !== undefined) {
    (action === "new" ? actions.newWorkflow : actions.manageWorkflows)();
    return;
  }
  const workflow = rows.workflows[index - rows.headCount];
  if (workflow) {
    actions.insertWorkflow(workflow);
  }
}

function selectSuggestionRow(
  index: number,
  rows: SuggestionRows,
  actions: SuggestionRowActions,
): void {
  if (rows.showWorkflows) {
    selectSlashSuggestionRow(index, rows, actions);
    return;
  }
  const chatThread = rows.chatThreads[index];
  if (chatThread) {
    actions.insertChatThread(chatThread);
  }
}

function suggestionRowScrollTarget(
  index: number,
  rows: SuggestionRows,
): { readonly id: string } | undefined {
  if (index === rows.expandIndex) {
    return { id: SLASH_PANEL_SHOW_MORE_ID };
  }
  const chatAction = suggestionActionRow(index, rows);
  if (chatAction !== undefined) {
    return { id: slashActionOptionId(chatAction.id) };
  }
  const action = workflowActionRow(index, rows);
  if (action !== undefined) {
    return {
      id:
        action === "new"
          ? SLASH_PANEL_NEW_WORKFLOW_ID
          : SLASH_PANEL_MANAGE_WORKFLOWS_ID,
    };
  }
  return rows.workflows[index - rows.headCount];
}

function scrollSuggestionRowIntoView(
  index: number,
  rows: SuggestionRows,
  actionsOverview: SlashActionsOverview | null,
): void {
  if (rows.showWorkflows) {
    scrollSlashWorkflowIntoView(
      actionsOverview?.scrollTarget(index) ??
        suggestionRowScrollTarget(index, rows),
    );
  }
}

function createComposerSuggestionKeyDown(
  context: ComposerKeyDownContext,
  suggestions: ComposerSuggestionKeyDownContext,
): (event: KeyboardEvent) => boolean {
  return (event) => {
    return handleComposerKeyDownCapture(event, context, suggestions);
  };
}

function useComposerSuggestionMenu({
  composer,
  onKeyDown,
}: {
  readonly composer: ComposerSignals;
  readonly onKeyDown: (event: KeyboardEventLike) => void;
}): ComposerSuggestionMenuState {
  const isDesktop = useMediaQuery(SIDEBAR_DESKTOP_MEDIA_QUERY);
  const slashRange = useGet(composer.suggestion.activeSlashRange$);
  const selectedTask = useGet(composer.taskChips.task$);
  const selectTask = useSet(composer.taskChips.selectTask$);
  const selectedIndex = useGet(composer.suggestion.selectedSuggestionIndex$);
  const previewIndex = useGet(composer.suggestion.previewSuggestionIndex$);
  const previewSuggestion = useSet(composer.suggestion.previewSuggestion$);
  const setSelectedIndex = useSet(
    composer.suggestion.setSelectedSuggestionIndex$,
  );
  const close = useSet(composer.suggestion.closeSuggestionMenu$);
  const workflowsExpanded = useGet(composer.suggestion.slashWorkflowsExpanded$);
  const expandWorkflows = useSet(composer.suggestion.expandSlashWorkflows$);
  const workflowOverview = slashRange?.query === "";
  const collapseWorkflows = workflowOverview && !workflowsExpanded;
  const templatePanel = useSlashTemplatePanelActions(composer, close);
  const createActions = useCreateSlashActions(
    composer,
    slashRange?.query,
    templatePanel.leave,
  );
  const insertWorkflow = useSet(composer.workflow.insertWorkflow$);
  const insertChatThread = useSet(composer.suggestion.insertChatThread$);
  const workflowResult = useComposerWorkflowSuggestions(
    composer,
    slashRange?.query,
  );
  const workflowSuggestions = workflowResult.workflows;
  // Search results and @ mentions follow priority from top to bottom.
  // Only the desktop slash overview keeps its anchored action order.
  const reversedSuggestions = isDesktop && workflowOverview;
  const mentions = useComposerMentionSuggestions(composer, slashRange);
  const { chatThreads, showMentions } = mentions;
  const slashActions = useSlashActionsMenu({
    composer,
    query: slashRange?.query,
    workflows: workflowSuggestions,
    panel: templatePanel,
  });
  const actionsOverview = slashActions.overview;
  const searchActions = [...createActions, ...slashActions.searchActions];
  const showWorkflows =
    slashRange !== null &&
    (actionsOverview !== null ||
      workflowResult.loading ||
      searchActions.length > 0 ||
      workflowSuggestions.length > 0);
  const open = showWorkflows || showMentions;
  const rows = buildSuggestionRows({
    showWorkflows,
    actions: searchActions,
    collapseWorkflows,
    workflows: workflowSuggestions,
    workflowActions: workflowOverview && workflowsExpanded,
    chatThreads,
  });
  const rowCount = suggestionRowCount(rows);
  const overviewActionCount =
    reversedSuggestions && workflowOverview ? rows.headCount : null;
  const suggestionOrder =
    actionsOverview?.order ??
    Array.from({ length: rowCount }, (_, visualIndex) => {
      // The desktop overview reads workflows from most recent to least recent,
      // then actions in their anchored order below them. On narrow screens it
      // reads actions then workflows top-down, so callers pass null there.
      if (overviewActionCount !== null) {
        return visualIndex < rowCount - overviewActionCount
          ? overviewActionCount + visualIndex
          : rowCount - visualIndex - 1;
      }
      return reversedSuggestions ? rowCount - visualIndex - 1 : visualIndex;
    });

  function selectSuggestion(index: number): void {
    if (actionsOverview) {
      actionsOverview.select(index);
      return;
    }
    selectSuggestionRow(index, rows, {
      ...templatePanel,
      expandWorkflows,
      insertWorkflow,
      insertChatThread,
    });
  }

  const handleKeyDown = createComposerSuggestionKeyDown(
    { composer, selectedTask, selectTask, onKeyDown },
    {
      suggestionOrder,
      selectedSuggestionIndex: selectedIndex,
      showSuggestionMenu: open,
      setSelectedSuggestionIndex: setSelectedIndex,
      closeSuggestionMenu: close,
      selectSuggestion,
      scrollSuggestionIntoView: (index) => {
        scrollSuggestionRowIntoView(index, rows, actionsOverview);
      },
      crossSuggestionSubmenu: actionsOverview?.cross,
    },
  );

  return {
    open,
    selectedIndex,
    close,
    workflows: workflowSuggestions,
    previewIndex,
    previewSuggestion,
    workflowsLoading: workflowResult.loading,
    reversed: reversedSuggestions,
    reverseWorkflows: reversedSuggestions && !workflowOverview,
    collapseWorkflows,
    expandWorkflows,
    showWorkflowActions: rows.workflowActions,
    newWorkflow: templatePanel.newWorkflow,
    actionsOverview,
    cascade: actionsOverview !== null && isDesktop,
    searchActions,
    showWorkflows,
    chatThreads,
    mentionsLoading: mentions.loading,
    showMentions,
    highlightSuggestion: setSelectedIndex,
    selectWorkflow: insertWorkflow,
    selectChatThread: insertChatThread,
    handleKeyDown,
  };
}

/**
 * Resolves a paste against the editor before the host handler sees it. The host
 * gets first refusal so it can claim files; anything it leaves is inserted as
 * Markdown so pasted prose keeps its structure instead of arriving flattened.
 */
function useComposerPasteHandler(
  composer: ComposerSignals,
  onPaste: TiptapWorkflowComposerProps["onPaste"],
): (event: ClipboardEvent, currentTarget: HTMLElement) => boolean {
  const insertPromptMarkdown = useSet(composer.editor.insertPromptMarkdown$);

  return function handlePaste(event, currentTarget) {
    if (eventTargetsNonEditableNodeView(event)) {
      return false;
    }
    const clipboardData = event.clipboardData;
    const preventedBeforeHandler = event.defaultPrevented;
    onPaste({
      clipboardData,
      currentTarget,
      preventDefault: () => {
        event.preventDefault();
      },
    });
    if (!preventedBeforeHandler && event.defaultPrevented) {
      return true;
    }
    const plainText =
      clipboardData?.getData("text/plain") || clipboardData?.getData("text");
    if (plainText) {
      event.preventDefault();
      insertPromptMarkdown(plainText);
      return true;
    }
    return event.defaultPrevented;
  };
}

/**
 * The open suggestion session owns its data and editor keyboard integration.
 * It is a sibling of the editor, never a conditional parent of its DOM/ref.
 */
function ComposerSuggestionSession({
  composer,
  onKeyDown,
}: {
  readonly composer: ComposerSignals;
  readonly onKeyDown: ComposerKeyDownContext["onKeyDown"];
}) {
  const suggestionMenu = useComposerSuggestionMenu({
    composer,
    onKeyDown,
  });
  const attachSessionKeyDown = useSet(
    composer.suggestion.attachSessionKeyDown$,
  );
  const expandedSlashHeight = useGet(
    composer.suggestion.slashWorkflowsExpandedHeight$,
  );
  const suggestionAnchor = () => {
    // Resolve the card belonging to this editor, not another chat's composer.
    return composer.editor.editor.view.dom.closest(
      '[data-slot="chat-composer-card"]',
    );
  };
  const setSlashHintMenuRef = useSet(composer.suggestion.setSlashHintMenuRef$);
  const artifactsActive = useGet(composer.suggestion.artifactMentionsActive$);
  const computers = useLastResolved(computersEnabled$);
  const setMentionHintMenuRef = useSet(
    artifactsActive
      ? composer.suggestion.setArtifactMentionHintMenuRef$
      : computers
        ? composer.suggestion.setComputerMentionHintMenuRef$
        : composer.suggestion.setMentionHintMenuRef$,
  );

  return (
    <div
      className="contents"
      // This subtree owns the session listener, not the permanent editor DOM.
      // A new committed row closure detaches the old ref before reattaching;
      // preserve its React 19 cleanup. Abandoned renders never attach a ref.
      ref={(host) => {
        return attachSessionKeyDown(host, suggestionMenu.handleKeyDown);
      }}
    >
      <Popover
        open={suggestionMenu.open}
        onOpenChange={(open, details) => {
          if (!open) {
            suggestionMenu.close(details.reason === "escape-key");
          }
        }}
      >
        {suggestionMenu.showWorkflows && (
          <SlashWorkflowMenu
            menuRef={setSlashHintMenuRef}
            bare={suggestionMenu.cascade}
            anchor={suggestionAnchor}
          >
            {suggestionMenu.actionsOverview ? (
              <SlashActionsPanel
                overview={suggestionMenu.actionsOverview}
                workflows={suggestionMenu.workflows}
                workflowsLoading={suggestionMenu.workflowsLoading}
                selectedIndex={suggestionMenu.selectedIndex}
                previewIndex={suggestionMenu.previewIndex}
                onPreview={suggestionMenu.previewSuggestion}
                onSelectWorkflow={suggestionMenu.selectWorkflow}
                onNewWorkflow={suggestionMenu.newWorkflow}
                onManageWorkflows={() => {
                  suggestionMenu.close();
                }}
              />
            ) : (
              <SlashTemplatePanel
                actions={suggestionMenu.searchActions}
                reversed={suggestionMenu.reversed}
                reverseWorkflows={suggestionMenu.reverseWorkflows}
                workflows={suggestionMenu.workflows}
                workflowsLoading={suggestionMenu.workflowsLoading}
                collapseWorkflows={suggestionMenu.collapseWorkflows}
                onExpandWorkflows={suggestionMenu.expandWorkflows}
                expandedHeight={expandedSlashHeight}
                showWorkflowActions={suggestionMenu.showWorkflowActions}
                onNewWorkflow={suggestionMenu.newWorkflow}
                onManageWorkflows={() => {
                  suggestionMenu.close();
                }}
                selectedIndex={suggestionMenu.selectedIndex}
                previewIndex={suggestionMenu.previewIndex}
                onPreview={suggestionMenu.previewSuggestion}
                onSelectWorkflow={suggestionMenu.selectWorkflow}
                workflowOptionId={slashWorkflowOptionId}
              />
            )}
          </SlashWorkflowMenu>
        )}
        {suggestionMenu.showMentions && (
          <ComposerMentionSuggestionMenu
            menuRef={setMentionHintMenuRef}
            anchor={suggestionAnchor}
            chatThreads={suggestionMenu.chatThreads}
            loading={suggestionMenu.mentionsLoading}
            selectedIndex={suggestionMenu.selectedIndex}
            onSelectChatThread={suggestionMenu.selectChatThread}
            onHighlight={suggestionMenu.highlightSuggestion}
          />
        )}
      </Popover>
    </div>
  );
}

function useFollowupPlaceholder(
  composer: ComposerSignals,
  sessionActive: boolean,
  showDefaultPlaceholder: boolean,
) {
  const { t } = useTranslation();
  const optionsFeedback = useGet(composer.optionsFeedback.context$);
  const optionsFeedbackPlaceholder = optionsFeedback
    ? t(($) => {
        return $.chat.options.feedbackPlaceholder;
      })
    : "";
  const source = useRecommendedFollowupSource(composer.followup);
  const followupItem = optionsFeedback ? undefined : source?.followups[0];
  const followup = followupItem?.prompt ?? "";
  const hasInput = useGet(composer.editor.hasInput$);
  const insertText = useSet(composer.editor.insertText$);
  const editor = composer.editor.editor;
  const acceptFollowupWithMethod = (acceptMethod: "button" | "tab") => {
    if (
      !followupItem ||
      !source ||
      hasInput ||
      editor.view.composing ||
      workflowComposerHasContent(editor)
    ) {
      return false;
    }
    if (composer.threadId) {
      captureRecommendedFollowupSelected({
        threadId: composer.threadId,
        messageId: source.eventId,
        layout: "followup-placeholder",
        followupIndex: 0,
        followupCount: source.followups.length,
        followup: followupItem,
        acceptMethod,
      });
    }
    insertText(followupItem.prompt);
    return true;
  };
  const acceptFollowup = () => {
    return acceptFollowupWithMethod("button");
  };
  const displayPlaceholder =
    optionsFeedbackPlaceholder ||
    followup ||
    (showDefaultPlaceholder
      ? t(($) => {
          return $.chat.composer.emptyPrompt;
        })
      : "");
  const tabEnabled =
    !optionsFeedback && Boolean(followup) && !hasInput && !sessionActive;
  const tabKey = tabEnabled ? (source?.eventId ?? "") : "";
  const placeholderRef = (element: HTMLDivElement | null) => {
    if (!element) {
      return;
    }
    if (
      composer.threadId &&
      source &&
      !optionsFeedback &&
      !hasInput &&
      !workflowComposerHasContent(editor)
    ) {
      reportRecommendedFollowupsShown(
        element,
        source,
        composer.threadId,
        "followup-placeholder",
      );
    }
    const props = editor.options.editorProps;
    const attributes = props.attributes;
    if (
      typeof attributes !== "object" ||
      (attributes.placeholder === displayPlaceholder &&
        Boolean(props.handleKeyDown) === tabEnabled &&
        element.dataset.followupTabKey === tabKey)
    ) {
      return;
    }
    element.dataset.followupTabKey = tabKey;
    editor.setOptions({
      editorProps: {
        ...props,
        attributes: {
          ...attributes,
          placeholder: displayPlaceholder,
          "aria-placeholder": displayPlaceholder,
        },
        handleKeyDown: tabEnabled
          ? (view, event) => {
              return (
                isPlainTab(event) &&
                event.target === view.dom &&
                !event.isComposing &&
                event.keyCode !== 229 &&
                acceptFollowupWithMethod("tab")
              );
            }
          : undefined,
      },
    });
  };
  return {
    followup,
    optionsFeedbackPlaceholder,
    placeholderRef,
    acceptFollowup,
  };
}

/**
 * Keep the editor's parent and send owner mounted across menu transitions.
 * Presence only needs token ranges; no workflow/model/mention payload is read
 * until a token opens a session. An empty/loading mention session still owns
 * the fallback keyboard path, even while its popover has no visible rows.
 */
function ComposerSuggestionMenu({
  composer,
  actions,
  children,
}: {
  readonly composer: ComposerSignals;
  readonly actions: ComposerActions;
  readonly children: ReactNode;
}) {
  const sessionActive = useGet(composer.suggestion.sessionActive$);
  const showDefaultPlaceholder = !composer.editor.forwardComposer;
  const {
    followup,
    optionsFeedbackPlaceholder,
    placeholderRef,
    acceptFollowup,
  } = useFollowupPlaceholder(composer, sessionActive, showDefaultPlaceholder);
  const selectedTask = useGet(composer.taskChips.task$);
  const selectTask = useSet(composer.taskChips.selectTask$);
  const onKeyDown = useComposerKeyboard(composer, actions);
  return (
    <>
      <EditorDeviceReferences composer={composer} />
      <div
        ref={placeholderRef}
        className="relative flex min-h-full flex-col [&_[data-placeholder]]:before:content-none [&_[data-placeholder]]:after:content-none"
        onKeyDownCapture={(event) => {
          if (
            sessionActive ||
            !composer.editor.editor.view.dom.contains(event.target as Node)
          ) {
            // Let the suggestion menu or the placeholder button own its keys.
            return;
          }
          const nativeEvent = event.nativeEvent;
          const handled = handleComposerKeyDownCapture(nativeEvent, {
            composer,
            selectedTask,
            selectTask,
            onKeyDown,
          });
          if (handled || nativeEvent.defaultPrevented) {
            event.stopPropagation();
          }
        }}
      >
        <WorkflowComposerPlaceholder
          composer={composer}
          followup={followup}
          optionsFeedbackPlaceholder={optionsFeedbackPlaceholder}
          showDefaultPlaceholder={showDefaultPlaceholder}
          acceptFollowup={acceptFollowup}
        />
        {children}
      </div>
      {sessionActive && (
        <ComposerSuggestionSession composer={composer} onKeyDown={onKeyDown} />
      )}
    </>
  );
}

export function TiptapWorkflowComposer({
  signals,
  onDraftChange,
  actions,
  onPaste,
}: TiptapWorkflowComposerProps) {
  const composer = signals;
  const handlePaste = useComposerPasteHandler(composer, onPaste);
  const setContainerRef = useSet(composer.editor.setContainerRef$);

  return (
    <ComposerSuggestionMenu composer={composer} actions={actions}>
      <div
        // The composer card owns responsive height allocation so its footer
        // can change modes without changing the surrounding card height.
        //
        // The editable area has to claim all of that height, the way a
        // textarea does. ProseMirror's own stylesheet only sets `position`
        // and whitespace handling and never sizes the editor, so filling the
        // container is entirely the caller's job:
        // https://github.com/ProseMirror/prosemirror-view/blob/master/style/prosemirror.css
        //
        // This used to be a chain of `min-h-full`, and it silently stopped
        // one level in. A percentage `min-height` only resolves against a
        // parent whose own `height` is definite, and an element carrying just
        // `min-height: 100%` still computes `height: auto`, so the next
        // `min-height: 100%` below it resolved to nothing. On a 900px-wide
        // composer that left `.ProseMirror` 40px tall inside a 144px input
        // area: four fifths of the card looked like the editor but was not.
        // Every click there landed on this wrapper instead, blurring the
        // editor before the slot's click handler focused it again, and that
        // focus round trip re-ran the composer card's `focus-within`
        // border-color and focus-veil transitions, repainting the whole card.
        //
        // Both ProseMirror and Tiptap answer "make the editor fill its box"
        // with flex rather than percentage heights, which is what this does:
        // the wrapper is the column, this container grows into it, and the
        // editor grows into this container. `flex-auto` keeps `flex-basis:
        // auto`, so a long draft still contributes its intrinsic height and
        // the composer keeps growing until the editor's own max-height takes
        // over.
        // https://discuss.prosemirror.net/t/how-can-i-set-a-prosemirror-editor-to-be-100-height/5226
        // https://github.com/ueberdosis/tiptap/discussions/1546
        className="flex min-h-0 flex-auto flex-col [&_.ProseMirror]:flex-auto"
        ref={setContainerRef}
        onInput={(event) => {
          // The mount command targets the container for semantic document
          // changes; native contenteditable input targets ProseMirror.
          if (event.target === event.currentTarget) {
            onDraftChange?.();
          }
        }}
        onPasteCapture={(event) => {
          const handled = handlePaste(
            event.nativeEvent,
            composer.editor.editor.view.dom,
          );
          if (handled) {
            event.stopPropagation();
          }
        }}
      />
    </ComposerSuggestionMenu>
  );
}

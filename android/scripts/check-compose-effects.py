#!/usr/bin/env python3
"""Guard Android main-source boundaries for Compose, lifecycle and shared APIs."""

import re
import sys
from pathlib import Path

from kotlin_source import code_only, main_source_files


BACK_HANDLER_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/DestinationLifecycle.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt"),
    }
)

NAVIGATION_BACK_HANDLER_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouNavDisplay.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceSearchMotion.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceToolbarChrome.kt"),
    }
)

# Local-only STARTED lifecycle users (clocks, animations, activity/lifecycle plumbing) that do not
# trigger network reads, disk downloads, or shared model ownership claims.
STARTED_LIFECYCLE_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/MainActivity.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/LocalActivityDates.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouMotion.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouShimmer.kt"),
        Path("core/realtime/src/main/kotlin/ai/okou/android/chat/WorkspaceRealtimeLifecycle.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatRunningWave.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ConversationReplyAvatar.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouRunningSpinner.kt"),
    }
)

# Audited Coil Compose image-loader sites: local-only files/bitmaps or RESUMED-gated network reads.
COIL_COMPOSABLE_ALLOWED = frozenset(
    {
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorIcon.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/CustomConnectorIcon.kt"),
        Path("app/src/main/kotlin/ai/okou/android/auth/WorkspaceLogo.kt"),
        Path("feature/mail/src/main/kotlin/ai/okou/android/chat/MailDraftBody.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatMessageAttachments.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatDraftAttachments.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactImageViewer.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactVideoViewer.kt"),
    }
)

ANIMATE_CONTENT_SIZE_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouMotion.kt"),
    }
)

CIRCULAR_PROGRESS_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouCircularProgressIndicator.kt"),
        # A determinate arc on its own clock that holds still with reduced motion.
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouRunningSpinner.kt"),
    }
)

LINEAR_PROGRESS_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/ContentReadProgress.kt"),
    }
)

MODAL_BOTTOM_SHEET_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt"),
    }
)

DIALOG_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouConfirmationDialog.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/SettingsModal.kt"),
    }
)

OUTLINED_TEXT_FIELD_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouFormControls.kt"),
    }
)

# The selection field and compact, inline actions own their button layout.
BUTTON_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/actions/OkouButton.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/actions/OkouProviderButton.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/content/ChatCardButton.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/OkouFormControls.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ConversationReplyActions.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactMediaPlayback.kt"),
        # Session tools, terminal keys and the session switch: not actions, so not the action button.
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/remotedevices/ComputerViewer.kt"),
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/remotedevices/DesktopViewer.kt"),
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/remotedevices/TerminalViewer.kt"),
    }
)

WEB_VIEW_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/OkouApplication.kt"),
        Path("core/markdown/src/main/kotlin/ai/okou/android/chat/ConversationHtmlPreview.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactPresentationViewer.kt"),
    }
)

SNACKBAR_DURATION_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt"),
    }
)

# Synchronous platform and SDK callbacks that must finish work before returning.
RUN_BLOCKING_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/widget/StatusChatsWidgetRemoteViewsService.kt"),
        Path("core/push/src/main/kotlin/ai/okou/android/push/OkouFirebaseMessagingService.kt"),
        Path("core/realtime/src/main/kotlin/ai/okou/android/chat/AblyRealtimeConnection.kt"),
    }
)

# Shared default and persistence JSON configurations.
JSON_BUILDER_ALLOWED = frozenset(
    {
        Path("core/network/src/main/kotlin/ai/okou/android/api/OkouJson.kt"),
    }
)

FILTER_CHIP_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/selectionandinput/OkouChip.kt"),
    }
)

SEGMENTED_LIST_ITEM_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceToolDirectoryRow.kt"),
    }
)

SNACKBAR_HOST_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt"),
    }
)

SHOW_SNACKBAR_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/WorkspaceFeedbackHost.kt"),
    }
)

# Audited external-handoff / Custom Tabs owners that construct outbound ACTION_VIEW or CustomTabsIntent.
EXTERNAL_INTENT_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/WebLinks.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/ArtifactOriginalShare.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/StravaNativeAuthorizer.kt"),
    }
)

SWITCH_ALLOWED = frozenset(
    {
        Path("core/ui/src/main/kotlin/ai/okou/android/SettingsRows.kt"),
    }
)

# Audited owners that explicitly own and cancel (or process-scope) a structured CoroutineScope.
COROUTINE_SCOPE_OWNER_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/OkouApplication.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatComposerOwner.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ComposerJournalStore.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ConversationReadSession.kt"),
        Path("core/media/src/main/kotlin/ai/okou/android/artifacts/PinnedDiskFiles.kt"),
        Path("feature/connectors/src/main/kotlin/ai/okou/android/connectors/ConnectorAuthorizationRunner.kt"),
        Path("feature/remote-devices/src/main/kotlin/ai/okou/android/remotedevices/AndroidNodeHostController.kt"),
        Path("feature/settings/src/main/kotlin/ai/okou/android/instructions/PersonalInstructionsDraftStore.kt"),
        Path("feature/settings/src/main/kotlin/ai/okou/android/instructions/PersonalInstructionsOwner.kt"),
        Path("feature/updates/src/main/kotlin/ai/okou/android/updates/AppUpdates.kt"),
    }
)

# Audited infinite frame-loop primitives (withInfiniteAnimationFrameMillis,
# withInfiniteAnimationFrameNanos, rememberInfiniteTransition). Each allowlisted site must:
# 1. Share one clock where multiple instances can appear on screen (no per-row / per-block loops).
# 2. Stop completely under rememberReducedMotion() so Compose settles idle.
# 3. Pause when back-stacked (OkouNavDisplay underlay), off-screen, or stopped.
# 4. Not be a low-frequency polling loop that should use delay().
INFINITE_ANIMATION_ALLOWED = frozenset(
    {
        Path("app/src/main/kotlin/ai/okou/android/chat/ChatRunningWave.kt"),
        Path("app/src/main/kotlin/ai/okou/android/chat/ConversationReplyAvatar.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouShimmer.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouRunningSpinner.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouLiveWaveform.kt"),
        # Debug catalog specimen clock.
        Path("app/src/debug/kotlin/ai/okou/android/designsystem/catalog/CatalogStatusAndFeedback.kt"),
        Path("app/src/main/kotlin/ai/okou/android/foryou/ForYouDeck.kt"),
        Path("core/ui/src/main/kotlin/ai/okou/android/designsystem/components/statusandfeedback/OkouLoadingMark.kt"),
    }
)

LINEAR_PROGRESS_CALL = re.compile(r"\bLinearProgressIndicator\s*\(")
LINEAR_PROGRESS_ALIAS = re.compile(
    r"\bimport\s+androidx\s*\.\s*compose\s*\.\s*material3\s*\.\s*LinearProgressIndicator\s+as\b"
)
PROGRESS_NAMED_ARG = re.compile(r"^\s*progress\s*=")

BUTTON_NAME = r"(?:Button|FilledTonalButton|ElevatedButton|OutlinedButton|TextButton)"
INFINITE_ANIMATION_NAME = (
    r"(?:withInfiniteAnimationFrameMillis|withInfiniteAnimationFrameNanos|rememberInfiniteTransition)"
)
CALL_ALIAS = re.compile(
    r"(?P<head>\bimport\s+(?:\w+\s*\.\s*)+"
    rf"(?P<name>{BUTTON_NAME}|{INFINITE_ANIMATION_NAME}|WebView|Json|DateUtils|Instant|runCatching|println|TODO))"
    r"(?P<tail>\s+as\s+(?P<alias>\w+))"
)
JSON_RETURN_TYPE = re.compile(
    r"(\)\s*:\s*(?:kotlinx\s*\.\s*serialization\s*\.\s*json\s*\.\s*)?)Json(?=\s*\{)"
)
JSON_CALL = re.compile(r"\bJson\s*[({]")

RULES = (
    (
        re.compile(r"\bInteractiveLifecycleStartEffect\b"),
        frozenset(),
        "InteractiveLifecycleStartEffect is retired; use LifecycleResumeEffect instead",
        None,
    ),
    (
        re.compile(
            r"\bBackHandler\b"
            r"|\bimport\s+androidx\s*\.\s*activity\s*\.\s*compose\s*\.\s*\*"
        ),
        BACK_HANDLER_ALLOWED,
        "use LiveDestinationBackHandler instead of raw BackHandler so STARTED entries do not intercept Back",
        "BACK_HANDLER_ALLOWED",
    ),
    (
        re.compile(
            r"\bNavigationBackHandler\b"
            r"|\bimport\s+androidx\s*\.\s*navigationevent\s*\.\s*compose\s*\.\s*\*"
        ),
        NAVIGATION_BACK_HANDLER_ALLOWED,
        "gate NavigationBackHandler on rememberDestinationResumed() and audit it in check-compose-effects.py",
        "NAVIGATION_BACK_HANDLER_ALLOWED",
    ),
    (
        re.compile(
            r"\bLifecycleStartEffect\b"
            r"|\bON_START\b"
            r"|\brepeatOnLifecycle\s*\(\s*(?:state\s*=\s*)?(?:Lifecycle\s*\.\s*State\s*\.\s*)?STARTED\b"
            r"|\bisAtLeast\s*\(\s*(?:Lifecycle\s*\.\s*State\s*\.\s*)?STARTED\b"
            r"|\bimport\s+androidx\s*\.\s*lifecycle\s*\.\s*compose\s*\.\s*\*"
        ),
        STARTED_LIFECYCLE_ALLOWED,
        "use LifecycleResumeEffect or Lifecycle.State.RESUMED so STARTED back-stack/underlay entries do not trigger work",
        "STARTED_LIFECYCLE_ALLOWED",
    ),
    (
        re.compile(
            r"\b(?:AsyncImage|rememberAsyncImagePainter|SubcomposeAsyncImage)\b"
            r"|\bimport\s+coil3\s*\.\s*compose\s*\.\s*\*"
        ),
        COIL_COMPOSABLE_ALLOWED,
        "audit new Coil Compose image loaders and gate remote fetches on rememberDestinationActivated() or rememberDestinationResumed()",
        "COIL_COMPOSABLE_ALLOWED",
    ),
    (
        re.compile(r"\banimateContentSize\b"),
        ANIMATE_CONTENT_SIZE_ALLOWED,
        "use Modifier.okouAnimateContentSize() instead of raw animateContentSize so reduced motion is respected",
        "ANIMATE_CONTENT_SIZE_ALLOWED",
    ),
    (
        re.compile(r"\b(?:AlertDialog|BasicAlertDialog)\b"),
        frozenset(),
        "use OkouConfirmationDialog instead of raw AlertDialog/BasicAlertDialog",
        None,
    ),
    (
        re.compile(r"\bCircularProgressIndicator\b"),
        CIRCULAR_PROGRESS_ALLOWED,
        "use OkouCircularProgressIndicator instead of raw CircularProgressIndicator so reduced motion is respected",
        "CIRCULAR_PROGRESS_ALLOWED",
    ),
    (
        re.compile(r"\bModalBottomSheet\b"),
        MODAL_BOTTOM_SHEET_ALLOWED,
        "use SettingsSheet instead of raw ModalBottomSheet",
        "MODAL_BOTTOM_SHEET_ALLOWED",
    ),
    (
        re.compile(
            r"\bDialog\s*\("
            r"|\bimport\s+androidx\s*\.\s*compose\s*\.\s*ui\s*\.\s*window\s*\.\s*(?:Dialog\b|\*)"
        ),
        DIALOG_ALLOWED,
        "use SettingsModal or OkouConfirmationDialog instead of raw Compose Dialog so window animations, system bars, and destination lifecycle gating stay consistent",
        "DIALOG_ALLOWED",
    ),
    (
        re.compile(
            r"\bGlobalScope\b"
            r"|\bCoroutineScope\s*\(\s*Dispatchers\s*\.\s*(?:IO|Default|Main(?:\s*\.\s*immediate)?|Unconfined)\s*\)"
            r"|\bCoroutineScope\s*\((?:[^()]|\([^()]*\))*\)\s*\.\s*(?:launch|async)\b"
        ),
        frozenset(),
        "use a structured owner scope (such as OkouApplication.applicationScope, ArtifactMediaHost, viewModelScope, or rememberCoroutineScope) instead of GlobalScope or an ad-hoc CoroutineScope",
        None,
    ),
    (
        re.compile(r"\bCoroutineScope\s*\("),
        COROUTINE_SCOPE_OWNER_ALLOWED,
        "use an existing structured owner scope (such as OkouApplication.applicationScope, viewModelScope, or rememberCoroutineScope) or audit a cancellable owner in COROUTINE_SCOPE_OWNER_ALLOWED",
        "COROUTINE_SCOPE_OWNER_ALLOWED",
    ),
    (
        re.compile(r"\b(?:OutlinedTextField|OutlinedSecureTextField)\b"),
        OUTLINED_TEXT_FIELD_ALLOWED,
        "use OkouOutlinedTextField or OkouOutlinedSecureTextField instead of raw OutlinedTextField/OutlinedSecureTextField",
        "OUTLINED_TEXT_FIELD_ALLOWED",
    ),
    (
        re.compile(rf"\b{BUTTON_NAME}\s*\("),
        BUTTON_ALLOWED,
        "use OkouActionButton for actions instead of raw Material buttons",
        "BUTTON_ALLOWED",
    ),
    (
        re.compile(r"\bWebView\s*\("),
        WEB_VIEW_ALLOWED,
        "use the existing WebView hosts or audit a new WebView constructor",
        "WEB_VIEW_ALLOWED",
    ),
    (
        re.compile(r"\bSnackbarDuration\b"),
        SNACKBAR_DURATION_ALLOWED,
        "let WorkspaceFeedbackTimeout own the deadline instead of setting SnackbarDuration",
        "SNACKBAR_DURATION_ALLOWED",
    ),
    (
        re.compile(r"\brunBlocking\b"),
        RUN_BLOCKING_ALLOWED,
        "use suspending work instead of runBlocking outside audited synchronous callbacks",
        "RUN_BLOCKING_ALLOWED",
    ),
    (
        re.compile(r"\borg\s*\.\s*json\s*\.\s*(?:\w+|\*)|\b(?:JSONObject|JSONArray)\b"),
        frozenset(),
        "use kotlinx.serialization instead of org.json",
        None,
    ),
    (
        re.compile(r"\bDateUtils\s*\.\s*(?:formatDateTime|getRelativeTimeSpanString)\b"),
        frozenset(),
        "use shared formatters in LocalActivityDates.kt instead of DateUtils",
        None,
    ),
    (
        re.compile(r"\bprintln\s*\("),
        frozenset(),
        "remove println from production code",
        None,
    ),
    (
        re.compile(r"\bTODO\s*\("),
        frozenset(),
        "replace TODO with an implementation",
        None,
    ),
    (
        re.compile(r"\brunCatching\s*\{\s*(?:kotlin\s*\.\s*time\s*\.\s*)?Instant\s*\.\s*parse\s*\("),
        frozenset(),
        "use Instant.parseOrNull instead of wrapping Instant.parse in runCatching",
        None,
    ),
    (
        re.compile(r"\bFilterChip\b"),
        FILTER_CHIP_ALLOWED,
        "use OkouFilterChip instead of raw FilterChip so keyboard focus outline and multi-select check-icon spacing stay consistent",
        "FILTER_CHIP_ALLOWED",
    ),
    (
        re.compile(r"\bDropdownMenu\b"),
        frozenset(),
        "use WorkspaceMenu instead of raw DropdownMenu",
        None,
    ),
    (
        re.compile(r"\bSegmentedListItem\b"),
        SEGMENTED_LIST_ITEM_ALLOWED,
        "use OkouSegmentedItem or WorkspaceToolDirectoryRow instead of raw SegmentedListItem",
        "SEGMENTED_LIST_ITEM_ALLOWED",
    ),
    (
        re.compile(r"\bSnackbarHost\b"),
        SNACKBAR_HOST_ALLOWED,
        "use WorkspaceFeedbackHost instead of raw SnackbarHost",
        "SNACKBAR_HOST_ALLOWED",
    ),
    (
        re.compile(r"\bToast\b"),
        frozenset(),
        "use WorkspaceFeedbackHost instead of Android Toast",
        None,
    ),
    (
        re.compile(r"\bshowSnackbar\b"),
        SHOW_SNACKBAR_ALLOWED,
        "use showFeedbackResult, showFeedbackFailure, showFeedbackAction, or showFeedbackVisuals instead of raw showSnackbar so WorkspaceFeedbackTimeout owns the deadline",
        "SHOW_SNACKBAR_ALLOWED",
    ),
    (
        re.compile(r"\bcollectAsState\b"),
        frozenset(),
        "use collectAsStateWithLifecycle instead of raw collectAsState so background destinations stop collecting flows",
        None,
    ),
    (
        re.compile(r"\b(?:SharedPreferences|getSharedPreferences|getDefaultSharedPreferences)\b"),
        frozenset(),
        "use Jetpack DataStore under noBackupFilesDir instead of SharedPreferences",
        None,
    ),
    (
        re.compile(r"\bThread\s*\.\s*sleep\b"),
        frozenset(),
        "use coroutine delay() instead of blocking Thread.sleep",
        None,
    ),
    (
        re.compile(r"\b(?:openFileInput|openFileOutput|getDir)\s*\(|\b(?:filesDir|getFilesDir)\b"),
        frozenset(),
        "use noBackupFilesDir or cacheDir instead of filesDir, openFileInput, openFileOutput, or getDir so cloud backups do not retain private local data",
        None,
    ),
    (
        re.compile(
            r"\bSwitch\s*\("
            r"|\bimport\s+androidx\s*\.\s*compose\s*\.\s*material3\s*\.\s*Switch\b"
        ),
        SWITCH_ALLOWED,
        "use OkouSwitch instead of raw Switch so owning row ripple and thumb motion stay consistent",
        "SWITCH_ALLOWED",
    ),
    (
        re.compile(r"\bRECEIVER_EXPORTED\b"),
        frozenset(),
        "use ContextCompat.RECEIVER_NOT_EXPORTED when registering dynamic broadcast receivers",
        None,
    ),
    (
        re.compile(
            r"\bIntent\s*\(\s*(?:action\s*=\s*)?(?:(?:android\s*\.\s*content\s*\.\s*)?Intent\s*\.\s*)?ACTION_VIEW\b"
            r"|\bsetAction\s*\(\s*(?:(?:android\s*\.\s*content\s*\.\s*)?Intent\s*\.\s*)?ACTION_VIEW\b"
            r"|(?<![!=])=(?!=)\s*(?:(?:android\s*\.\s*content\s*\.\s*)?Intent\s*\.\s*)?ACTION_VIEW\b"
            r"|\bCustomTabsIntent\b"
            r"|\bimport\s+androidx\s*\.\s*browser\s*\.\s*customtabs\s*\.\s*\*"
        ),
        EXTERNAL_INTENT_ALLOWED,
        "use WebLinks (openWebLink / openMailLink) instead of raw ACTION_VIEW or CustomTabsIntent, or audit external handoff in EXTERNAL_INTENT_ALLOWED",
        "EXTERNAL_INTENT_ALLOWED",
    ),
    (
        re.compile(r"\bLocalConfiguration\s*\.\s*current\s*\.\s*locale\b"),
        frozenset(),
        "use LocalConfiguration.current.locales[0] instead of deprecated LocalConfiguration.current.locale",
        None,
    ),
    (
        re.compile(rf"\b{INFINITE_ANIMATION_NAME}\b"),
        INFINITE_ANIMATION_ALLOWED,
        "audit infinite animation frame loops in INFINITE_ANIMATION_ALLOWED: "
        "share one clock across repeated instances, stop completely under rememberReducedMotion(), "
        "pause when back-stacked (OkouNavDisplay underlay), off-screen, or stopped, "
        "and use delay() instead of vsync for low-frequency polling",
        "INFINITE_ANIMATION_ALLOWED",
    ),
    (
        re.compile(
            r"\bandroidx\s*\.\s*compose\s*\.\s*ui\s*\.\s*composed\b"
            r"|\bcomposed\s*[({]"
        ),
        frozenset(),
        "use Modifier.Node (for stateful, CompositionLocal-reading, layout/draw/focus, or hot-path modifiers) "
        "or @Composable fun Modifier.* (for simple composition-time chaining) instead of Modifier.composed",
        None,
    ),
)


def normalize_calls(source: str) -> str:
    """Match aliased calls without rejecting imports used only as types."""
    aliases = {m.group("alias"): m.group("name") for m in CALL_ALIAS.finditer(source)}
    if aliases:
        # Drop the 'as <alias>' clause (preserving newlines) before rewriting alias references
        # so identifier-level rules do not report an aliased import line twice.
        source = CALL_ALIAS.sub(
            lambda m: m.group("head") + "\n" * m.group("tail").count("\n"),
            source,
        )
        alias_pattern = re.compile(rf"(?<![\w.])(?:{'|'.join(aliases)})\b")
        source = alias_pattern.sub(lambda m: aliases[m.group(0)], source)
    # In 'fun codec(): Json { ... }' the brace starts the function body.
    return JSON_RETURN_TYPE.sub(r"\1", source)


def top_level_call_args(source: str, open_paren: int) -> tuple[list[str], int] | None:
    """Return top-level arguments and the offset after the matching parenthesis."""
    depth = 0
    args: list[str] = []
    current: list[str] = []
    i = open_paren
    while i < len(source):
        ch = source[i]
        if ch in "([{":
            depth += 1
            if depth > 1:
                current.append(ch)
        elif ch in ")]}":
            depth -= 1
            if depth == 0:
                arg = "".join(current).strip()
                if arg:
                    args.append(arg)
                return args, i + 1
            current.append(ch)
        elif ch == "," and depth == 1:
            args.append("".join(current).strip())
            current = []
        elif depth >= 1:
            current.append(ch)
        i += 1
    return None


def json_builder_lines(source: str) -> list[int]:
    lines: list[int] = []
    for match in JSON_CALL.finditer(source):
        if match.group().endswith("("):
            call = top_level_call_args(source, match.end() - 1)
            if call is None:
                continue
            args, end = call
            # Require a builder to distinguish calls from enum entries like Json("json").
            has_builder = any(arg.startswith("{") or re.match(r"builderAction\s*=", arg) for arg in args)
            if not has_builder and not source[end:].lstrip().startswith("{"):
                continue
        lines.append(source.count("\n", 0, match.start()) + 1)
    return lines


def json_builder_violations(relative: Path, source: str) -> list[str]:
    if relative in JSON_BUILDER_ALLOWED:
        return []
    return [
        f"{relative}:{line}: reuse OkouJson or audit a distinct Json configuration"
        for line in json_builder_lines(source)
    ]


def indeterminate_linear_progress_lines(source: str) -> list[int]:
    lines: list[int] = []
    for match in LINEAR_PROGRESS_ALIAS.finditer(source):
        lines.append(source.count("\n", 0, match.start()) + 1)
    for match in LINEAR_PROGRESS_CALL.finditer(source):
        call = top_level_call_args(source, match.end() - 1)
        args = call[0] if call else []
        is_determinate = (
            any(PROGRESS_NAMED_ARG.match(arg) for arg in args)
            or (len(args) > 0 and args[0].startswith("{"))
        )
        if not is_determinate:
            lines.append(source.count("\n", 0, match.start()) + 1)
    return lines


def indeterminate_linear_progress_violations(relative: Path, source: str) -> list[str]:
    if relative in LINEAR_PROGRESS_ALLOWED:
        return []
    message = (
        "use OkouLinearProgressIndicator instead of indeterminate LinearProgressIndicator "
        "so reduced motion is respected"
    )
    return [
        f"{relative}:{line}: {message}"
        for line in indeterminate_linear_progress_lines(source)
    ]


def allowlist_registry() -> list[tuple[str, frozenset[Path]]]:
    registry: list[tuple[str, frozenset[Path]]] = []
    for _, allowed, _, allowlist_name in RULES:
        if allowed:
            if not allowlist_name:
                raise ValueError("Non-empty RULES allowlist must specify an allowlist_name")
            registry.append((allowlist_name, allowed))
    registry.append(("JSON_BUILDER_ALLOWED", JSON_BUILDER_ALLOWED))
    registry.append(("LINEAR_PROGRESS_ALLOWED", LINEAR_PROGRESS_ALLOWED))
    return registry


def violations(root: Path, *, check_stale_allowlists: bool = False) -> list[str]:
    errors = []
    registry = allowlist_registry() if check_stale_allowlists else []
    matched_allowed: dict[str, set[Path]] = {name: set() for name, _ in registry}
    for path in main_source_files(root):
        relative = path.relative_to(root)
        source = normalize_calls(code_only(path.read_text()))
        for pattern, allowed, message, allowlist_name in RULES:
            if relative in allowed:
                if check_stale_allowlists and allowlist_name and pattern.search(source):
                    matched_allowed[allowlist_name].add(relative)
                continue
            for match in pattern.finditer(source):
                line = source.count("\n", 0, match.start()) + 1
                errors.append(f"{relative}:{line}: {message}")
        if relative in JSON_BUILDER_ALLOWED:
            if check_stale_allowlists and json_builder_lines(source):
                matched_allowed["JSON_BUILDER_ALLOWED"].add(relative)
        else:
            errors.extend(json_builder_violations(relative, source))
        if relative in LINEAR_PROGRESS_ALLOWED:
            if check_stale_allowlists and indeterminate_linear_progress_lines(source):
                matched_allowed["LINEAR_PROGRESS_ALLOWED"].add(relative)
        else:
            errors.extend(indeterminate_linear_progress_violations(relative, source))
    if check_stale_allowlists:
        for allowlist_name, allowed in registry:
            for stale in sorted(allowed - matched_allowed[allowlist_name]):
                errors.append(
                    f"{stale}: unused {allowlist_name} allowlist entry; "
                    "remove it from check-compose-effects.py"
                )
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent, check_stale_allowlists=True)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android Composable lifecycle and side-effect boundaries audited")

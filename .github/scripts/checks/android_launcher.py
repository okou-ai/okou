"""Audit source manifests before exempting the intentionally public Android entries."""

from dataclasses import dataclass
import os
from pathlib import Path, PurePosixPath
import sys
import xml.etree.ElementTree as ET
from xml.parsers import expat

ANDROID = "http://schemas.android.com/apk/res/android"
NAME = f"{{{ANDROID}}}name"
EXPORTED = f"{{{ANDROID}}}exported"
AUTO_VERIFY = f"{{{ANDROID}}}autoVerify"
SCHEME = f"{{{ANDROID}}}scheme"
HOST = f"{{{ANDROID}}}host"
PATH = f"{{{ANDROID}}}path"
MIME_TYPE = f"{{{ANDROID}}}mimeType"
PERMISSION = f"{{{ANDROID}}}permission"
RESOURCE = f"{{{ANDROID}}}resource"
MANIFEST = "android/app/src/main/AndroidManifest.xml"
ACTIVITY_RULE = "java.android.security.exported_activity.exported_activity"
SERVICE_RULE = "java.android.security.exported_service.exported_service"
RECEIVER_RULE = "java.android.security.exported_receiver.exported_receiver"
RULE = ACTIVITY_RULE
COMPONENTS = {"activity", "activity-alias", "service", "receiver", "provider"}
LAUNCHER_ACTIVITY = ".MainActivity"
CONNECTOR_CALLBACK_ACTIVITY = ".ConnectorAuthorizationCallbackActivity"
SHARE_ACTIVITY = ".ShareEntryActivity"
SHORTCUTS_METADATA = {
    NAME: "android.app.shortcuts",
    RESOURCE: "@xml/shortcuts",
}
QS_TILE_SERVICES = (
    ".entry.OkouNewChatTileService",
    ".entry.OkouVoiceTileService",
)
QS_TILE_PERMISSION = "android.permission.BIND_QUICK_SETTINGS_TILE"
QS_TILE_ACTION = "android.service.quicksettings.action.QS_TILE"
WIDGET_PROVIDERS = {
    ".widget.QuickCaptureWidgetProvider": "@xml/widget_quick_capture_info",
    ".widget.StatusChatsWidgetProvider": "@xml/widget_status_chats_info",
}
WIDGET_UPDATE_ACTION = "android.appwidget.action.APPWIDGET_UPDATE"
WIDGET_PROVIDER_METADATA_NAME = "android.appwidget.provider"
WIDGET_REMOTE_VIEWS_SERVICE = ".widget.StatusChatsWidgetRemoteViewsService"
WIDGET_REMOTE_VIEWS_PERMISSION = "android.permission.BIND_REMOTEVIEWS"
SHARE_ACTIONS = {"android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"}
ALWAYS_SKIP_DIRS = frozenset({"build", "node_modules"})
ROOT_SKIP_DIRS = frozenset({"capture", "design", "gradle", "scripts"})


@dataclass(frozen=True)
class ReviewedLauncher:
    entries: tuple[tuple[str, int, int], ...]

    def covers(self, rule, path, start_line, end_line):
        return (
            isinstance(path, str)
            and str(PurePosixPath(path)) == MANIFEST
            and type(start_line) is int
            and type(end_line) is int
            and any(
                rule == entry_rule and entry_start <= start_line <= end_line <= entry_end
                for entry_rule, entry_start, entry_end in self.entries
            )
        )


def reviewed_component_lines(content, expected_components):
    """Use XML locations, not a regex that could match a component in a comment."""
    parser = expat.ParserCreate(namespace_separator="}")
    expected_map = {
        (tag, name): rule for tag, name, rule in expected_components
    }
    stack = []
    active_key = None
    active_start = None
    found = {}

    def start(tag, attributes):
        nonlocal active_key, active_start
        stack.append(tag)
        if len(stack) == 3 and stack[:2] == ["manifest", "application"]:
            name = attributes.get(f"{ANDROID}}}name")
            key = (tag, name)
            if key in expected_map:
                active_key = key
                active_start = parser.CurrentLineNumber

    def end(tag):
        nonlocal active_key, active_start
        if len(stack) == 3 and stack[:2] == ["manifest", "application"] and active_key is not None:
            found[active_key] = (active_start, parser.CurrentLineNumber)
            active_key = None
            active_start = None
        stack.pop()

    parser.StartElementHandler = start
    parser.EndElementHandler = end
    parser.Parse(content, True)
    if set(found) != set(expected_map):
        raise ValueError("Cannot locate all reviewed Android public entries")
    return ReviewedLauncher(
        tuple(
            (rule, found[(tag, name)][0], found[(tag, name)][1])
            for tag, name, rule in expected_components
        )
    )


def _audit_launcher(activity, relative):
    if activity.get(EXPORTED) != "true" or len(activity) != 2:
        raise ValueError(
            f"{relative}: launcher must be exported with one intent filter and shortcuts metadata"
        )
    intents = [child for child in activity if child.tag == "intent-filter"]
    metadata = [child for child in activity if child.tag == "meta-data"]
    if len(intents) != 1 or len(metadata) != 1:
        raise ValueError(
            f"{relative}: launcher must declare exactly one intent-filter and one shortcuts meta-data"
        )
    intent = intents[0]
    entries = [(child.tag, child.attrib) for child in intent]
    expected = [
        ("action", {NAME: "android.intent.action.MAIN"}),
        ("category", {NAME: "android.intent.category.LAUNCHER"}),
    ]
    if (
        intent.attrib
        or len(entries) != 2
        or entries not in (expected, list(reversed(expected)))
        or any(len(child) for child in intent)
    ):
        raise ValueError(f"{relative}: only MAIN/LAUNCHER is reviewed; no data or extra routes")
    shortcuts = metadata[0]
    if shortcuts.attrib != SHORTCUTS_METADATA or len(shortcuts):
        raise ValueError(
            f"{relative}: launcher metadata only permits android.app.shortcuts=@xml/shortcuts"
        )


def _audit_qs_tile_service(service, relative):
    if (
        service.get(EXPORTED) != "true"
        or service.get(PERMISSION) != QS_TILE_PERMISSION
        or len(service) != 1
    ):
        raise ValueError(
            f"{relative}: Quick Settings tile {service.get(NAME)} must be exported with "
            "BIND_QUICK_SETTINGS_TILE and one QS_TILE intent filter"
        )
    intent = service[0]
    if intent.tag != "intent-filter" or intent.attrib or len(intent) != 1:
        raise ValueError(f"{relative}: unexpected Quick Settings tile intent-filter shape")
    if any(len(child) for child in intent):
        raise ValueError(f"{relative}: unexpected nested elements in Quick Settings tile filter")
    if [child.attrib for child in intent.findall("action")] != [{NAME: QS_TILE_ACTION}]:
        raise ValueError(f"{relative}: Quick Settings tile only permits action QS_TILE")


def _audit_widget_provider(receiver, expected_resource, relative):
    if receiver.get(EXPORTED) != "true" or len(receiver) != 2:
        raise ValueError(
            f"{relative}: widget provider {receiver.get(NAME)} must be exported with one "
            "APPWIDGET_UPDATE intent filter and one appwidget provider meta-data"
        )
    intents = [child for child in receiver if child.tag == "intent-filter"]
    metadata = [child for child in receiver if child.tag == "meta-data"]
    if len(intents) != 1 or len(metadata) != 1:
        raise ValueError(
            f"{relative}: widget provider {receiver.get(NAME)} must declare one intent-filter "
            "and one meta-data"
        )
    intent = intents[0]
    if intent.attrib or len(intent) != 1 or any(len(child) for child in intent):
        raise ValueError(f"{relative}: unexpected widget provider intent-filter shape")
    if [child.attrib for child in intent.findall("action")] != [{NAME: WIDGET_UPDATE_ACTION}]:
        raise ValueError(f"{relative}: widget provider only permits APPWIDGET_UPDATE")
    provider_meta = metadata[0]
    expected_meta = {NAME: WIDGET_PROVIDER_METADATA_NAME, RESOURCE: expected_resource}
    if provider_meta.attrib != expected_meta or len(provider_meta):
        raise ValueError(
            f"{relative}: widget provider {receiver.get(NAME)} metadata must match "
            f"{expected_resource}"
        )


def _audit_widget_remote_views_service(service, relative):
    if (
        service.get(EXPORTED) != "false"
        or service.get(PERMISSION) != WIDGET_REMOTE_VIEWS_PERMISSION
        or len(service) != 0
    ):
        raise ValueError(
            f"{relative}: widget RemoteViewsService must stay private with BIND_REMOTEVIEWS "
            "and no intent filters"
        )


def _audit_connector_auth_callback(activity, relative):
    if activity.get(EXPORTED) != "true" or len(activity) != 2:
        raise ValueError(
            f"{relative}: connector callback must be exported with exactly two VIEW intent filters"
        )
    https_found = False
    scheme_found = False
    for intent in activity:
        if intent.tag != "intent-filter" or len(intent) != 4:
            raise ValueError(f"{relative}: unexpected connector callback intent-filter shape")
        if any(len(child) for child in intent):
            raise ValueError(f"{relative}: unexpected nested elements in connector callback filter")
        intent_actions = [child.attrib for child in intent.findall("action")]
        intent_categories = {child.get(NAME) for child in intent.findall("category")}
        intent_data = [child.attrib for child in intent.findall("data")]
        if (
            intent_actions != [{NAME: "android.intent.action.VIEW"}]
            or intent_categories
            != {
                "android.intent.category.DEFAULT",
                "android.intent.category.BROWSABLE",
            }
            or len(intent_data) != 1
        ):
            raise ValueError(
                f"{relative}: connector callback only permits VIEW with DEFAULT/BROWSABLE and one data filter"
            )
        data = intent_data[0]
        if (
            intent.attrib == {AUTO_VERIFY: "true"}
            and data
            == {
                SCHEME: "https",
                HOST: "app.okou.ai",
                PATH: "/native/connector-authorization",
            }
        ):
            if https_found:
                raise ValueError(f"{relative}: duplicate connector callback HTTPS filter")
            https_found = True
        elif (
            not intent.attrib
            and data
            == {
                SCHEME: "ai.okou.android",
                HOST: "connector-authorization",
            }
        ):
            if scheme_found:
                raise ValueError(f"{relative}: duplicate connector callback scheme filter")
            scheme_found = True
        else:
            raise ValueError(
                f"{relative}: connector callback only permits https://app.okou.ai/native/connector-authorization "
                "(autoVerify=true) and ai.okou.android://connector-authorization"
            )
    if not (https_found and scheme_found):
        raise ValueError(
            f"{relative}: connector callback must declare both HTTPS App Link and custom-scheme filters"
        )


def _audit_share_entry(activity, relative):
    if activity.get(EXPORTED) != "true" or len(activity) != 2:
        raise ValueError(
            f"{relative}: share entry must be exported with exactly two SEND intent filters"
        )
    actions = set()
    for intent in activity:
        if intent.tag != "intent-filter" or intent.attrib or len(intent) != 3:
            raise ValueError(f"{relative}: unexpected share entry intent-filter shape")
        if any(len(child) for child in intent):
            raise ValueError(f"{relative}: unexpected nested elements in share intent filter")
        intent_actions = [child.attrib for child in intent.findall("action")]
        intent_categories = [child.attrib for child in intent.findall("category")]
        intent_data = [child.attrib for child in intent.findall("data")]
        if (
            len(intent_actions) != 1
            or set(intent_actions[0]) != {NAME}
            or intent_categories != [{NAME: "android.intent.category.DEFAULT"}]
            or intent_data != [{MIME_TYPE: "*/*"}]
        ):
            raise ValueError(
                f"{relative}: share entry only permits ACTION_SEND/SEND_MULTIPLE with DEFAULT and mimeType=*/*"
            )
        actions.add(intent_actions[0][NAME])
    if actions != SHARE_ACTIONS:
        raise ValueError(f"{relative}: share entry must declare SEND and SEND_MULTIPLE once each")


def _source_manifests(root):
    android_root = root / "android"
    if android_root.is_symlink():
        raise ValueError("android: source manifests must stay inside the repository")
    if not android_root.exists():
        return []
    manifests = []
    for current, dirs, _ in os.walk(android_root):
        current_path = Path(current)
        skip = ALWAYS_SKIP_DIRS | (ROOT_SKIP_DIRS if current_path == android_root else frozenset())
        kept = []
        for name in sorted(dirs):
            if name.startswith(".") or name in skip:
                continue
            candidate = current_path / name
            if candidate.is_symlink():
                relative = candidate.relative_to(root).as_posix()
                raise ValueError(f"{relative}: source manifests must stay inside the repository")
            kept.append(name)
        dirs[:] = kept
        if "src" in dirs:
            src_dir = current_path / "src"
            for src_current, src_dirs, src_files in os.walk(src_dir):
                src_path = Path(src_current)
                kept_src = []
                for name in sorted(src_dirs):
                    if name.startswith("."):
                        continue
                    candidate = src_path / name
                    if candidate.is_symlink():
                        relative = candidate.relative_to(root).as_posix()
                        raise ValueError(
                            f"{relative}: source manifests must stay inside the repository"
                        )
                    kept_src.append(name)
                src_dirs[:] = kept_src
                if "AndroidManifest.xml" in src_files:
                    manifests.append(src_path / "AndroidManifest.xml")
            dirs.remove("src")
    return sorted(manifests)


def reviewed_launcher(root):
    """Reject new public components or input routes; absence of Android is allowed."""
    root = Path(root)
    if (root / "android").exists() and not (root / MANIFEST).is_file():
        raise ValueError("Android project is missing its reviewed launcher manifest")
    reviewed = None
    for path in _source_manifests(root):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
            raise ValueError(f"{relative}: source manifests must stay inside the repository")
        content = path.read_text()
        if "<!DOCTYPE" in content:
            raise ValueError(f"{relative}: manifest DTDs are not supported")
        manifest = ET.fromstring(content)
        launchers = []
        connector_callbacks = []
        share_entries = []
        qs_tile_services = []
        widget_providers = []
        widget_remote_services = []
        for component in manifest.iter():
            if component.tag not in COMPONENTS:
                continue
            if (
                relative == MANIFEST
                and component.tag == "activity"
                and component.get(NAME) == LAUNCHER_ACTIVITY
            ):
                launchers.append(component)
            elif (
                relative == MANIFEST
                and component.tag == "activity"
                and component.get(NAME) == CONNECTOR_CALLBACK_ACTIVITY
            ):
                connector_callbacks.append(component)
            elif (
                relative == MANIFEST
                and component.tag == "activity"
                and component.get(NAME) == SHARE_ACTIVITY
            ):
                share_entries.append(component)
            elif (
                relative == MANIFEST
                and component.tag == "service"
                and component.get(NAME) in QS_TILE_SERVICES
            ):
                qs_tile_services.append(component)
            elif (
                relative == MANIFEST
                and component.tag == "receiver"
                and component.get(NAME) in WIDGET_PROVIDERS
            ):
                widget_providers.append(component)
            elif (
                relative == MANIFEST
                and component.tag == "service"
                and component.get(NAME) == WIDGET_REMOTE_VIEWS_SERVICE
            ):
                widget_remote_services.append(component)
            elif component.get(EXPORTED) != "false":
                raise ValueError(
                    f"{relative}: {component.tag} {component.get(NAME)} must explicitly "
                    "set android:exported=false; additional public entries need security review"
                )
        if relative != MANIFEST:
            continue
        application = manifest.find("application")
        if len(launchers) != 1 or application is None or launchers[0] not in application:
            raise ValueError(f"{relative}: expected one direct MainActivity launcher")
        _audit_launcher(launchers[0], relative)
        if len(connector_callbacks) != 1 or connector_callbacks[0] not in application:
            raise ValueError(
                f"{relative}: expected one direct ConnectorAuthorizationCallbackActivity entry"
            )
        _audit_connector_auth_callback(connector_callbacks[0], relative)
        if len(share_entries) != 1 or share_entries[0] not in application:
            raise ValueError(f"{relative}: expected one direct ShareEntryActivity entry")
        _audit_share_entry(share_entries[0], relative)
        if (
            len(qs_tile_services) != len(QS_TILE_SERVICES)
            or {service.get(NAME) for service in qs_tile_services} != set(QS_TILE_SERVICES)
            or any(service not in application for service in qs_tile_services)
        ):
            raise ValueError(f"{relative}: expected each reviewed Quick Settings tile once")
        for service in qs_tile_services:
            _audit_qs_tile_service(service, relative)
        if (
            len(widget_providers) != len(WIDGET_PROVIDERS)
            or {receiver.get(NAME) for receiver in widget_providers} != set(WIDGET_PROVIDERS)
            or any(receiver not in application for receiver in widget_providers)
        ):
            raise ValueError(f"{relative}: expected each reviewed widget provider once")
        for receiver in widget_providers:
            _audit_widget_provider(receiver, WIDGET_PROVIDERS[receiver.get(NAME)], relative)
        if (
            len(widget_remote_services) != 1
            or widget_remote_services[0] not in application
        ):
            raise ValueError(f"{relative}: expected one direct widget RemoteViewsService")
        _audit_widget_remote_views_service(widget_remote_services[0], relative)
        reviewed = reviewed_component_lines(
            content,
            (
                ("activity", LAUNCHER_ACTIVITY, ACTIVITY_RULE),
                ("activity", CONNECTOR_CALLBACK_ACTIVITY, ACTIVITY_RULE),
                ("activity", SHARE_ACTIVITY, ACTIVITY_RULE),
                *(("service", name, SERVICE_RULE) for name in QS_TILE_SERVICES),
                *(("receiver", name, RECEIVER_RULE) for name in WIDGET_PROVIDERS),
            ),
        )
    if (root / MANIFEST).exists() and reviewed is None:
        raise ValueError("Android public entries were not audited")
    return reviewed


if __name__ == "__main__":
    try:
        reviewed_launcher(sys.argv[1] if len(sys.argv) > 1 else ".")
    except (ValueError, OSError, ET.ParseError, expat.ExpatError) as failure:
        sys.exit(f"Android launcher audit failed: {failure}")
    print(
        "Android source manifests audited; only reviewed MainActivity, "
        "ConnectorAuthorizationCallbackActivity, ShareEntryActivity, "
        "Quick Settings tile services, and AppWidget providers may be public"
    )

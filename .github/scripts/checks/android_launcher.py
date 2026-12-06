"""Audit source manifests before exempting the intentionally public Android entries."""

from dataclasses import dataclass
from pathlib import Path, PurePosixPath
import sys
import xml.etree.ElementTree as ET
from xml.parsers import expat

ANDROID = "http://schemas.android.com/apk/res/android"
NAME = f"{{{ANDROID}}}name"
EXPORTED = f"{{{ANDROID}}}exported"
MIME_TYPE = f"{{{ANDROID}}}mimeType"
MANIFEST = "android/app/src/main/AndroidManifest.xml"
RULE = "java.android.security.exported_activity.exported_activity"
COMPONENTS = {"activity", "activity-alias", "service", "receiver", "provider"}
LAUNCHER_ACTIVITY = ".MainActivity"
SHARE_ACTIVITY = ".ShareEntryActivity"
SHARE_ACTIONS = {"android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"}


@dataclass(frozen=True)
class ReviewedLauncher:
    ranges: tuple[tuple[int, int], ...]

    def covers(self, rule, path, start_line, end_line):
        return (
            rule == RULE
            and isinstance(path, str)
            and str(PurePosixPath(path)) == MANIFEST
            and type(start_line) is int
            and type(end_line) is int
            and any(
                entry_start <= start_line <= end_line <= entry_end
                for entry_start, entry_end in self.ranges
            )
        )


def reviewed_activity_lines(content, expected_names):
    """Use XML locations, not a regex that could match an activity in a comment."""
    parser = expat.ParserCreate(namespace_separator="}")
    stack = []
    active_name = None
    active_start = None
    found = {}

    def start(tag, attributes):
        nonlocal active_name, active_start
        stack.append(tag)
        if stack == ["manifest", "application", "activity"]:
            name = attributes.get(f"{ANDROID}}}name")
            if name in expected_names:
                active_name = name
                active_start = parser.CurrentLineNumber

    def end(tag):
        nonlocal active_name, active_start
        if stack == ["manifest", "application", "activity"] and active_name is not None:
            found[active_name] = (active_start, parser.CurrentLineNumber)
            active_name = None
            active_start = None
        stack.pop()

    parser.StartElementHandler = start
    parser.EndElementHandler = end
    parser.Parse(content, True)
    if set(found) != set(expected_names):
        raise ValueError("Cannot locate all reviewed Android public entries")
    return ReviewedLauncher(tuple(found[name] for name in expected_names))


def _audit_launcher(activity, relative):
    if activity.get(EXPORTED) != "true" or len(activity) != 1:
        raise ValueError(f"{relative}: launcher must be exported with one intent filter")
    intent = activity[0]
    entries = [(child.tag, child.attrib) for child in intent]
    expected = [
        ("action", {NAME: "android.intent.action.MAIN"}),
        ("category", {NAME: "android.intent.category.LAUNCHER"}),
    ]
    if (
        intent.tag != "intent-filter"
        or intent.attrib
        or len(entries) != 2
        or entries not in (expected, list(reversed(expected)))
        or any(len(child) for child in intent)
    ):
        raise ValueError(f"{relative}: only MAIN/LAUNCHER is reviewed; no data or extra routes")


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


def reviewed_launcher(root):
    """Reject new public components or input routes; absence of Android is allowed."""
    root = Path(root)
    if (root / "android").exists() and not (root / MANIFEST).is_file():
        raise ValueError("Android project is missing its reviewed launcher manifest")
    reviewed = None
    for path in sorted(root.glob("android/*/src/**/AndroidManifest.xml")):
        relative = path.relative_to(root).as_posix()
        if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
            raise ValueError(f"{relative}: source manifests must stay inside the repository")
        content = path.read_text()
        if "<!DOCTYPE" in content:
            raise ValueError(f"{relative}: manifest DTDs are not supported")
        manifest = ET.fromstring(content)
        launchers = []
        share_entries = []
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
                and component.get(NAME) == SHARE_ACTIVITY
            ):
                share_entries.append(component)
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
        if len(share_entries) != 1 or share_entries[0] not in application:
            raise ValueError(f"{relative}: expected one direct ShareEntryActivity entry")
        _audit_share_entry(share_entries[0], relative)
        reviewed = reviewed_activity_lines(content, (LAUNCHER_ACTIVITY, SHARE_ACTIVITY))
    if (root / MANIFEST).exists() and reviewed is None:
        raise ValueError("Android public entries were not audited")
    return reviewed


if __name__ == "__main__":
    try:
        reviewed_launcher(sys.argv[1] if len(sys.argv) > 1 else ".")
    except (ValueError, OSError, ET.ParseError, expat.ExpatError) as failure:
        sys.exit(f"Android launcher audit failed: {failure}")
    print(
        "Android source manifests audited; only reviewed MainActivity and ShareEntryActivity may be public"
    )

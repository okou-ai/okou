"""Reject blocking sleeps and idle waits on an explicitly paused Compose test rule."""

import re
import sys
from pathlib import Path

from kotlin_source import code_only, source_files

SLEEP = re.compile(
    r"\b(?:Thread|SystemClock|TimeUnit\s*\.\s*[A-Z_]+)\s*\.\s*sleep\s*\("
)
SCENARIO = r"\s*\.\s*activityRule\s*\.\s*scenario\b"
MOVE = (
    r"\s*\.\s*moveToState\s*\(\s*(?:Lifecycle\s*\.\s*)?State\s*\.\s*"
    r"(?P<state>\w+)\s*(?:,\s*)?\)"
)
EVENT = re.compile(
    r"[{}]"
    # moveToState returns the scenario. Capture the last state in a chain,
    # including a chain that also initializes a local alias.
    r"|\b(?:val\s+(?P<alias>\w+)\s*=\s*)?"
    rf"(?P<receiver>\w+)(?P<direct>{SCENARIO})?(?:{MOVE})+"
    rf"|\bval\s+(?P<binding>\w+)\s*=(?:\s*(?P<owner>\w+){SCENARIO})?"
    r"|\b(?P<rule>\w+)\s*\.\s*(?:runOnIdle|waitForIdle|awaitIdle)\s*(?=[({])"
)


def paused_waits(source: str):
    # Follow direct calls and local scenario aliases in the same block. A nested
    # callback can run later, so it cannot inherit the caller's lifecycle state.
    scopes = [({}, set())]
    for event in EVENT.finditer(source):
        aliases, paused = scopes[-1]
        if event[0] == "{":
            scopes.append((aliases.copy(), set()))
        elif event[0] == "}":
            if len(scopes) > 1:
                scopes.pop()
        elif event["binding"]:
            aliases[event["binding"]] = event["owner"]
        elif event["receiver"]:
            receiver = event["receiver"]
            rule = receiver if event["direct"] else aliases.get(receiver)
            if event["alias"]:
                aliases[event["alias"]] = rule
            if rule:
                # A nested transition makes the enclosing rule's state uncertain.
                for _, previous in scopes:
                    previous.discard(rule)
                if event["state"] in {"STARTED", "CREATED", "DESTROYED"}:
                    paused.add(rule)
        elif event["rule"] in paused:
            yield event


def violations(root: Path) -> list[str]:
    errors = []
    for path in source_files(root, "test", "sharedTest", "androidTest"):
        source = path.read_text()
        if "sleep" not in source and "moveToState" not in source:
            continue
        code = code_only(source).replace("`", "")
        for matches, advice in (
            (
                SLEEP.finditer(code),
                "replace blocking sleep with a signal, bounded condition or test clock",
            ),
            (
                paused_waits(code),
                "use runOnUiThread for paused state or wait until RESUMED",
            ),
        ):
            for match in matches:
                line = code.count("\n", 0, match.start()) + 1
                errors.append(f"{path.relative_to(root)}:{line}: {advice}")
    return errors


if __name__ == "__main__":
    findings = violations(Path(__file__).resolve().parent.parent)
    if findings:
        print("\n".join(findings), file=sys.stderr)
        sys.exit(1)
    print("Android test waits audited")

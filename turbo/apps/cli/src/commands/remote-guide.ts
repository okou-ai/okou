export const REMOTE_GUIDE = `macOS desktop control

Use agent-desktop via okou remote exec for Mac GUI tasks, including requested
Computer Use in Chrome. Foreground Chrome needs no extension or profile lookup.
Cloud Browser and its input-request form use a separate session.

Connect
1. Run okou remote list --json and identify the requested Mac. Set CONN_ID
   to its exact id. Check control in services for commands, files and resources.
   A network grant only permits TCP forwarding. Request it separately with
   --service network. On devices without services check accessAllowed and
   accessExpiresAt. Stop on deny. Never substitute one permission for another.
   The card shows the shared --reason once. Optional --approval adds
   task context in the user's language. The callback starts the next run.
   For multiple permissions, use okou remote request-access --batch-file <path>
   --callback-prompt "<next step>" with one JSON array of {connectionId, service, reason}
   entries (control or network). Return the single URL as below.
   Single permission example for a failing build:
   okou remote request-access "$CONN_ID" --reason "Inspect local build logs" --approval '{"title":"Diagnose the failing build"}' --callback-prompt "Check access and locate the failed step."
   The exact approval URL renders the card. The next run can recheck access before operating.
   A denial ends the request. Check the current grant before connecting.
2. Start an isolated session for this task:
   okou remote exec --connection-id "$CONN_ID" --reason "Start isolated GUI session" 'agent-desktop session start --name okou-run --no-trace'
   Set SID to data.session_id. Pass it on each subsequent call:
   okou remote exec --connection-id "$CONN_ID" --reason "Check desktop permissions" "AGENT_DESKTOP_SESSION='$SID' agent-desktop status"
   Check Accessibility and Screen Recording. If missing, ask the user to grant
   the required permission on that Mac and recheck. Ask for unlock if screen_locked
   or no_console_session. Use the same wrapper with a specific reason below.

Observe, act, verify
- In Chrome, verify the requested window, profile, tab and account before input.
  A foreground window or profile name alone cannot establish identity. Ask
  if uncertain. Preserve drafts and never substitute another target.
- Honor background-only requests. Ask before taking focus if permission is
  unclear. Stop on denial, expiry, revocation, site restrictions, cancellation
  or user takeover. Never switch tools to bypass these decisions.
- Inspect with agent-desktop snapshot -i --compact --app "<app>" or use
  agent-desktop find --app "<app>" --role button --name "<label>" --first.
  Resolve ambiguous windows with list-windows and --window-id. For overlays
  inspect list-surfaces and snapshot --surface <kind> before acting behind them.
- Check data.complete and truncated even on success. For large trees use
  snapshot --skeleton -i --compact then snapshot --root '@<snapshot_id>:e<N>'.
  Increase --timeout-ms if needed. A partial read cannot prove absence.
- Use qualified refs verbatim in the same session, for example
  agent-desktop click '@s8f3k2p9:e5'. Refresh stale refs. Prefer check/uncheck
  to toggle. Never use Copy to read a value: it overwrites the user's clipboard.
- For sensitive input use agent-desktop type --stdin with a secure source on
  the Mac. Keep secrets out of command arguments, scripts, logs and screenshots.
  If secure input is unavailable, ask the user to enter it directly.
- Stay headless by default. --headed takes focus and moves the pointer. Use
  only for a necessary step that warrants interruption, such as opening a menu
  unavailable headlessly. Return to headless immediately. Never use --force
  for closing apps or blocked shortcuts without explicit user authorization
  for that destructive effect.
- Check data.disposition or error.disposition. Retry or substitute only when
  disposition.retry is safe. A failure can still have delivered the action.
  For uncertain results inspect live state only while authorized. Never replay
  an uncertain write with any tool.
  Check each batch entry's ok flag even on exit 0. Batches can succeed partially.
- Verify changes independently with a fresh snapshot or condition-based wait.
  Text in a field alone does not prove the app saved it.

Visual inspection and cleanup
- When necessary, capture only the relevant window on the Mac with
  agent-desktop screenshot --app "<app>" /tmp/<unique-file>.png then use
  okou remote download --connection-id "$CONN_ID" --reason "Inspect window" /tmp/<unique-file>.png /tmp/<unique-file>.png
  A window on another Space may be accessible even if capture fails.
- Remove only temporary files created for this task on both sides. End the session:
  okou remote exec --connection-id "$CONN_ID" --reason "End GUI session" "agent-desktop session end '$SID'"
  Report the verified outcome, any focus interruption and unresolved blockers
  or cleanup failures. Omit routine session details unless requested.`;

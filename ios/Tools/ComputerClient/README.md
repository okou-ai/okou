# iOS computer viewers

Desktop and Terminal use the pinned IrohLib Swift package. Each viewer opens a private endpoint only on demand and uses the selected computer's addresses and authorized relays without public discovery.

The desktop negotiates OKS2 and acknowledges binary H.264 and HEVC access units after VideoToolbox decoding. The same display layer renders inline and in system Picture in Picture. Entering Picture in Picture releases held input and discards queued user actions.

The terminal uses GhosttyTerminal with an in-memory backend. The PTY runs on the selected computer. The viewer reconstructs each snapshot at the remote grid size, switches to live output on the following control message and resizes the host only while in control. The app target excludes the previous WebKit bundle and WASM input. There is no JavaScript build step.

Only computers advertising Tunnel v3 and service sessions can open a viewer. The app requests a Control ticket, checks the host endpoint through iroh and authorizes one interactive stream for the selected operation. The viewer requires stream grants in the authenticated welcome and requests a signed ticket from `v3/authorize-stream`. A refusal ends the attempt. Switching modes or closing the view releases its transport. The host owns terminal sessions until explicitly ended.

## Device acceptance

Check a new and an existing chat. The composer has a single leading Add button. Open it and check that the connector tools still offer Cloud browser. With `iosComposerComputers` off, open Computers from Settings → Connections and verify that Add to chat has no Computers row. Turn the switch on and check that Computers appears directly below Connectors, before Clear draft. Open it, confirm the same directory, and close it to return to the unchanged draft. Starting Picture in Picture from this entry should also return to chat.

From Settings → Computers, use a disposable computer registered with verified V3 presence. Confirm that launching the app and displaying the directory do not request Local Network access. Repeat with Terminal. Test a direct connection and repeat with Local Network access denied and an authorized relay available. Confirm a routeless connection fails without opening a WebView. Verify both H.264 and HEVC, the first changing frames, and disconnecting with a static image.

In portrait, check the trackpad, keyboard, Zoom and Fit. Record an open and close cycle. Check that the keyboard covers the trackpad in place, the video stays still when it already fits above the keyboard and one row of shortcuts moves with the keyboard. Type on the desktop, use the arrows and dismiss with the chevron. Check Ctrl+C and Return in Terminal. Check direct touch and pinch in both orientations. Check the pointer at the edges of the video and ensure taps in the letterbox do nothing. Verify that new desktops start in control and manual reconnects start in view-only mode.

Check the directory capabilities, a Control connection and one matching stream authorization for each operation. Switch between View only and Control on the desktop, verify terminal ownership on two clients, close and reconnect, and confirm that interactive use leaves agent grants unchanged.

For both a live desktop without Picture in Picture and a terminal, press Home and return to the app. In the device's request log, check that no `v3/connect` or `v3/authorize-stream` request starts between pressing Home and tapping Reconnect. Expect one successful connection and stream authorization after the tap. In Terminal, check that the original shell output is visible before taking control and that `echo $$` reports the same process after taking control. Separately, stop the test host while viewing its desktop. Check the offline retry, bring the same host back online, reconnect, and verify new keyboard input on the host.

On a Mac desktop, tap Command then L, check that the browser selects the address bar and type ordinary text. Try Command, Shift, Z and Command-click a link. Double-tap Command, tap Tab twice and check that the switcher stays open until another Command tap. Try a locked modifier with a one-shot modifier, the arrow pad, and keyboard dismissal. After changing displays, losing control, entering Picture in Picture or disconnecting, verify that no key stays down.

In the isolated `--computer-pip` preview, the label above the picture shows the most recent short input packet from the actual writer. Check keysyms and down/up order (L is `006c`, Tab is `ff09`), including the standalone release after a locked shortcut. This exercises the phone without contacting a Mac. Repeat on a disposable Mac to check system behavior.

## Terminal acceptance

Launch a Debug or Staging build with `--computer-pip` and open Settings, then Terminal. The local echo peer cannot execute commands. Verify a legible primary grid, Take control, touch scrollback, text selection, keyboard toggling, marked text, session switching and a view-only reconnect. Tap Ctrl and type c twice. Check that the first keystroke interrupts the line and the second types a literal c. Check Left, Backspace and Return. Open and dismiss the desktop to check that the two input paths stay isolated.

Record two keyboard open and close cycles after taking control, then repeat in a new terminal with a short prompt. Step through the recording. New terminal and Keyboard should stay level throughout, with no flash at the destination or extra jump after dismissal. Check that the prompt remains visible above the tools when the keyboard is open.

Repeat with a disposable computer and two real viewers. While one is in vi or less, attach the other and quit the program. Check the restored shell and the absence of stale editor rows. Transfer control, resize the keyboard and check the remote grid. Ensure a watching phone can scroll and select text without affecting the shell. Verify that closing a viewer preserves the shell, and ending a terminal requires confirmation.

## Picture in Picture acceptance

Launch a Debug or Staging build with `--computer-pip` on an iPhone. This isolated preview uses a local directory and numbered H.264 frames decoded directly by VideoToolbox. It needs no account or computer. Open Settings, then Desktop. Start Picture in Picture. Check that the digits keep changing over the preview and on the Home Screen. Restore with the system control and verify View only before taking control. Minimize again, reopen Settings, and restore from the system window over the open sheet. The viewer must return in View only with the same dark controls and the keyboard disabled. Press Home directly from that restored viewer. There must be no system window, and returning must require a manual reconnect. Reconnect, minimize and close the system window. No session should reopen.

The offline preview has no authenticated root task. Launch Debug or Staging with only `--computer-pip-workspace` and sign into a disposable workspace. Only the device service, video source and terminal echo peer use the local preview. Open Settings → Computers → Preview Mac → Desktop. Test the same steps with a disposable V3 computer without either launch argument for network and remote input coverage.

Start Picture in Picture. While floating, leave an unsent draft in chat, open the sidebar, go Home and use the system restore button. Check that the live picture and controls return in View only, then take control and verify new input on the computer. Close the desktop and check the same workspace and draft. Repeat over Settings. Confirm that restoration requested no new ticket or stream. Check that dragging the system window does not move the remote pointer, the keyboard only sends input after Take control, and locking the phone or leaving the workspace ends viewing. Closing the window must leave agent access unchanged. In Settings, verify that changing Control leaves Network unchanged and stopping Network leaves Control unchanged.

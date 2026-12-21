# iOS computer viewport

The desktop uses the pinned IrohLib Swift package and a native OKS2 client. It opens a private endpoint only when a desktop is requested. It uses the selected computer's addresses and authorized relays without public discovery. VideoToolbox decodes binary H.264 and HEVC access units before acknowledgement. The same display layer renders inline and in system Picture in Picture. Swift sends input and frame acknowledgements through one ordered writer. Entering Picture in Picture releases held input and discards queued user actions.

Only Terminal loads a local WebKit document. It has no sign-in cookies and cannot navigate. Only the main frame in the isolated content world can request authorization for a single terminal stream. The native bridge never accepts an arbitrary path, ticket, host or operation from the document.

Only computers advertising Tunnel v3 and service sessions can open a viewer. The app requests a Control ticket, checks the host endpoint through iroh and authorizes one interactive stream for the selected operation. The viewer requires stream grants in the authenticated welcome and requests a signed ticket from `v3/authorize-stream`. A refusal ends the attempt. Switching modes or closing the view releases its transport. The host owns terminal sessions until explicitly ended.

## Refresh bundled terminal resources

Xcode uses the checked-in resources, including in sparse PR checkouts. Run the following from the repository root in a full checkout with the shared V3 client.

```sh
(cd turbo && pnpm install --frozen-lockfile)
turbo/apps/platform/node_modules/.bin/tsc -p ios/Tools/ComputerClient
node ios/Tools/ComputerClient/build.mjs
```

Review the sources and all three resources together. Keep the generated JavaScript and WebAssembly from the same build. The bundler rejects desktop code in the terminal document.

Xcode uses the compressed module as a build input. The app target expands it into `ComputerTunnel.wasm` and packages only the raw module. This avoids passing a gzip stream through the isolated WebKit world, which can reject the stream before the first connection.

Check a new and an existing chat with the workspace's `computers` switch off and on. The composer has a single leading Add button. Open it and check that the connector tools still offer Cloud browser. Manage devices only from Settings → Connections. With the switch off, open Remote devices there. With it on, open Computers there.

From Settings → Computers, use a disposable computer registered with verified V3 presence. Confirm that launching the app and displaying the directory do not request Local Network access. Test a direct connection and repeat with Local Network access denied and an authorized relay available. Confirm a routeless connection fails without opening a WebView. Verify both H.264 and HEVC, the first changing frames, and disconnecting with a static image.

In portrait, check the trackpad, keyboard, Zoom and Fit. Record an open and close cycle. Check that the keyboard covers the trackpad in place, the video remains visible without a downward jump and one row of shortcuts moves with the keyboard. Type on the desktop, use the arrows and dismiss with the chevron. Check Ctrl+C and Return in Terminal. Check direct touch and pinch in both orientations. Check the pointer at the edges of the video and ensure taps in the letterbox do nothing. Verify that new desktops start in control and manual reconnects start in view-only mode.

Check the directory capabilities, a Control connection and one matching stream authorization for each operation. Switch between View only and Control on the desktop, verify terminal ownership on two clients, close and reconnect, and confirm that interactive use leaves agent grants unchanged.

For both a live desktop without Picture in Picture and a terminal, press Home and return to the app. In the device's request log, check that no `v3/connect` or `v3/authorize-stream` request starts between pressing Home and tapping Reconnect. Expect one successful connection and stream authorization after the tap. In Terminal, check that the original shell output is visible before taking control and that `echo $$` reports the same process after taking control. Separately, stop the test host while viewing its desktop. Check the offline retry, bring the same host back online, reconnect, and verify new keyboard input on the host.

## Picture in Picture acceptance

Launch a Debug or Staging build with `--computer-pip` on an iPhone. This isolated preview uses a local directory and numbered H.264 frames decoded directly by VideoToolbox. It needs no account or computer. Open Settings, then Desktop. Start Picture in Picture. Check that the digits keep changing over the preview and on the Home Screen. Restore with the system control and verify View only before taking control. Minimize again, reopen Settings, and restore from the system window over the open sheet. The viewer must return in View only with the same dark controls and the keyboard disabled. Press Home directly from that restored viewer. There must be no system window, and returning must require a manual reconnect. Reconnect, minimize and close the system window. No session should reopen.

The offline preview has no authenticated root task. Launch Debug or Staging with only `--computer-pip-workspace` and sign into a disposable workspace with Computers enabled. Only the device service and video source use the local preview. Open Settings → Computers → Preview Mac → Desktop. Test the same steps with a disposable V3 computer without either launch argument for network and remote input coverage.

Start Picture in Picture. While floating, leave an unsent draft in chat, open the sidebar, go Home and use the system restore button. Check that the live picture and controls return in View only, then take control and verify new input on the computer. Close the desktop and check the same workspace and draft. Repeat over Settings. Confirm that restoration requested no new ticket or stream. Check that dragging the system window does not move the remote pointer, the keyboard only sends input after Take control, and locking the phone or leaving the workspace ends viewing. Closing the window must leave agent access unchanged. In Settings, verify that changing Control leaves Network unchanged and stopping Network leaves Control unchanged.

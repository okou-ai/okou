# iOS computer viewport

The app ships a local WebKit renderer with the same encrypted tunnel, desktop input protocol and terminal emulator as the web app. The desktop forwards compressed OKS2 access units to VideoToolbox. AVKit displays the decoded frames inline and in system Picture in Picture. The client acknowledges only a successful decode. Swift owns navigation, the authenticated workspace, reverification, permission changes, the native keyboard and the selected target. The document has no sign-in cookies and cannot navigate. Only the main frame in the isolated content world can request authorization for one V3 stream for the authorized connection and operation. The native bridge never accepts an arbitrary path, ticket, host or operation from the document.

Only computers advertising Tunnel v3 and service sessions can open a viewer. The app requests a Control ticket, checks the host endpoint through the shared iroh client and authorizes one interactive stream for the selected operation. The viewer requires stream grants in the authenticated welcome and requests a signed ticket from `v3/authorize-stream`. A refusal ends the attempt. Switching modes or closing the view releases its transport. The host owns terminal sessions until explicitly ended.

## Refresh bundled resources

Xcode uses the checked-in resources, including in sparse PR checkouts. Run the following from the repository root in a full checkout with the shared V3 client.

```sh
(cd turbo && pnpm install --frozen-lockfile)
turbo/apps/platform/node_modules/.bin/tsc -p ios/Tools/ComputerClient
node ios/Tools/ComputerClient/build.mjs
```

Review the sources and all three resources together. The worker is inlined because a local WebKit document cannot use Vite's worker loader.

Xcode uses the compressed module as a build input. The app target expands it into `ComputerTunnel.wasm` and packages only the raw module. This avoids passing a gzip stream through the isolated WebKit world, which can reject the stream before the first connection. The hosted resource test compiles the bundled module in that world and verifies its iroh entry point.

Check a new and an existing chat with the workspace's `computers` switch off and on. The composer has a single leading Add button. Open it and check that the connector tools still offer Cloud browser. Manage devices only from Settings → Connections. With the switch off, open Remote devices there. With it on, open Computers there.

From Settings → Computers, use a disposable computer registered with verified V3 presence. Check the directory capabilities, a Control connection and one matching stream authorization for each operation. Switch between View only and Control on the desktop, verify terminal ownership on two clients, close and reconnect, and confirm that interactive use leaves agent grants unchanged.

For both a live desktop without Picture in Picture and a terminal, press Home and return to the app. In the device's request log, check that no `v3/connect` or `v3/authorize-stream` request starts between pressing Home and tapping Reconnect. Expect one successful connection and stream authorization after the tap. In Terminal, check that the original shell output is visible before taking control and that `echo $$` reports the same process after taking control. Separately, stop the test host while viewing its desktop. Check the offline retry, bring the same host back online, reconnect, and verify new keyboard input on the host.

## Picture in Picture acceptance

Launch a Debug or Staging build with `--computer-pip` on an iPhone. This isolated preview uses a local directory and numbered H.264 frames from a bundled WebKit document. It needs no account or computer. Open Settings, then Desktop. Start Picture in Picture. Check that the digits keep changing over the preview and on the Home Screen. Restore with the system control and verify View only before taking control. Minimize again, reopen Settings, and restore from the system window over the open sheet. The viewer must return in View only with the same dark controls and the keyboard disabled. Press Home directly from that restored viewer. There must be no system window, and returning must require a manual reconnect. Reconnect, minimize and close the system window. No session should reopen.

Repeat with a disposable V3 computer to verify the real relay and stream. Switch conversations and apps, restore, and confirm that no new ticket or stream is requested. Check that dragging the system window does not move the remote pointer, the keyboard only sends input after Take control, and locking the phone or leaving the workspace ends viewing. Closing the window must leave agent access unchanged. In Settings, verify that changing Control leaves Network unchanged and stopping Network leaves Control unchanged.

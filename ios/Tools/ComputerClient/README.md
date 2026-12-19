# iOS computer viewport

The app ships a local WebKit renderer with the same encrypted tunnel, desktop decoder, input protocol and terminal emulator as the web app. Swift owns navigation, the authenticated workspace, reverification, permission changes, the native keyboard and the selected target. The document has no sign-in cookies and cannot navigate. Only the main frame in the isolated content world can request a single v3 stream pairing for the authorized connection and operation. The native bridge never accepts an arbitrary path, ticket, host or operation from the document.

Only computers advertising Tunnel v3 and service sessions can open a viewer. The app requests a Control ticket, checks the host endpoint through the shared iroh client and pairs one interactive stream for the selected operation. A failed connection or pairing ends that attempt. Switching modes or closing the view releases its transport. The host owns terminal sessions until explicitly ended.

## Refresh bundled resources

Xcode uses the checked-in resources, including in sparse PR checkouts. Regeneration requires the V3-only web client and its four-argument `runDesktopClient`. The build checks that the previous transport is absent.

Until [#57767](https://github.com/okou-ai/okou/pull/57767) lands, prepare the shared dependency in an isolated checkout of the iOS branch. The current bundle uses `6cb66f50ddcc2f6fbf9928f41938d8d5ceb941ba`. Leave the application branch and its API fixtures on the target base.

```sh
git fetch origin 6cb66f50ddcc2f6fbf9928f41938d8d5ceb941ba
git worktree add --detach ../ios-tunnel-build HEAD
cd ../ios-tunnel-build
git merge --no-commit --no-ff 6cb66f50ddcc2f6fbf9928f41938d8d5ceb941ba
```

Run the following from the full checkout with the V3-only shared sources. After the cutover, run it directly in the application checkout.

```sh
(cd turbo && pnpm install --frozen-lockfile)
turbo/apps/platform/node_modules/.bin/tsc -p ios/Tools/ComputerClient
node ios/Tools/ComputerClient/build.mjs
```

When using a separate checkout, copy only `ComputerClient.js`, `ComputerTunnel.wasm.gz` and `ComputerNotices.txt` from `ios/Okou/Resources` back to the application checkout. Review the sources and all three resources together. The worker is inlined because a local WebKit document cannot use Vite's worker loader.

Xcode uses the compressed module as a build input. The app target expands it into `ComputerTunnel.wasm` and packages only the raw module. This avoids passing a gzip stream through the isolated WebKit world, which can reject the stream before the first connection. The hosted resource test compiles the bundled module in that world and verifies its iroh entry point.

Check the signed-in app with the workspace's `computers` switch off and on. Use a disposable computer registered with verified V3 presence. Check the directory capabilities, a Control connection and one iroh pairing for each operation. Check viewing from chat before enabling input, verify terminal ownership on two clients, close and reconnect, and confirm that interactive use leaves agent grants unchanged.

For both a live desktop and a terminal, press Home and return to the app. In the device's request log, check that no `v3/connect` or `pair-stream` request starts between pressing Home and tapping Reconnect. Expect one successful connection and pairing after the tap. In Terminal, check that the original shell output is visible before taking control and that `echo $$` reports the same process after taking control. Separately, stop the test host while viewing its desktop. Check the offline retry, bring the same host back online, reconnect, and verify new keyboard input on the host.

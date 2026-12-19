# iOS computer viewport

The app ships a local WebKit renderer with the same encrypted tunnel, desktop decoder, input protocol and terminal emulator as the web app. Swift owns navigation, the authenticated workspace, reverification, permission changes, the native keyboard and the selected target. The document has no sign-in cookies and cannot navigate. Only the main frame in the isolated content world can request a single v3 stream pairing for the authorized connection and operation. The native bridge never accepts an arbitrary path, ticket, host or operation from the document.

The server selects the transport. For v2 the app uses the single-purpose desktop or terminal endpoint. For v3 it opens a Control session and pairs one interactive stream. Switching modes or closing the view releases its transport. The host owns terminal sessions until explicitly ended.

## Refresh bundled resources

Use a full checkout when the shared clients or their dependencies change. Xcode builds use the checked-in resources, including in sparse PR checkouts. From the repository root run

```sh
(cd turbo && pnpm install --frozen-lockfile)
turbo/apps/platform/node_modules/.bin/tsc -p ios/Tools/ComputerClient
node ios/Tools/ComputerClient/build.mjs
```

Review the source changes, the generated dependency notices and the three files under `ios/Okou/Resources` together. The compressed iroh module is copied byte for byte from the web package. The worker is inlined because a local WebKit document cannot use Vite's worker loader.

Check the signed-in app with the workspace's `computers` switch off and on. Use a disposable computer. Check viewing from chat before enabling input, verify terminal ownership on two clients, close and reconnect, and confirm that interactive use leaves agent grants unchanged.

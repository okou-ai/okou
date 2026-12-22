# Desktop browser extension

This package builds **Okou Chrome Extension**, the local Chrome extension that
connects to Okou Desktop through Native Messaging. The separate
[Okou Browser](../browser-extension) package serves cloud browsers.

## Build and test

Run these commands in this directory with Python 3 and Node.js 24+.

- `pnpm build` creates `dist/unpacked/` and a versioned ZIP in `dist/` with
  `manifest.json` at the root. Both use the production key.
- `pnpm build:unpacked` stages only the unpacked production files.
- `python3 scripts/build.py --development --unpacked dist/dev` builds the Dev
  variant for `ai.okou.chrome.dev`. The production host is `ai.okou.chrome`.
- `pnpm test` exercises the worker and both packaging variants.
- `pnpm test:chrome` opens a temporary profile and synthetic pages in Chrome
  for Testing. Set `CHROME_BIN` if Chrome is outside the default macOS location.
  Only the Native Messaging port is replaced for the test.

Desktop invokes the same Python builder directly, so packaging the macOS app
requires no additional JavaScript build step. The app embeds the unpacked
files at `Contents/Resources/ChromeExtension/` and registers the ID derived
from the public key in `Info.plist`. Keep both public keys stable so existing
profiles retain their extension IDs. See [installation](../../../desktop/README.md#okou-chrome-extension).

## Release

Release Please manages this component from the existing `0.2.0` baseline.
It updates `package.json`, `manifest.json`, the release manifest and the
changelog together. An extension release also requests at least a patch
release of Desktop. Desktop-only changes leave the extension version alone.

The release workflow builds the exact tagged commit and attaches
`desktop-browser-extension-X.Y.Z.zip` to `desktop-browser-extension-vX.Y.Z`.
A rerun verifies any existing asset byte for byte. Distribution to users
continues through Desktop. On the existing cleanup and reconnect alarms,
an idle unpacked extension checks its local manifest for a strictly newer
version with the same key. Changes to permissions, the worker entry point,
the manifest version or the minimum Chrome version require manual review
and reload. See [installation](../../../desktop/README.md#okou-chrome-extension)
for the first update from older copies and manual recovery.

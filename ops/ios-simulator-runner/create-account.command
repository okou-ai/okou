#!/bin/bash
# Run in the administrator's local Terminal. Only macOS reads the two passwords.
set -euo pipefail
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
[[ "$(uname -s)" == Darwin && -t 0 && "$(id -u)" != 0 ]] || {
  echo 'Open this command in Terminal on the Mac as a local administrator.' >&2
  exit 1
}
if id okouci >/dev/null 2>&1 || [[ -e /Users/okouci || -L /Users/okouci ]]; then
  echo 'The account name or home already exists. Verify it in Users & Groups before proceeding.' >&2
  exit 1
fi
echo 'Creating the standard account okouci. Enter the administrator password for sudo, then choose a unique CI login password when macOS asks.'
sudo /usr/sbin/sysadminctl -addUser okouci -fullName "Okou iOS CI" -shell /bin/zsh -password -
groups=$(id -Gn okouci)
[[ " $groups " != *" admin "* && "$(dscl . -read /Users/okouci NFSHomeDirectory)" == 'NFSHomeDirectory: /Users/okouci' ]] || exit 1
echo 'Standard account verified. Use Fast User Switching to sign in as okouci, then open install.command in this same folder.'

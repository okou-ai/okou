# Node tunnel over iroh

This standalone test package puts the v2 Yamux session on one bidirectional
QUIC stream. The host calls the existing `okou_node::node::session::run` with
`LinkKind::Relay` even on a direct path. Transport reachability never grants
loopback privileges. Nothing changes in the shipping Node or Pipe Worker.

## Verify the session locally

Run from this directory on Linux. The temporary home keeps the Node activity
log out of your normal profile.

```sh
cargo test --locked --no-run
(
  home=$(mktemp -d) || exit 1
  trap 'rm -rf "$home"' EXIT
  CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}" RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}" HOME="$home" cargo test --locked -- --nocapture
)
```

The tests use ephemeral signing keys and loopback sockets. The relay fixture
uses a self-signed certificate. One test disables relays, one disables IP
transports, and one dials with only a relay address and waits for a selected IP
path on that same connection. All three require a v2 welcome, reject an
unauthorized exec stream, open metadata and TCP streams concurrently, compare
1 MiB each way across a TCP half-close, and reject loopback-only reauthentication.

## Measure a network path separately

On two machines, run `cargo build --locked --example path` in this directory.
The example contacts public n0 relays with ephemeral identities and system
certificate trust. Use a trusted channel to exchange the printed public values.

1. On the client, run `target/debug/examples/path` and copy its client ID.
2. On the other machine, run `target/debug/examples/path CLIENT_ID` with that ID.
3. Paste the resulting peer ID and relay URL into the client together.

The peer accepts one matching identity and echoes fixed-size synthetic data.
The client checks each reply and prints the selected path at that instant.
The 64-byte samples span the initial connection and path discovery. Sample 12
measures an entire 1 MiB request followed by a 1 MiB reply. This probe measures
raw iroh only. It does not exercise Yamux, issue Node tickets or expose services.

An iroh relay is a separate service from the Okou Pipe Worker. The experiment
does not implement production peer discovery, Pipe fallback or a browser adapter.
One QUIC stream also retains ordering across all Yamux streams.

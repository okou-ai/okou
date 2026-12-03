# Bounded RFB session engine

This internal, unpublished crate establishes an authenticated connection for the
VNC engine tracked by [#34778](https://github.com/vm0-ai/okou/issues/34778).
It provides verified authentication, framebuffer decoding and caller-driven
capture/input sessions for the documented reference-server profile. Runner
integrates this engine through [Run-owned guest RPC](https://github.com/okou-ai/okou/blob/9813db4b51faa42c982dcfec1720caf5bd5b1b82/docs/runner-vnc-execution.md)
and the private authority API. The CLI, owner configuration and Agent inventory
compose those contracts without changing this engine. Product acceptance is
recorded separately.

## Contract

`authenticate` consumes an already connected, uniquely owned asynchronous stream,
a server certificate identity, one exact **certificate-free client**
`X509Authentication`, explicit `TrustRoots`, and a deadline. The caller must
validate its saved destination, profile and authorization before opening that
stream. This crate never resolves a hostname or opens a second socket.

`authenticate_with_client_certificate` requires an in-memory `ClientIdentity`.
`ClientIdentity::from_pkcs8_der` accepts 1–8 DER certificates totaling at most
64 KiB and a matching, nonempty, unencrypted PKCS#8 key of at most 16 KiB.

The owner binds a client identity credential to a saved VNC connection using
one of these exact profiles.

| Authentication method             | Security type | VeNCrypt subtype | Inner RFB credential |
| --------------------------------- | ------------- | ---------------- | -------------------- |
| `client_certificate`              | `x509_none`   | X509None (260)   | None                 |
| `client_certificate_vnc_password` | `x509_vnc`    | X509Vnc (261)    | Classic VNC password |

The `none` / `x509_none` and `vnc_password` / `x509_vnc` pairs remain
certificate-free and use `authenticate`.

The Owner API validates the PEM certificate chain and matching unencrypted
PKCS#8 key. It stores the normalized identity with KMS-backed encryption and
encrypts the classic VNC password separately when required. Owner and Agent
inventory responses provide metadata only.

For a session, the private authority API checks current Run and transport
authorization and the assigned Runner's exact authentication, security, and
transport capability before decrypting the credential. It rechecks authority
and configuration after decryption and returns the base64-encoded DER chain
and PKCS#8 key, with the classic password when required, in a
`Cache-Control: no-store` response to that Runner. Runner constructs the
`ClientIdentity` and calls `authenticate_with_client_certificate` with the
saved server name and trust roots, including over an SSH tunnel.

`authenticate_qemu_gssapi` selects only QEMU's VeNCrypt X509SASL subtype 263 for
GSSAPI over verified TLS. The published RFB extension assigns subtype 264 to
X509SASL. Runner calls the QEMU-specific entry point for the
[saved QEMU Kerberos profiles](#qemu-kerberos-product-integration).

The engine verifies TLS before passing credentials to the sealed MIT worker or
exchanging GSS tokens. The worker uses only the supplied Kerberos identities and
credentials, with online KDC exchanges delegated to the caller's checked route.
RFC4752 selects no inner security layer over verified TLS. Ticket, GSS, Run and
session expiry bound the stream lifetime, with a two-hour cap. Renewal applies
only before authentication completes. The outer owner must close idle sessions.

Routine CI exercises Rust protocol tests, native containment and an independent
MIT/KDC acceptor with a controlled RFB peer on both native targets. QEMU builds,
VM firmware and screenshots belong to optional real-server interoperability
checks. Owner-to-Runner product acceptance requires separate evidence. See
[`tests/QEMU_GSSAPI.md`](tests/QEMU_GSSAPI.md) for the fixture scope.

`authenticate_apple_dh` is a separate entry point for Apple's legacy ARD
security type 30. `authenticate_apple_vnc_password` separately selects the
optional classic password/type-2 branch observed on macOS 26.6.2 Remote
Management; it is not the X509Vnc profile. `authenticate_apple_srp` supports
Apple Direct SRP security type 36, and `authenticate_apple_rsa_srp` supports
Apple RSA/SRP security type 33. None of these raw-stream entry points supplies
post-authentication encryption or an authorization decision. Runner admits
Apple DH, Direct SRP, RSA/SRP and optional classic password as distinct saved
profiles under the [Apple product transport policy](#apple-product-transport-policy).

RFB 3.8 / VeNCrypt 0.2 supports the caller-selected X509None (subtype 260),
X509Vnc (261), X509Plain (262), or the separate **QEMU-specific** SCRAM profile
(subtype 263 on pinned QEMU 8.2.2) policy. TLS 1.2 or 1.3 verifies the certificate
chain, validity and saved DNS name or IP SAN before any reusable credential is
sent. Other offered X509 variants and insecure alternatives are never selected.
The X509 entry point has no verification bypass or fallback to bare None,
VncAuth, Plain, or anonymous TLS. The separate raw type-2 entry point requires
explicit selection; it cannot be reached by downgrading an X509 or Apple profile.
Certificate-free X509None verifies and encrypts the server channel but performs
no inner VNC client authentication; engine support is not a decision to expose
that profile in Runner or product configuration.

The certificate-required entry point uses fresh rustls client-auth resolution per
connection. It rejects a completed TLS handshake **before** any inner VNC
password or SecurityResult is processed when the server did not send a client
CertificateRequest or the client did not select a usable signing scheme. It
still verifies the server's chain/name with the selected `TrustRoots`, shares
the <=30s absolute deadline and never falls back to certificate-free TLS or
a raw/Plain security type. The resolver can prove only a request and usable
signer, **not that QEMU enforces client certificate verification**. In a local
pinned QEMU 8.2.2 fixture `verify-peer=off` sent CertificateRequest and accepted
an unrelated-CA client. Operators must separately establish `verify-peer=on`
and rejection of a bad client identity; the client cannot infer that server
setting from a successful handshake. The independent synthetic-CA acceptance
matrix and instructions are in [`tests/QEMU_MTLS.md`](tests/QEMU_MTLS.md).

Public trust uses `webpki-roots`; custom trust replaces those roots with 1-8 DER
certificates totaling at most 64 KiB. PEM parsing and its encoded-size limit belong
to the configuration layer. No server private key is accepted by this API.

VNC's legacy password challenge uses only eight bytes. `VncPassword` requires
1-8 printable ASCII bytes, preserves spaces and rejects longer or non-ASCII input
instead of truncating it. Its owned bytes are erased on drop and its Debug output
is redacted. Passwords, temporary keys and the DES key schedule are erased before
waiting for SecurityResult. X509Vnc uses DES inside verified TLS; the separate
bare type-2 Mac engine has **no** TLS, native server identity or subsequent
session encryption and needs an independently verified protective outer hop.
DES is never the transport's security boundary. Callers remain responsible
for their own copies of secrets; this is not a guarantee that a compiler or
TLS library makes no copies.

`PlainCredentials` requires 1-1023 UTF-8 bytes in each field, rejects embedded
NUL, preserves spaces and performs no normalization or truncation. Both fields
are erased on drop and Debug output is redacted. The exact username and password
lengths and bytes are sent only after verified TLS, then erased before waiting for
SecurityResult. Product configuration may impose a tighter username limit.

`X509Authentication::QemuScramSha256` is the engine profile for the
[saved QEMU SCRAM login method](#qemu-scram-product-integration). The engine
verifies the TLS certificate chain and server identity before selecting
SCRAM-SHA-256 as the sole SASL mechanism.
`QemuScramCredentials` accepts 1–255 ASCII username bytes from `!` through `~`,
excluding commas and equals signs, and 1–1023 printable ASCII password bytes.
It preserves all password bytes, including spaces. Its owned credentials are redacted and
erased on drop, although the SASL library's internal derived-key copies are not
guaranteed erasable. The server-first salt/iteration cost is checked before
running synchronous PBKDF2 on the blocking pool. The client requires a final
SCRAM server proof, successful SecurityResult and no SASL stream layer; verified
TLS protects the remainder of the session. **Pinned QEMU 8.2.2 swaps the
published RFB spec's subtype labels:** QEMU assigns X509SASL **263** and
TLSSASL **264**, whereas the spec assigns X509SASL **264**. This explicit
QEMU-specific 263 path refuses QEMU 264; it does not claim generic standards
X509SASL 264 support. The independent positive and negative fixture, cleanup,
and version pins are in [`tests/QEMU_SASL.md`](tests/QEMU_SASL.md).

`authenticate_rsa_aes` is a separate engine entry point for RA2 (5),
RA2_256 (129), RA2ne (6) and RA2ne_256 (130). It requires an independently
acquired full public-key-wire SHA256 pin and one exact credential subtype
(password-only or username/password, 1–255 exact UTF-8 bytes per field without NUL).
Server RSA parameters are bounded; each attempt uses a fresh 2048-bit client key
and bounded blocking crypto jobs. Full variants retain owned authenticated EAX
records for the session; `ne` explicitly returns raw after encrypted credentials
and requires protective outer transport under the current
[RSA-AES product policy](#rsa-aes-product-integration). The engine API itself
grants no authority. Protocol, key-pin bytes, backend erasure limits and the
independent eight-case matrix are in [`tests/RSA_AES.md`](tests/RSA_AES.md).

Authentication returns `Result<Authenticated<S>, Error>`. On success,
`Authenticated<S>` owns the selected transport, positioned immediately after
`SecurityResult`.

- For the [built-in framebuffer decoder](#framebuffer-contract), call
  `initialize(sharing_mode, deadline).await` directly on `Authenticated<S>`.
  It consumes the handle, sends `ClientInit`, reads `ServerInit`, and returns
  a `FramebufferConnection<S>` on success.
- For custom RFB message handling, call `into_stream()` to consume the handle
  and take ownership of its `AuthenticatedStream<S>`. Your code sends
  `ClientInit`, reads `ServerInit`, and handles subsequent RFB messages.

The certificate-free returned object retains no client credentials. The
certificate-required TLS connection may retain the client signing key until
stream teardown. This crate retains no extra application-owned plaintext key
buffer after key-provider import; Rustls/provider, compiler, kernel and TLS
record copies are not guaranteed erasable.

Dropping an in-flight handshake future drops its owned RFB stream. SCRAM's
bounded PBKDF2 step and RSA-AES's bounded crypto jobs run in Tokio's blocking
pool. Submitted jobs can outlive the stream and drop their owned inputs when
they finish. RSA-AES retains zeroizing directional keys for its authenticated
records.

After verifying TLS and validating the server's GSSAPI offer, QEMU GSSAPI can
start an isolated native Kerberos helper supervised by a dedicated reaper thread.
Dropping the handshake while the reaper is active signals it to stop any running
helper and finish cleanup independently. A slot held by a launched helper becomes
reusable only after the child has been reaped, its pipes closed, and cleanup of its
private resources verified. If cleanup cannot be confirmed, the slot stays reserved.
See the [Kerberos worker lifecycle](../kerberos-worker/README.md#isolation-and-ownership).

The owned transport is fixed at authentication. It is verified TLS for X509,
RSA-AES EAX for full RSA modes, or the separately selected supplied raw stream
for Apple and RSA `ne`.
No fallback changes that variant.

## QEMU SCRAM product integration

In the [Owner editor](../../turbo/apps/platform/src/views/okou-page/vnc-fields.tsx),
select **QEMU SCRAM-SHA-256 (X509SASL)** as the desktop's login method. The
saved desktop pairs a `qemu_scram_sha256` username/password credential with
`qemu_x509_sasl` security. Select the server certificate trust (public roots
or a custom CA). Set **VNC certificate name** to the certificate identity when
it differs from the saved desktop host. Cloudflare Access connections require
an explicit name. When the field is omitted, Runner verifies the certificate
against the saved desktop host.

For an authorized Run, the [private Runner API](../../turbo/apps/api/src/signals/services/runner-vnc.service.ts)
checks Runner's support for the exact authentication, security and transport
combination before decrypting the password. The `resolved_transport` handoff
includes the resolved certificate name, trust and credentials.
[Runner admission](../runner-remote/src/vnc/authority.rs) validates the pair and
constructs `X509Authentication::QemuScramSha256`.
[Session startup](../runner-remote/src/vnc/sessions.rs) passes that profile,
the server name and the trust roots to `rfb_client::authenticate`.

## QEMU Kerberos product integration

A saved desktop pairs `qemu_x509_gssapi` security with one of the following
credentials. Configure an explicit initiator and `vnc/<instance>` service in the
same Kerberos realm, independently of the TLS certificate identity.
[Owner editor](../../turbo/apps/platform/src/views/okou-page/vnc-kerberos-fields.tsx)

| Saved authentication method | Credential                            | KDC route |
| --------------------------- | ------------------------------------- | --------- |
| `qemu_kerberos_ticket`      | Imported ticket for the saved service | None      |
| `qemu_kerberos_keytab`      | Client keytab                         | Required  |
| `qemu_kerberos_password`    | Client password                       | Required  |

Imported service tickets are offline-only. For keytabs and passwords, the KDC
route has its own host, port and TCP transport. It is configured and authorized
independently of the RFB route. Supported KDC transports are direct, SSH,
Cloudflare Access and Tailscale. SSH requires Runner SSH support and a literal
loopback destination (`127.0.0.1` or `::1`) on the SSH host.
[KDC route validation](../runner-remote/src/vnc/kerberos.rs) ·
[KDC exchange](../runner-remote/src/vnc/kerberos/exchange.rs)

Runner initially resolves the connection without advertising Kerberos. After
`unsupported_profile`, it advertises Kerberos in a second request only if the
secret-free native worker bootstrap and teardown probe succeeds. The private
API checks current authority and the exact authentication, security, RFB
transport and KDC transport combination before decrypting credentials. The
ticket profile advertises KDC transport `none`. On `resolved_kerberos`, Runner
passes the connected RFB stream, resolved credentials, TLS server name and
trust roots to `authenticate_qemu_gssapi`.
[Runner admission](../runner-remote/src/vnc/authority.rs) ·
[Private Runner API](../../turbo/apps/api/src/signals/services/runner-vnc.service.ts) ·
[Session startup](../runner-remote/src/vnc/sessions.rs)

## RSA-AES product integration

The [Owner editor](../../turbo/apps/platform/src/views/okou-page/vnc-fields.tsx)
offers saved RSA-AES profiles for all four modes and both credential subtypes.
The [private API handoff](../../turbo/apps/api/src/signals/services/runner-vnc.service.ts)
resolves the saved profile as `resolved_rsa_aes`;
[Runner session startup](../runner-remote/src/vnc/sessions.rs) calls this engine
with the selected mode, pin and credentials. Saved authority and independent
VNC/route authorization belong to those callers, not this engine API.

RA2 and RA2_256 retain authenticated EAX records for the full session and admit
direct routes. Authentication-only RA2ne and RA2ne_256 do not protect subsequent
RFB traffic. They require a verified full-session protective route ending on the
RFB server: authorized, host-key-verified SSH to a literal server loopback
destination (`127.0.0.1` or `::1`), a live authenticated Tailscale peer stream,
or an authorized Cloudflare Access carrier with verified server-local origin
TLS. Direct raw routes and Cloudflare Access without origin TLS are rejected.

The API [configuration validator](../../turbo/apps/api/src/signals/services/vnc-configuration.utils.ts),
[stored-route validator](../../turbo/apps/api/src/signals/services/vnc-stored-route.ts)
and [Runner admission](../runner-remote/src/vnc/authority.rs) enforce these route
requirements. Saved admission metadata alone does not prove protection: Runner
also checks the [actual native stream](../runner-remote/src/vnc/native.rs) for a
live authenticated Tailscale peer or verified origin TLS before `ne` RFB
authentication.

These source paths do not establish deployment, product rollout or independently
verified Owner-to-Runner acceptance. The independent TigerVNC matrix in
[`tests/RSA_AES.md`](tests/RSA_AES.md) remains engine-only evidence; its loopback
`ne` captures do not authorize production raw-network use.

## Apple product transport policy

All four Apple profiles require independent VNC authorization and a verified
full-session protective transport ending on the Mac. The outer transport, not
Apple authentication, protects subsequent RFB framebuffer/input traffic.

| Route             | Required protection                                                                                                                                                                                                                             |
| ----------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| SSH               | An independently authorized SSH host with verified host-key identity terminating on the controlled Mac, and a literal Mac loopback RFB destination (`127.0.0.1` or `::1`). SSH to an intermediate host does not protect a plaintext onward hop. |
| Tailscale         | An authorized Tailscale configuration and an actual live, authenticated peer stream to the Mac. A saved configuration or destination address alone is not protection.                                                                           |
| Cloudflare Access | An authorized Access carrier plus verified server-local origin TLS inside WSS, using the configured origin server name and certificate trust. Access/WSS alone does not protect the origin hop.                                                 |

Raw direct routes and Cloudflare Access without origin TLS are rejected. The
[API route validator](../../turbo/apps/api/src/signals/services/vnc-configuration.utils.ts)
and [Runner admission](../runner-remote/src/vnc/authority.rs) enforce the route
requirements. Admission metadata is not proof of a protected connection:
[Runner session startup](../runner-remote/src/vnc/sessions.rs) also requires the
[actual native stream](../runner-remote/src/vnc/native.rs) to be a live
authenticated Tailscale peer stream or a verified origin-TLS stream before Apple
RFB authentication.

These admission rules and synthetic native-carrier tests do not establish
exact-Mac interoperability, product rollout or production acceptance. The
recorded Mac fixtures below retain their own versions, settings and
SSH-loopback setup; they are not evidence of Mac interoperability on every
admitted carrier.

## Optional classic password / type-2 engine boundary

The Mac-scoped `authenticate_apple_vnc_password` entry point accepts exact
`RFB 003.889`, replies as RFB 3.8, and selects type 2 only when it is offered.
It reuses the 16-byte VNC DES challenge and bounded SecurityResult handling,
then returns before ClientInit; absent type 2, wrong passwords, malformed
results, timeouts and cancellation cannot yield a session. Only the observed
macOS 26.6.2 Remote Management classic-password configuration is independently
verified, not every Mac version or standalone Screen Sharing mode. The eight-byte
password limit is a protocol weakness even when a random password is used.
**The Mac password option itself may expose the RFB listener to other clients**;
requiring a protected Okou route cannot restrict that listener. Host-side ingress
isolation and exact grants/capabilities remain independently required alongside
the [Apple product transport policy](#apple-product-transport-policy). Engine
support does not configure the Mac listener or grant VNC authority.

## Apple DH / ARD type 30 engine boundary

The Apple-DH entry point accepts the observed macOS `RFB 003.889` banner,
responds as RFB 3.8 and selects security type 30 only when offered. It rejects
other banners, unavailable type 30, and malformed
negotiation before sending credentials. The selected method reads bounded DH
parameters, derives an AES-128 key from MD5 of the padded shared secret, and
sends the specified 128-byte AES-ECB username/password block followed by a
fixed-width client public value. Username and password each require 1–63 exact
UTF-8 bytes without NUL; neither is truncated. Classic VNC's eight-byte limit
does not apply. Owned credentials and key material are redacted and erased where
the Rust types permit it; no claim is made about compiler, kernel, or external
library copies.

The engine accepts only 1024–4096-bit, 16-byte-aligned declared DH lengths,
small nontrivial generators, full-width odd moduli and in-range server public
values. The independently exercised macOS 26.6.2 server used generator 5 and a
stable 4096-bit modulus. macOS 15.6 offers the 1024-bit RFC 2409 group 2 with
generator 2; that weaker group is accepted because type 30 only protects the
credential exchange inside the required outer transport. Other macOS
versions/configurations are not thereby established. The implementation does
not prove modulus primality. One absolute deadline, no longer than 30 seconds,
covers the handshake. Failure or cancellation drops the owned stream and never
falls back to another type.

Local errors expose a static `diagnostic_code()` without nested source errors or
peer-provided text. Apple DH parameter rejection also retains an allow-listed
check and, when read, the public generator and declared key-byte count. It does
not retain modulus/public-value bytes, credentials or derived key material.
Runner records this bounded metadata with the Run/connection identity and
connection stage before converting it to the existing coarse RPC/observation
reason. This diagnostic does not broaden the accepted authentication parameters.

**Type 30 protects the credential exchange only.** It does not authenticate the
server or encrypt later RFB framebuffer/input. Product callers must enforce the
[Apple product transport policy](#apple-product-transport-policy). Engine
support is not an owner permission, product rollout or production activation
decision.

## Apple Direct SRP / type 36 engine boundary

`authenticate_apple_srp` accepts exact macOS `RFB 003.889`, responds as RFB
3.8, and selects only security type 36 when offered. Apple's direct-SRP branch
entry begins with the single selection byte; unlike ordinary RFB 3.8 security
types, no preceding separate selection byte is sent. The complete branch entry
and proof response are each sent in one bounded write for the tested Mac parser.
There is no fallback to type 30, type 33, or a bare VNC security method. It
sends a bounded username branch entry, then requires the exact RFC 5054
Appendix A 4096-bit group and generator 5, a 32-byte salt, a 512-byte in-range
server public value, an 80-byte options field, flag zero, and an iteration
count from 10,000 to 250,000. Any mismatch is rejected before password
derivation. The initial profile reflects one tested macOS 26.6.2 (25G83)
configuration; it does not claim to support every macOS version or Remote
Management setting.

Apple's observed password prehash is PBKDF2-HMAC-SHA512 to 128 bytes, followed
by SRP-6a's SHA-512 proof exchange. The PBKDF2 loop yields and checks the
shared authentication deadline every 256 iterations. The client generates a
fresh 512-bit private exponent and nonce, checks the exact 92-byte final
server token, compares its SRP M2 proof in constant time, and only then accepts
the separate RFB SecurityResult. Wrong or missing proof cannot return an
`Authenticated` stream. Credentials require exact 1–255-byte UTF-8 username
and 1–1023-byte UTF-8 password values without NUL; Debug output is redacted
and owned secret buffers are zeroized where supported. The crate makes no
claim about compiler, kernel, socket, or external-library copies.

**SRP authenticates the server and password holder, but it does not encrypt
the post-authentication RFB session.** Product callers must enforce the
[Apple product transport policy](#apple-product-transport-policy). The ignored
exact-Mac fixture runs on that Mac through host-key-verified SSH, uses literal
loopback VNC and a one-time dedicated test password, and checks accepted
credentials, a corrupted server proof, and rejected credentials. It does not
initialize or read the desktop. An earlier direct-public-port authentication
probe is not a product transport policy.

## Apple RSA/SRP / type 33 engine boundary

`authenticate_apple_rsa_srp` is a caller-selected engine entry point.
It selects type 33 on exact `RFB 003.889`, sending the selection and `RSA1`
request in one write (required by the tested Mac parser). It accepts only the
observed 301-byte RSA reply: canonical DER SPKI encoding of an RSA-2048 public
key with exponent 65537 and zero trailing byte. This on-wire key is **not a
trusted host identity** and must never substitute for the verified outer
transport required by the [Apple product transport policy](#apple-product-transport-policy).
A randomized PKCS#1 v1.5 encrypted username is sent in the bounded RSA1
entry. The separate `AppleRsaSrpCredentials` requires a 1–234-byte UTF-8
username: the 2048-bit RSA block permits 245 plaintext bytes, of which Apple
uses 11 for framing. A 1–1023-byte password and both credential fields reject
embedded NUL; no truncation or normalization is performed.

The exact RSA1 challenge envelope is validated before using the same pinned
RFC 5054 group, generator, PBKDF2 and SRP-6a calculations as type 36. The
client verifies the complete 98-byte RSA-branch final token, including a
constant-time check of SRP M2, followed by SecurityResult. Malformed keys,
lengths, group, proof or server result fail closed; no fallback to types 30,
36 or weaker VNC security is attempted. The same absolute 30-second-or-earlier
caller deadline applies. This establishes the observed Mac profile only, not
all macOS versions or settings. The issued key does not encrypt post-auth RFB
traffic. The saved RSA/SRP profile follows the same Apple product transport
policy; engine support does not establish product rollout or production
acceptance.

## Shared deadlines and failure handling

The earlier of the caller deadline and 30 seconds bounds the whole handshake.
RFB version exchange, security negotiation, any selected TLS handshake, and the
authentication/result exchange all consume that same absolute deadline rather
than receiving per-stage budgets.
An authentication deadline error retains only the bounded local stage active at
expiry. The stage locates the client-side protocol responsibility; it does not
identify whether a server, firewall, proxy or another network component caused
silence. The deadline is checked at phase boundaries and before returning an
authenticated connection, including when a ready server result and the timeout
become observable together.
Remote failure text is limited to 4 KiB, consumed by its declared length, discarded
and never included in errors. Unsupported or malformed results fail closed.
Failure, timeout, or cancellation drops the owned stream. Callers must not retain
socket clones if dropping it must disconnect the peer. No connection or input is
retried automatically.

## Framebuffer contract

`Authenticated::initialize(sharing_mode, deadline)` requires an explicit
`SharingMode::Shared` or `SharingMode::Exclusive` for each connection. It sends
ClientInit's shared-flag as 1 or 0 respectively. Shared requests that existing
clients remain connected; exclusive requests that they be disconnected. The server
may refuse or override either request according to its configuration. Successful
initialization does not confirm exclusive control, prevent a later client from
connecting, or exclude local input. There is no automatic mode change or reconnect
after refusal, and this crate imposes no additional cross-session control lock.

Initialization validates bounded ServerInit metadata and negotiates 32-bit
little-endian true-color RGBX (depth 24, 8-bit channels at shifts 0/8/16). Native
server formats are validated before this
normalization. Desktop names are bounded and discarded. Only ZRLE, CopyRect, Raw,
Cursor and DesktopSize are advertised, in that preference order.

The returned `FramebufferConnection` owns the selected post-authentication
stream, framebuffer, exact per-pixel coverage, cursor shape and one persistent
zlib inflater. Call
`update(false, deadline)` for the initial full-frame request. A full request clears
coverage; subsequent `update(true, deadline)` calls can accumulate partial updates.
`pixels()` returns borrowed immutable RGBA only when every pixel is known. It never
substitutes black or stale pixels for missing coverage. CopyRect transfers validity
alongside pixels with overlap-safe semantics, including invalidating a destination
copied from an unknown source.

DesktopSize advances `geometry_epoch()`, discards old framebuffer contents and
requires the next request to be nonincremental. It can occur before other
rectangles in the same message. `update_sequence()` advances only after processing
a complete FramebufferUpdate. Neither sequence nor complete coverage proves that
a remote application has settled; the session owns capture/input coordination.

Cursor pixels and hotspot are separate from the desktop image. Alpha follows the
per-row cursor mask; the Cursor extension does not supply the cursor's desktop
position. Empty shapes remove the cursor. The decoder does not composite a cursor,
resize the server or transfer clipboard text. The session layer adds PNG and
keyboard/pointer operations. Bell and bounded standard ServerCutText messages are
consumed and discarded.

Initialization and updates consume ownership. Error, timeout, or dropping the
future drops the stream and its storage; a partially decoded connection cannot be
reused. Each operation is bounded by the earlier of its caller deadline and 30
seconds, with a fresh check before success. Decode work yields between rows/tiles
and inflate chunks capped at 64 KiB of input and output each. Limiting input also
bounds synchronous work on empty DEFLATE blocks that produce no pixels. There are
no detached workers or retries.

## Decoder limits and accounting

| Resource                                            | Bound                              |
| --------------------------------------------------- | ---------------------------------- |
| Width or height                                     | 8,192 pixels; neither may be zero  |
| Total framebuffer pixels                            | 21,233,664                         |
| ServerInit name / discarded standard clipboard text | 4 KiB each                         |
| Rectangles per update                               | 4,096                              |
| ZRLE compressed rectangle                           | 88 MiB                             |
| Wire bytes per update, including headers            | 128 MiB                            |
| Messages before a framebuffer update                | At most 63 Bell/clipboard messages |
| Cursor dimensions                                   | 256 by 256                         |
| Accounted shared decoder/capture memory             | 256 MiB                            |

ZRLE decompressed storage is bounded before allocation by four bytes per rectangle
pixel plus 382 bytes per 64-by-64 tile (and one overflow-detection byte). Every
tile must decode to exactly its pixel count, with no extra decompressed data.
Palette indices, per-row packed bits and run lengths are checked. The zlib stream
continues across rectangles; each length field bounds its compressed chunk.

Heap buffers use fallible allocation and reserve their actual capacity against a
shared budget before use. Reservations cover framebuffer pixels, coverage bits,
cursor replacement, compressed and decompressed rectangles, decoded RGBA, tile
scratch and overlapping old/new resize buffers. An additional conservative 256 KiB
reservation covers inflater state and fixed protocol/decoder overhead. Scratch is
released after each rectangle. `memory_usage()` exposes retained and peak accounted
bytes. Compressed input is released immediately after inflation, before allocating
RGBA/tile scratch, allowing high-detail 4K frames within the same total budget.
The compressed cap includes headroom above the geometry-derived decoded bound for
normal deflate framing. Accounting measures buffers,
not process RSS. TLS/socket buffers, allocator
metadata and caller-created copies are outside this budget. Session captures and
encoder/input storage use this same budget as described below.

## Session contract

`Session::new(connection)` adopts an initialized `FramebufferConnection`. The
session is noncloneable and operations require mutable access, serializing capture
and input without a worker or queue. An operation takes ownership of the connection
before awaiting IO; failure or cancellation then closes it and leaves the session
closed. Invalid input detected before IO preserves the untouched session. `close()`
and dropping the session immediately release the transport; retained captures keep
only their own memory reservations. No reconnect or input replay is automatic.

The caller owns idle timers, current authorization and Run/session admission.
`expires_at()` supplies a two-hour maximum operation deadline. Every operation is
clamped to that expiry, but an idle, unpolled object does not close itself or detect
a disconnect. The Runner owner must close/drop it on expiry, revocation or
Run termination. This crate never establishes another socket or opens a destination.

`capture(deadline)` starts a nonincremental full-frame request. It consumes one
complete response before requesting more: incremental while coverage is incomplete,
or nonincremental after DesktopSize. At most 64 responses share one deadline capped
at 30 seconds. Resize-only responses need another request on TigerVNC; waiting for
unsolicited pixel data would stall. Continuous updates are never enabled. Timeout
returns an error rather than a cached image labeled fresh. Neither coverage nor a
fresh response proves an application has settled.

An immutable `Capture` owns a PNG, timestamp, frame sequence, dimensions and
`Geometry { session_id, epoch }`. Its PNG excludes the cursor; a separately copied
cursor shape/hotspot describes that same snapshot. RFB does not supply its desktop
position. PNG rows use the maintained `png` encoder, filter Up and flate2 level 1,
with cooperative yields between rows. A conservative 2 MiB reservation covers
encoder state and row/chunk buffers. Output storage grows as encoded bytes arrive,
and is capped at 96 MiB of PNG data; a larger image fails with `ImageTooLarge`
without changing dimensions. Actual buffer capacity, possible old/new overlap
during growth, and cursor copies are charged. Kept captures retain that charge
after return and even after session close; enough retained images can make a later
operation fail with `ResourceLimit`. Copies explicitly made by a caller are its
responsibility. No image is written to disk or published by this crate.

`input(command, &mut outcome, deadline)` prevalidates the entire operation and sends
it once, within five seconds and the supplied/session deadlines. The caller-owned
`InputOutcome` resets to `NotStarted` when the future is created, before it is
polled. Dropping an unpolled future preserves the untouched session and cannot
reuse a previous operation's delivery result. The outcome remains observable
after dropping the future:

- `NotStarted`: no application-input write was attempted. A coordinate refresh may
  already have performed framebuffer IO.
- `Unknown`: a write was attempted; a prefix, all or none of the input may have
  reached the peer. Never infer that a failed operation is safe to replay.
- `Sent`: every intended press/release and the flush completed before the deadline.
  This is transport completion, not acknowledgement from the remote application.

Coordinate operations carry a geometry identity from the relevant session. They
refresh first and recheck epoch and bounds before writing; another session's token
is rejected. RFB cannot make this check atomic with a later server resize. Input is
balanced on successful completion; disconnect/cancellation cannot guarantee a key
or button release reached the server. An idle external viewer or human may still
operate the desktop. Sustained unsolicited server output can backpressure input;
the bounded operation fails and closes rather than claiming full-duplex delivery.

Supported operations are click, drag through 2-256 explicit points, 1-100 scroll
steps, text, and a chord of 1-8 distinct keys. Positive scroll moves down/right;
negative moves up/left. Drag has no hidden timed interpolation. Text is limited to
4 KiB UTF-8 and 4,096 emitted events, including releases (so 2,048 ordinary
characters is the event ceiling). Newline/tab use named keysyms; other controls are
rejected. Latin-1 and Unicode keysyms are sent directly, with no clipboard fallback.
Actual insertion depends on server, keyboard layout and application handling;
named modifiers and F1-F35 follow X11 keysyms.

## Verification

Public-API integration tests use real TCP and TLS peers, synthetic certificates,
an independent DES challenge vector, malformed protocol messages and observable
peer disconnects. Framebuffer tests verify both ClientInit sharing flags and
server refusal without a mode fallback, exact pixels, all ZRLE modes, independent
persistent-zlib fixtures, CopyRect overlap/coverage, cursor/resize behavior,
decompression limits, cancellation and maximum geometry allocation accounting.
Session tests additionally verify immutable PNG pixels, refresh/resize ordering,
input bytes and outcomes, cancellation and output limits. The explicitly invoked
[TigerVNC acceptance harness](tests/TIGERVNC.md) verifies the independent server
profile; ordinary tests do not silently claim that interoperability test ran.
Runner authority and RPC have their own integration coverage. CLI and product
end-to-end acceptance are separate from this crate's verification.

```sh
cargo test --manifest-path crates/Cargo.toml --profile local -p rfb-client
cargo clippy --manifest-path crates/Cargo.toml --profile local -p rfb-client --all-targets
cargo doc --manifest-path crates/Cargo.toml --profile local -p rfb-client --no-deps
cargo fmt --manifest-path crates/Cargo.toml -p rfb-client --check
```

## Protocol sources and attribution

- [RFC 6143](https://datatracker.ietf.org/doc/html/rfc6143)
- [VeNCrypt extension specification](https://github.com/rfbproto/rfbproto/blob/152107db63cd34b3536ad8ddf54a0cfc9017a9f9/rfbproto.rst)
- The VNC authentication flow is adapted from
  [vnc-rs auth.rs](https://github.com/HsuJv/vnc-rs/blob/ab684d009d767c968af2f7559576334038623124/src/client/auth.rs)
  under its MIT license, retained in [LICENSE-vnc-rs](LICENSE-vnc-rs).
  Unsafe enum conversions, unbounded error reads, the upstream task model and
  custom DES implementation are not imported. TLS uses rustls and DES uses
  RustCrypto with key-schedule zeroization enabled.

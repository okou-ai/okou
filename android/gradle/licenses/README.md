# Android license inputs

The build task reads Maven POM metadata and packaged archive notices for the
selected Android runtime variant. It uses exact module exceptions in
`policy.json` for dependencies that declare the Android SDK License. The
Python generator reads files and makes no network requests. A Gradle
offline build requires the application artifacts and POMs from a prior
resolution. For a warmed cache, run the generator for both variants with
`./gradlew --offline --configuration-cache :app:generateDebugOpenSourceLicenses :app:generateReleaseOpenSourceLicenses`
from `android/`.

Upstream projects omitted the full license for the following artifacts. The
checked-in texts are bound to their exact Maven versions in the policy.

| Local file            | Upstream text                                                                                                                                                  |
| --------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `auth0-jwtdecode.txt` | [JWTDecode.Android 2.1.0](https://github.com/auth0/JWTDecode.Android/blob/2.1.0/LICENSE)                                                                       |
| `clerk-android.txt`   | [Clerk v1.5.3](https://github.com/clerk/clerk-android/blob/v1.5.3/LICENSE) and [v1.1.3](https://github.com/clerk/clerk-android/blob/v1.1.3/LICENSE), same text |
| `colormath.txt`       | [Colormath 3.6.1](https://github.com/ajalt/colormath/blob/3.6.1/LICENSE)                                                                                       |
| `epitaph.txt`         | [epitaph v0.2.0](https://github.com/abovevacant/epitaph/blob/v0.2.0/LICENSE)                                                                                   |
| `materialkolor.txt`   | [MaterialKolor 4.1.1](https://github.com/jordond/MaterialKolor/blob/4.1.1/LICENSE)                                                                             |
| `ratex-android.txt`   | [RaTeX 0.1.16](https://github.com/erweixin/RaTeX/blob/v0.1.16/LICENSE)                                                                                        |
| `sentry.txt`          | [Sentry Java 8.69.1](https://github.com/getsentry/sentry-java/blob/8.69.1/LICENSE)                                                                             |
| `slf4j.txt`           | [SLF4J 1.7.21](https://github.com/qos-ch/slf4j/blob/v_1.7.21/LICENSE.txt)                                                                                      |
| `uuid-creator.txt`    | [UUID Creator 6.1.1](https://github.com/f4b6a3/uuid-creator/blob/uuid-creator-6.1.1/src/main/java/com/github/f4b6a3/uuid/UuidCreator.java#L1-L22)              |

The catalog also includes the [Android SDK License](https://developer.android.com/studio/terms)
dated April 28, 2026, [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt)
(`Apache-2.0.txt`, used for Maven and Rust JNI dependencies without an archive-local license
file), [SPDX CC0 1.0](https://github.com/spdx/license-list-data/blob/v3.28.0/text/CC0-1.0.txt),
and the [d3-sankey license](https://github.com/botiverse/mermaid-native/blob/v0.1.21/compatibility/d3-sankey/LICENSE)
distributed with the Mermaid Native source. The Mermaid Native AARs omit their
primary license, so the catalog uses the bundled `Mermaid-Native-LICENSE.txt`
with its upstream copyright. The other bundled notice files are next to the
Android assets or the shared Geist font. The RaTeX AAR bundles
[KaTeX fonts](https://github.com/erweixin/RaTeX/blob/v0.1.16/licenses/KaTeX-fonts-NOTICE.txt)
under the SIL Open Font License 1.1. The catalog includes both the font terms and
the upstream attribution notice from the Android license assets.

When a dependency update introduces an unapproved license, review its
distribution terms before updating the policy. For a missing attribution,
check in the license text from the matching upstream revision and record its
source. From `android/`, run `python3 scripts/generate-open-source-licenses.test.py`
and the generator for both app variants.

The [rustls platform verifier Android archive](https://github.com/rustls/rustls-platform-verifier/tree/1aa691352a5e0c215210dfc9a3c2f2078639dc91/android-release-support/maven/org/rustls/rustls-platform-verifier/0.2.0)
omits a license in its POM. The generator uses the project's
[Apache 2.0 license](https://github.com/rustls/rustls-platform-verifier/blob/main/LICENSE-APACHE)
for this exact coordinate when the declaration is absent.

The JNI library links Rust crates outside Maven. The catalog lists the direct
third-party dependencies of `okou-node-android`. Check versions against
`crates/Cargo.lock` when updating them. The dual-licensed crates use their
Apache 2.0 option. `iroh-BSD3.txt` preserves the additional
[Tailscale attribution in iroh 1.7.0](https://github.com/n0-computer/iroh/blob/21eba9a79aacee3542db5ca2e820c8414e36f26f/iroh/LICENSE-BSD3).
`tokio.txt` is the identical MIT license shipped by
[tokio 1.55.0](https://github.com/tokio-rs/tokio/blob/5fb19a83dcd29e63fbd1c185c3a478607b67bd67/tokio/LICENSE)
and [tokio-util 0.7.20](https://github.com/tokio-rs/tokio/blob/5ec9e6b8d5a7111fe9cd35a637bd8b4e4eb1e483/tokio-util/LICENSE).

The shared file index also links [ignore 0.4.35](https://crates.io/crates/ignore/0.4.35)
under its MIT option and [nucleo-matcher 0.3.1](https://crates.io/api/v1/crates/nucleo-matcher/0.3.1/download)
under MPL 2.0. Their license files come from the locked crate archives. The
matcher entry links to the exact unmodified source archive in both build
variants. When upgrading, verify the download against the Cargo lockfile
checksum. If covered files change, publish the corresponding source and
update the notice and link before distributing the app.

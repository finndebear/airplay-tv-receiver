# Third-party software

The receiver is distributed under GPL-3.0. Preserve the upstream copyright and license notices with the source and any redistributed binaries.

## Source history

The [original import](https://github.com/alexqem/airplay-tv-receiver/tree/f33bf77e212bdfad9c5c53981974cad60b0b27c3) identifies this receiver as GPL-3.0. All 15 Java files under `com.github.serezhka.jap2lib`, the ten protocol tables and `info-response.xml` in that import match the Git blob IDs in [GodMingFeng/airplay-android at 797357a](https://github.com/GodMingFeng/airplay-android/tree/797357a0370b06f7093faebf6f43853dccc5956a/app/src/main). That revision credits the Java implementation and has no separate repository license file. The [Java library at 82ddaed](https://github.com/serezhka/java-airplay-lib/tree/82ddaeda5004880f35419bbcd75704ae3343e96c/src/main) matches 19 of those 26 files, including all ten tables. These are reproducible content matches. The import did not record its checkout IDs. This fork modifies the protocol implementation, Android integration, playback and discovery.

The [Java library's MIT notice](https://github.com/serezhka/java-airplay-lib/blob/82ddaeda5004880f35419bbcd75704ae3343e96c/LICENSE) is included in the APK under `META-INF/jap2lib-LICENSE.txt`. Retain the source revision, copyright notices and license materials corresponding to every distributed APK.

## Direct runtime libraries

| Library | Project / license |
| --- | --- |
| AndroidX | [Android Open Source Project](https://source.android.com/docs/setup/about/licenses), Apache-2.0 |
| Netty | [Netty](https://netty.io/), Apache-2.0 |
| JmDNS | [JmDNS](https://github.com/jmdns/jmdns), Apache-2.0 |
| dd-plist | [dd-plist](https://github.com/3breadt/dd-plist), MIT |
| SLF4J | [QOS.ch](https://www.slf4j.org/license.html), MIT |
| Bouncy Castle | [Bouncy Castle license](https://www.bouncycastle.org/about/license/) |
| curve25519-java | [Signal](https://github.com/signalapp/curve25519-java), GPL-3.0 |

## Maintenance and distribution

Run `receiverDependencies` and `scripts/check-dependencies.py` after assembling the receiver. The CycloneDX report records the APK hash, resolved Maven versions and license names and URLs from their published POMs, including parent POMs. Review the report and the source notices above before distribution. The release checker rejects embedded native libraries. The optional OSV query covers Maven coordinates. It does not evaluate vendored source.

Review stable dependency updates and compatibility tests before merging. For the infrequently updated Curve25519 Java provider, retain the wire interoperability and persistent identity tests when evaluating a maintained implementation. Changes must support API 26, existing receiver identities and pairing with real senders.

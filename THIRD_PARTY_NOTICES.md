# Third-party software

The receiver is distributed under GPL-3.0. Preserve the upstream copyright and license notices with the source and any redistributed binaries.

## Source history

The Android receiver, embedded Java protocol implementation under `com.github.serezhka.jap2lib`, and the protocol tables originate in the [first import of alexqem/airplay-tv-receiver](https://github.com/alexqem/airplay-tv-receiver/tree/f33bf77e212bdfad9c5c53981974cad60b0b27c3). The upstream README credits [GodMingFeng/airplay-android](https://github.com/GodMingFeng/airplay-android) and [serezhka/java-airplay-lib](https://github.com/serezhka/java-airplay-lib). That import has no recorded commit IDs for the earlier copies. The tree in this repository includes changes to networking, playback, discovery and Android integration. Use the exact source revision corresponding to each APK.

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
| libvlc-all (DLNA builds) | [VideoLAN](https://code.videolan.org/videolan/vlc-android), LGPL-2.1 per artifact POM. Includes native code and dependencies with their own notices. |

## Maintenance and distribution

Run `receiverDependencies` and `scripts/check-dependencies.py` with the matching build variant. The inventory includes resolved Maven versions and SHA-256 for each packaged native file. Check [VideoLAN bulletins](https://www.videolan.org/security/) against the embedded VLC core version independently of the Android binding version. [The 3.7.8 artifact directory](https://repo.maven.apache.org/maven2/org/videolan/android/libvlc-all/3.7.8/) does not supply a component-level native SBOM. For redistribution, obtain the corresponding native sources, build instructions, licensing information and component versions from the provider. Check those versions separately. A Maven scan covers only the coordinates it queries.

Review stable dependency updates and compatibility tests before merging. For the infrequently updated Curve25519 Java provider, retain the wire interoperability and persistent identity tests when evaluating a maintained implementation. Changes must support API 26, existing receiver identities and pairing with real senders.

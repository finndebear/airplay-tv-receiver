# The optional renderer is unreachable in the AirPlay-only build.
-dontwarn org.videolan.libvlc.**
-checkdiscard class com.airplay.android.dlna.DlnaPlayerActivity
-checkdiscard class com.airplay.android.dlna.DlnaRenderer

# Resources use absolute classpath names; preserve lookup anchors through repackaging.
-keepnames class com.github.serezhka.jap2lib.OmgHaxConst
-keepnames class com.github.serezhka.jap2lib.Pairing
# Curve25519 BEST discovers providers by their class name.
-keep class org.whispersystems.curve25519.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.apache.logging.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
-assumenosideeffects interface org.slf4j.Logger {
    public void trace(...);
    public void debug(...);
    public void info(...);
}
# Optional JVM integrations never used by this Android receiver.
-dontwarn org.apache.log4j.**
-dontwarn org.jetbrains.annotations.Async$*
-dontwarn reactor.blockhound.**
-dontwarn sun.security.x509.X509Key
# ServerBootstrap.channel(Class) instantiates this constructor reflectively.
-keep,allowobfuscation class io.netty.channel.socket.nio.NioServerSocketChannel { public <init>(); }
-keep,allowobfuscation class io.netty.channel.socket.nio.NioSocketChannel { public <init>(); }
# Netty accesses volatile fields by name through AtomicFieldUpdater on Android.
-keepclassmembers class io.netty.** { volatile <fields>; }
# LeakDetector resolves these exclusion method names reflectively.
-keepclassmembers class io.netty.buffer.AbstractByteBufAllocator { *; }
-keepclassmembers class io.netty.buffer.AbstractReferenceCountedByteBuf { *; }
-keepclassmembers class io.netty.buffer.SimpleLeakAwareByteBuf { *; }
-keepclassmembers class io.netty.buffer.AdvancedLeakAwareByteBuf { *; }
-keepclassmembers class io.netty.util.ReferenceCountUtil { *; }
# ChannelHandlerMask looks up event methods by their public API names.
-keepclassmembers class * implements io.netty.channel.ChannelHandler { public <methods>; }
# TypeParameterMatcher needs generic I/O types on codec and handler hierarchies.
-keepattributes Signature,InnerClasses,EnclosingMethod
-keep,allowshrinking,allowobfuscation class io.netty.handler.codec.** { *; }
-keep,allowobfuscation class io.netty.channel.SimpleChannelInboundHandler { *; }
-keep,allowobfuscation class io.netty.channel.ChannelInitializer { *; }
# Netty uses @Sharable and @Skip at runtime, including on ChannelInitializer.
-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,AnnotationDefault
-keep @interface io.netty.channel.ChannelHandler$Sharable
-keep @interface io.netty.channel.ChannelHandlerMask$Skip
# libVLC's JNI locates Java callback classes, constructors and fields by name.
# Its AAR does not supply consumer keep rules; these names must survive release shrinking.
-keep class org.videolan.libvlc.* { *; }
-keep class org.videolan.libvlc.interfaces.** { *; }
-keepclasseswithmembers class org.videolan.libvlc.** { native <methods>; }
-keep,allowshrinking,allowobfuscation class com.airplay.android.server.RtspControlServer$RtspHandler { *; }

# Netty 4.2 has optional desktop-JVM integrations, guarded by its Android checks.
# Android does not expose JFR, the Java module system or the foreign-memory API.
-assumevalues class io.netty.util.internal.PlatformDependent {
    public static boolean isJfrEnabled() return false;
}
-dontwarn java.lang.Module
-dontwarn java.lang.ProcessHandle
-dontwarn java.lang.foreign.**
-dontwarn java.lang.management.**
-dontwarn jdk.jfr.**
# SLF4J 2 discovers this release backend through ServiceLoader.
-keep class org.slf4j.jul.JULServiceProvider { public <init>(); }
# Netty isolates signature-polymorphic VarHandle calls for older ART verifiers.
# Inlining/merging them into unrelated utility classes causes VerifyError on Fire OS.
# Preserve that boundary while still allowing unused classes to be removed.
-keep,allowshrinking,allowobfuscation class io.netty.buffer.VarHandleByteBufferAccess { *; }
-keep,allowshrinking,allowobfuscation class io.netty.util.internal.VarHandleFactory { *; }
# The Netty allocator locates this Java-8/Android memory-fence fallback by name.
-keepclassmembers class io.netty.util.concurrent.ConcurrentSkipListIntObjMultimap {
    private static void acquireFenceFallback();
}

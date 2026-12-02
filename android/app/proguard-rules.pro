# SPDX-License-Identifier: MIT
#
# R8 keep rules for the demo app.
#
# `NativeWire` and `NativeWal` are Kotlin `object`s in :core whose private
# `external fun`s are the JNI surface of `libpdsh_jni.so`. The Rust crate exports
# the symbols `Java_com_phonedsh_wire_<Class>_<method>` (see
# `shell/crates/pdsh-jni/src/lib.rs`), so both the class name and every native
# method name are part of the ABI. R8 cannot see that dependency: there is no
# Java call site that names the symbol, only `System.loadLibrary` at runtime.
# Without these rules release builds fail with UnsatisfiedLinkError on the first
# native call.
#
# The rules are deliberately `-keepclasseswithmembernames`, not `-keep class *`
# and not even `-keep class com.phonedsh.wire.NativeWire`: only the classes that
# actually declare native methods are pinned, and only their names are kept.
# The rest of :core, :engine and :app still shrink and obfuscate normally, so R8
# keeps earning its place in the release build.
#
# `native <methods>` matches every native method of the class. The rule keeps the
# names of the methods R8 retains; `-keepclasseswithmembernames` still permits
# shrinking, so an entry point with no surviving Java call site may be removed
# (harmless: nothing can invoke it, so no JNI lookup happens). Use
# `-keepclasseswithmembers` instead if every Rust export must remain in the dex
# even when unreachable.

-keepclasseswithmembernames class com.phonedsh.wire.NativeWire {
    native <methods>;
}

-keepclasseswithmembernames class com.phonedsh.wire.NativeWal {
    native <methods>;
}

# Ktor 3.x ships `io.ktor.util.debug.IntellijIdeaDebugDetector`, whose lazy
# initialiser probes the desktop JVM's java.lang.management MXBeans. Android has
# no java.lang.management package, so R8 reports them as missing. The detector is
# never invoked on Android (it is a JVM debugger check, not an app code path), so
# suppress only the two warnings R8 names in
# build/outputs/mapping/release/missing_rules.txt; do not keep the class.
-dontwarn java.lang.management.ManagementFactory
-dontwarn java.lang.management.RuntimeMXBean

# JSch (native SSH/SCP) instantiates its algorithm classes by name from its
# configuration table (`Class.forName`), including the Bouncy Castle-backed
# `com.jcraft.jsch.bc.*` selected in SshTransport, so R8 cannot see them. Its
# optional logging bridges reference libraries this app does not ship.
-keep class com.jcraft.jsch.** { *; }
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.newsclub.net.unix.**
-dontwarn com.sun.jna.**
-dontwarn org.ietf.jgss.**

# The loopback Netty listener is cleartext HTTP/1.1 on Java NIO. Its optional
# native TLS/PEM loaders, Log4j backend and BlockHound agent are not installed.
# Keep these rules in lockstep with `android/lib/src/main/consumer-rules.pro`
# so external `com.phonedsh:lib` AAR consumers inherit them under R8.
-dontwarn io.netty.internal.tcnative.AsyncSSLPrivateKeyMethod
-dontwarn io.netty.internal.tcnative.AsyncTask
-dontwarn io.netty.internal.tcnative.Buffer
-dontwarn io.netty.internal.tcnative.CertificateCallback
-dontwarn io.netty.internal.tcnative.CertificateCompressionAlgo
-dontwarn io.netty.internal.tcnative.CertificateVerifier
-dontwarn io.netty.internal.tcnative.Library
-dontwarn io.netty.internal.tcnative.SSL
-dontwarn io.netty.internal.tcnative.SSLContext
-dontwarn io.netty.internal.tcnative.SSLPrivateKeyMethod
-dontwarn io.netty.internal.tcnative.SSLSessionCache
-dontwarn io.netty.internal.tcnative.SessionTicketKey
-dontwarn io.netty.internal.tcnative.SniHostNameMatcher
-dontwarn org.apache.log4j.Level
-dontwarn org.apache.log4j.Logger
-dontwarn org.apache.log4j.Priority
-dontwarn org.bouncycastle.openssl.PEMDecryptorProvider
-dontwarn org.bouncycastle.openssl.PEMEncryptedKeyPair
-dontwarn org.bouncycastle.openssl.PEMKeyPair
-dontwarn org.bouncycastle.openssl.PEMParser
-dontwarn org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
-dontwarn org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8DecryptorProviderBuilder
-dontwarn org.bouncycastle.openssl.jcajce.JcePEMDecryptorProviderBuilder
-dontwarn org.bouncycastle.operator.InputDecryptorProvider
-dontwarn org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo
-dontwarn org.conscrypt.BufferAllocator
-dontwarn org.conscrypt.Conscrypt
-dontwarn org.conscrypt.HandshakeListener
-dontwarn reactor.blockhound.integration.BlockHoundIntegration

# Ktor gives this class to Netty's ReflectiveChannelFactory for the Android
# Java NIO listener; the constructor is looked up only after the APK starts.
-keepclassmembers class io.netty.channel.socket.nio.NioServerSocketChannel {
    public <init>();
}

# ResourceLeakDetector.addExclusions resolves these declared method names at
# class initialization, even in an APK that never enables leak tracing.
-keepclassmembers class io.netty.buffer.AbstractByteBufAllocator {
    *** toLeakAwareBuffer(...);
}
-keepclassmembers class io.netty.buffer.AdvancedLeakAwareByteBuf {
    *** touch(...);
    *** recordLeakNonRefCountingOperation(...);
}
-keepclassmembers class io.netty.util.ReferenceCountUtil {
    *** touch(...);
}

# Netty checks this runtime annotation before installing the shared Ktor
# handler on a second client connection (the WebView follows the ready probe).
-keepattributes RuntimeVisibleAnnotations
-keep,allowobfuscation @interface io.netty.channel.ChannelHandler$Sharable
-keep,allowobfuscation class io.netty.channel.ChannelInitializer
-keep,allowshrinking,allowobfuscation @io.netty.channel.ChannelHandler$Sharable class *

# The WebSocket upgrade installs NettyDirectEncoder. MessageToByteEncoder's
# no-arg constructor discovers its "I" argument from this superclass signature.
# R8 must retain the hierarchy as well as the concrete HttpContent argument.
-keepattributes Signature
-keep,allowobfuscation class io.netty.handler.codec.MessageToByteEncoder
-keep,allowobfuscation class io.ktor.server.netty.NettyDirectEncoder
-keep,allowobfuscation interface io.netty.handler.codec.http.HttpContent

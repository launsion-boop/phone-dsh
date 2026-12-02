// Regression test for BUG-AND-407: :lib's consumer-rules.pro must carry the
// Ktor/Netty R8 keep and dontwarn rules needed by AAR consumers.
// SPDX-License-Identifier: MIT
package com.phonedsh

import com.phonedsh.ui.SpecFixtures
import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsumerProguardRulesTest {
    @Test
    fun `lib consumer-rules includes every Ktor and Netty R8 rule from app proguard-rules`() {
        val repoRoot = SpecFixtures.repoRoot
        val consumerRules = String(
            Files.readAllBytes(repoRoot.resolve("android/lib/src/main/consumer-rules.pro")),
            Charsets.UTF_8,
        )
        val appRules = String(
            Files.readAllBytes(repoRoot.resolve("android/app/proguard-rules.pro")),
            Charsets.UTF_8,
        )

        val requiredKeepSnippets = listOf(
            "-keepclassmembers class io.netty.channel.socket.nio.NioServerSocketChannel",
            "-keepclassmembers class io.netty.buffer.AbstractByteBufAllocator",
            "-keepclassmembers class io.netty.buffer.AdvancedLeakAwareByteBuf",
            "-keepclassmembers class io.netty.util.ReferenceCountUtil",
            "-keepattributes RuntimeVisibleAnnotations",
            "-keep,allowobfuscation @interface io.netty.channel.ChannelHandler\$Sharable",
            "-keep,allowobfuscation class io.netty.channel.ChannelInitializer",
            "-keep,allowshrinking,allowobfuscation @io.netty.channel.ChannelHandler\$Sharable class *",
            "-keepattributes Signature",
            "-keep,allowobfuscation class io.netty.handler.codec.MessageToByteEncoder",
            "-keep,allowobfuscation class io.ktor.server.netty.NettyDirectEncoder",
            "-keep,allowobfuscation interface io.netty.handler.codec.http.HttpContent",
        )
        for (snippet in requiredKeepSnippets) {
            assertTrue("consumer-rules.pro missing keep rule: $snippet", consumerRules.contains(snippet))
        }

        val nettyDontWarnPrefixes = listOf(
            "-dontwarn io.netty.",
            "-dontwarn org.apache.log4j.",
            "-dontwarn org.bouncycastle.",
            "-dontwarn org.conscrypt.",
            "-dontwarn reactor.blockhound.",
        )
        val appNettyDontWarns = appRules.lineSequence()
            .map { it.trim() }
            .filter { line -> nettyDontWarnPrefixes.any { prefix -> line.startsWith(prefix) } }
            .toList()
        assertTrue("expected Netty dontwarn rules in app proguard-rules.pro", appNettyDontWarns.isNotEmpty())
        val consumerLines = consumerRules.lineSequence().map { it.trim() }.toSet()
        for (rule in appNettyDontWarns) {
            assertTrue("consumer-rules.pro missing dontwarn rule: $rule", rule in consumerLines)
        }
    }
}

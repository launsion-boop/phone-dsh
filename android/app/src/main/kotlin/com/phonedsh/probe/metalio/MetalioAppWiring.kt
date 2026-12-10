// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import com.phonedsh.bot.metalio.MetalioAppToolHost
import com.phonedsh.bot.metalio.MetalioBuildInfo
import com.phonedsh.bot.metalio.MetalioBuildOutcome
import com.phonedsh.bot.metalio.MetalioCachedBuild
import com.phonedsh.bot.metalio.MetalioConnectOutcome
import com.phonedsh.bot.metalio.MetalioInstallOutcome
import com.phonedsh.bot.metalio.MetalioListOutcome
import com.phonedsh.bot.metalio.MetalioRemoveOutcome
import com.phonedsh.probe.blelink.AndroidDeviceBotRegistry

/**
 * Wires `:bot`'s [MetalioAppToolHost] to Android's [AndroidFirmwareBuilder] (offline LLVM WASI
 * RISC-V ilp32f ELF compiler) and [MetalioTransferController] (supporting BOTH `open-device-v1`
 * SPKI-pinned LAN HTTPS + MCP / binary upload and stock v2.0.89 Wi-Fi / AP uploader).
 */
object MetalioAppWiring {
    private val cacheLock = Any()
    private val builds = LinkedHashMap<String, BuiltMetalioApp>()

    private fun storeBuild(app: BuiltMetalioApp) {
        synchronized(cacheLock) {
            builds[app.elfSha256] = app
            while (builds.size > 16) {
                val oldest = builds.keys.firstOrNull() ?: break
                builds.remove(oldest)
            }
        }
    }

    private fun lookupBuild(elfSha256: String): BuiltMetalioApp? =
        synchronized(cacheLock) { builds[elfSha256] }

    fun makeHost(
        deviceBotRegistry: AndroidDeviceBotRegistry?,
        controller: MetalioTransferController,
    ): MetalioAppToolHost = MetalioAppToolHost(
        deviceKey = { botId ->
            deviceBotRegistry?.metalioKey(botId)
        },
        connectDevice = { req ->
            val outcome = controller.connect(req.host)
            outcome.fold(
                onSuccess = { MetalioConnectOutcome.Connected(it) },
                onFailure = { MetalioConnectOutcome.Failed("connect_failed", it.message ?: it.toString()) },
            )
        },
        buildApp = { req ->
            when (val out = controller.firmwareBuilder.buildMetalioApp(req.source, req.iconPbm)) {
                is MetalioAppBuildOutcome.Success -> with(out) {
                    storeBuild(app)
                    MetalioBuildOutcome.Built(
                        MetalioBuildInfo(
                            elfSha256 = app.elfSha256,
                            bytes = app.elfData.size,
                            compileMs = app.compileMs,
                            linkMs = app.linkMs,
                            totalMs = app.totalMs,
                        ),
                    )
                }
                MetalioAppBuildOutcome.Busy -> MetalioBuildOutcome.Busy
                is MetalioAppBuildOutcome.Failure -> MetalioBuildOutcome.Failed(out.code, out.message)
            }
        },
        listApps = {
            controller.listApps().fold(
                onSuccess = { MetalioListOutcome.Loaded(it) },
                onFailure = { err ->
                    if (err.message == "not_connected") MetalioListOutcome.NotConnected
                    else MetalioListOutcome.Failed("connect_failed", err.message ?: err.toString())
                },
            )
        },
        lookupBuild = { sha ->
            lookupBuild(sha)?.let { MetalioCachedBuild(elfSha256 = sha, bytes = it.elfData.size) }
        },
        connectedHost = {
            controller.activeHost?.takeIf { it.isNotEmpty() }
                ?: controller.lastHost.takeIf { it.isNotEmpty() }
        },
        installApp = { req ->
            val cached = lookupBuild(req.elfSha256) ?: return@MetalioAppToolHost MetalioInstallOutcome.NoBuild
            controller.installApp(cached.elfData, req.elfSha256, cached.iconXzic, req).fold(
                onSuccess = { (host, elapsedMs) ->
                    MetalioInstallOutcome.Installed(
                        host = host,
                        name = req.name,
                        appId = req.appId,
                        bytes = cached.elfData.size,
                        elapsedMs = elapsedMs,
                    )
                },
                onFailure = { err ->
                    if (err.message == "not_connected") MetalioInstallOutcome.NotConnected
                    else MetalioInstallOutcome.Failed("install_failed", err.message ?: err.toString())
                },
            )
        },
        removeApp = { req ->
            controller.removeApp(req.name).fold(
                onSuccess = { (host, deleted) ->
                    MetalioRemoveOutcome.Removed(host = host, name = req.name, deletedCount = deleted)
                },
                onFailure = { err ->
                    if (err.message == "not_connected") MetalioRemoveOutcome.NotConnected
                    else MetalioRemoveOutcome.Failed("remove_failed", err.message ?: err.toString())
                },
            )
        },
    )
}

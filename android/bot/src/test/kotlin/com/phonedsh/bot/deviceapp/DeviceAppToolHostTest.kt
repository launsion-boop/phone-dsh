// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.authz.BotApprovalOutcome
import com.phonedsh.bot.authz.BotToolEffect
import com.phonedsh.bot.gateway.BotGatewayPrincipal
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.wake.BotTurnAuthority
import com.phonedsh.bot.wake.BotTurnOriginKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAppToolHostTest {
    private val mainPrincipal = BotGatewayPrincipal(
        botId = "bot-passport",
        sessionId = "sess-1",
        kind = BotSessionKind.CHAT,
        expiresAt = 9_999_999_999L,
        incarnation = "inc-1",
    )
    private val verifierPrincipal = BotGatewayPrincipal(
        botId = "bot-passport",
        sessionId = "sess-v",
        kind = BotSessionKind.VERIFIER,
        expiresAt = 9_999_999_999L,
        incarnation = "inc-1",
    )
    private val authority = BotTurnAuthority(
        rpcId = "rpc-1",
        turnId = "turn-1",
        sessionId = "sess-1",
        origin = BotTurnOriginKind.USER,
        isUserTurn = true,
    )

    private fun validStageArgs(): JsonObject = JsonObject(
        linkedMapOf(
            "files" to JsonArray(
                listOf(
                    JsonObject(
                        linkedMapOf(
                            "path" to JsonString("app.json"),
                            "content" to JsonString("""{"name":"timer","title":"番茄钟","version":1,"perms":["audio"]}"""),
                        ),
                    ),
                    JsonObject(
                        linkedMapOf(
                            "path" to JsonString("main.py"),
                            "content" to JsonString("import keys, audio\nkeys.get(1)\n"),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun unboundBotAndVerifierAreRefusedBeforeRadio() = runBlocking {
        var installerCalls = 0
        var approvalCalls = 0
        val host = DeviceAppToolHost(
            deviceKey = { if (it == "bot-passport") "dev-1" else null },
            installer = { installerCalls++; DeviceAppInstallOutcome.Installed(it.digest) },
            audit = {},
        )
        assertFalse(host.isBound("bot-unbound"))
        assertTrue(host.isBound("bot-passport"))

        val unbound = BotGatewayPrincipal("bot-unbound", "s1", BotSessionKind.CHAT, expiresAt = 9_999_999_999L, incarnation = "inc-1")
        assertTrue(host.stage(validStageArgs(), unbound).isError)
        assertTrue(host.list(JsonObject(emptyMap()), unbound).isError)
        assertTrue(
            host.install(JsonObject(linkedMapOf("digest" to JsonString("a".repeat(64)))), unbound, authority) {
                approvalCalls++
                BotApprovalOutcome(ok = true, allowed = true, approvalId = "ap-1")
            }.isError,
        )
        assertTrue(
            host.remove(JsonObject(linkedMapOf("name" to JsonString("timer"))), verifierPrincipal, authority) {
                approvalCalls++
                BotApprovalOutcome(ok = true, allowed = true, approvalId = "ap-1")
            }.isError,
        )
        assertEquals(0, installerCalls)
        assertEquals(0, approvalCalls)
    }

    @Test
    fun stageInstallRequiresOnceOnlyApprovalNeverShowsDigestAndAudits() = runBlocking {
        val effects = ArrayList<BotToolEffect>()
        val audits = ArrayList<DeviceAppInstallAudit>()
        var installedReq: DeviceAppInstallRequest? = null
        var ranApp: String? = null
        val host = DeviceAppToolHost(
            deviceKey = { "dev-1" },
            installer = { req ->
                installedReq = req
                DeviceAppInstallOutcome.Installed(req.digest)
            },
            audit = { audits.add(it) },
            deviceName = { "AI Passport" },
            existingApp = { _, name -> if (name == "timer") "旧番茄钟" else null },
            runApp = { _, name -> ranApp = name; null },
        )

        val staged = host.stage(validStageArgs(), mainPrincipal)
        assertFalse(staged.isError)
        val digest = ((staged.structuredContent as JsonObject)["digest"] as JsonString).value
        assertEquals(64, digest.length)

        // Declined approval sends nothing to radio.
        val declined = host.install(JsonObject(linkedMapOf("digest" to JsonString(digest))), mainPrincipal, authority) {
            effects.add(it)
            BotApprovalOutcome(ok = true, allowed = false, message = "用户拒绝")
        }
        assertTrue(declined.isError)
        assertNull(installedReq)
        assertEquals(1, effects.size)
        // Once-only approval: grantResource MUST be null; visible text MUST NOT contain raw digest or deviceKey.
        assertNull(effects[0].grantResource)
        assertTrue(effects[0].resource.contains(digest))
        assertFalse(effects[0].label.contains(digest))
        assertFalse(effects[0].detail.contains(digest))
        assertFalse(effects[0].detail.contains("dev-1"))
        assertTrue(effects[0].detail.contains("旧番茄钟"))

        // Approved install runs installer, writes audit, and opens app.
        val ok = host.install(JsonObject(linkedMapOf("digest" to JsonString(digest))), mainPrincipal, authority) {
            BotApprovalOutcome(ok = true, allowed = true, approvalId = "ap-42")
        }
        assertFalse(ok.isError)
        assertNotNull(installedReq)
        assertEquals("timer", ranApp)
        assertEquals(1, audits.size)
        assertEquals("ap-42", audits[0].author.approvalID)
        val body = ok.structuredContent as JsonObject
        assertEquals(JsonBool(true), body["ok"])
        assertEquals(JsonBool(true), body["opened"])
        assertEquals(JsonBool(true), body["audit_recorded"])
    }

    @Test
    fun busyLockBlocksConcurrentOperationsAndRemoveValidatesName() = runBlocking {
        val approvalGate = CompletableDeferred<BotApprovalOutcome>()
        val enteredApproval = CompletableDeferred<Unit>()
        var removeCount = 0
        val host = DeviceAppToolHost(
            deviceKey = { "dev-1" },
            installer = { DeviceAppInstallOutcome.Installed(it.digest) },
            audit = {},
            remover = { removeCount++; DeviceAppRemoveOutcome.Removed(wasRunning = true) },
        )

        // Rejects path traversal / uppercase / extra keys before any approval.
        assertTrue(host.remove(JsonObject(linkedMapOf("name" to JsonString("../etc"))), mainPrincipal, authority) {
            error("approval must not run for invalid name")
        }.isError)
        assertTrue(host.remove(JsonObject(linkedMapOf("name" to JsonString("Timer"))), mainPrincipal, authority) {
            error("approval must not run for uppercase name")
        }.isError)

        val staged = host.stage(validStageArgs(), mainPrincipal)
        val digest = ((staged.structuredContent as JsonObject)["digest"] as JsonString).value

        val firstInstall = async {
            host.install(JsonObject(linkedMapOf("digest" to JsonString(digest))), mainPrincipal, authority) {
                enteredApproval.complete(Unit)
                approvalGate.await()
            }
        }
        enteredApproval.await()

        // While waiting for approval on dev-1, DeviceAppList and another install return busy.
        val listBusy = host.list(JsonObject(emptyMap()), mainPrincipal)
        assertTrue(listBusy.isError)
        val sameDigestBusy = host.install(JsonObject(linkedMapOf("digest" to JsonString(digest))), mainPrincipal, authority) {
            error("second card must not appear")
        }
        assertTrue(sameDigestBusy.isError)
        val errObj = (sameDigestBusy.structuredContent as JsonObject)["error"] as JsonObject
        assertEquals("same_digest_awaiting_approval", (errObj["reason"] as JsonString).value)

        approvalGate.complete(BotApprovalOutcome(ok = true, allowed = false))
        firstInstall.await()

        // After lock releases, DeviceAppRemove succeeds cleanly.
        val removed = host.remove(JsonObject(linkedMapOf("name" to JsonString("timer"))), mainPrincipal, authority) { eff ->
            assertNull(eff.grantResource)
            BotApprovalOutcome(ok = true, allowed = true, approvalId = "ap-rm-1")
        }
        assertFalse(removed.isError)
        assertEquals(1, removeCount)
    }

    @Test
    fun pageModelRespectsDisconnectedDegradedTitlesAndDeleteConfirmation() = runBlocking {
        var connected = false
        var infoCalls = 0
        var stopCalls = 0
        var removeCalls = 0
        var stopError: String? = null
        var nextReply: JsonValue = JsonValue.parse(
            """{"free_bytes":2097152,"apps":[{"name":"clock","title":"时钟","version":1,"digest":"abcd","running":true},{"name":"clock2","title":"时钟","version":2,"digest":"ef01","running":false}]}""",
        )

        val model = DeviceAppsPageModel(
            DeviceAppsLink(
                connected = { connected },
                info = { infoCalls++; DeviceAppsInfoResult.Reply(nextReply) },
                run = { null },
                stop = { stopCalls++; stopError },
                remove = { removeCalls++; null },
            ),
        )

        // Disconnected: zero app.info calls.
        model.refresh()
        assertEquals(DeviceAppsPageModel.Phase.NotConnected, model.phase)
        assertEquals(0, infoCalls)

        // Connected: loads apps, disambiguates duplicate titles.
        connected = true
        model.refresh()
        assertEquals(DeviceAppsPageModel.Phase.Ready, model.phase)
        assertEquals(1, infoCalls)
        assertEquals("设备剩余空间约 2.0 MB", model.freeSpace)
        assertEquals("clock", model.runningRow?.id)
        assertEquals("版本 1（clock）", model.runningRow?.detail)
        assertEquals(1, model.listRows.size)
        assertEquals("版本 2（clock2）", model.listRows.single().detail)

        // Degraded low-memory reply keeps previously known titles.
        nextReply = JsonValue.parse(
            """{"free_bytes":1048576,"apps":[{"name":"clock","title":"clock","version":0,"digest":"","running":true}]}""",
        )
        model.refresh()
        assertEquals("时钟", model.runningRow?.title)

        // Deleting a running app whose stop fails must NEVER call remove!
        stopError = "stop_failed"
        model.requestDelete(model.runningRow!!)
        model.confirmDelete()
        assertEquals(1, stopCalls)
        assertEquals(0, removeCalls)
        assertTrue(model.banner?.isError == true)

        // When stop succeeds, remove runs once.
        stopError = null
        model.requestDelete(model.runningRow!!)
        model.confirmDelete()
        assertEquals(2, stopCalls)
        assertEquals(1, removeCalls)
        assertFalse(model.banner?.isError == true)
    }
}

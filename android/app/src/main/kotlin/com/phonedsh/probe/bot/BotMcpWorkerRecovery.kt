// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

/**
 * What foreground recovery does with the live WebView Worker after the Bot MCP
 * listener was probed (`spec/bot/v1/mcp-endpoint.md` §10).
 *
 * The Worker reads `PDSH_PHONE_MCP_URL` once per page load, so when the
 * listener came back on a different origin the running Worker still points at
 * the dead one and every Bot MCP tool fails until the page reloads.
 */
internal enum class BotMcpWorkerRecovery {
    /** Nothing to do: the Worker already holds the live origin, or no page holds a stale one. */
    NONE,

    /** The engine is live with a stale origin and no turn is running: restart it now. */
    RESTART_ENGINE,

    /** An engine with a stale origin holds at least one live turn: restart once they all settle. */
    RESTART_WHEN_IDLE,
    ;

    companion object {
        /**
         * @param workerOrigin origin injected into the last Worker page load:
         *   `null` before the first boot, `""` when that boot had no live endpoint.
         * @param liveOrigin origin of the listener after the probe, `null` when
         *   recovery failed (there is nothing better to point the Worker at).
         * @param engineLive the engine is starting or running; a stopped or failed
         *   engine re-reads the provider on its next boot, so it needs no restart.
         * @param turnRunning a turn is in flight — the main chat turn or any live
         *   Bot session turn on the shared transport; restarting now would cut it.
         */
        fun decide(
            workerOrigin: String?,
            liveOrigin: String?,
            engineLive: Boolean,
            turnRunning: Boolean,
        ): BotMcpWorkerRecovery = when {
            workerOrigin == null || liveOrigin == null -> NONE
            workerOrigin == liveOrigin -> NONE
            !engineLive -> NONE
            turnRunning -> RESTART_WHEN_IDLE
            else -> RESTART_ENGINE
        }
    }
}

// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.phonedsh.bot.proactive.ProactiveCandidate
import com.phonedsh.bot.proactive.ProactiveDecision
import com.phonedsh.bot.proactive.ProactiveDeliveryException
import com.phonedsh.bot.proactive.ProactiveDeliveryRequirements
import com.phonedsh.bot.proactive.ProactiveDeliveryResult
import com.phonedsh.bot.proactive.ProactiveDelivering
import com.phonedsh.bot.proactive.ProactiveEngine
import com.phonedsh.bot.proactive.ProactiveNotification
import com.phonedsh.bot.proactive.ProactiveTurnReply
import com.phonedsh.probe.R

/**
 * The §3.0 visibility gate inputs (PC-20261215-bot-reply-notifications):
 * the Activity is RESUMED (so the App is foreground) and the Bot chat page of
 * [openBotId] is the thing on screen. Written by `MainActivity` / `HostShell`,
 * read by [BotReplyNotifier].
 */
object BotReplyVisibility {
    @Volatile
    var activityResumed: Boolean = false

    /** The Bot whose chat page is currently showing, or null (other tab/page/Me/probe). */
    @Volatile
    var openBotId: String? = null

    fun isViewing(botId: String): Boolean = activityResumed && openBotId == botId
}

/**
 * Turn-reply source: turns a [BotTurnReply] into a `task-done` candidate and
 * runs it through the production [ProactiveEngine]. When the user is viewing
 * that Bot's chat no candidate is built and nothing is recorded.
 */
internal class BotReplyNotifier(
    private val engine: ProactiveEngine,
    private val botName: (String) -> String?,
    private val isViewing: (String) -> Boolean = BotReplyVisibility::isViewing,
) {
    fun onTurnReply(reply: BotTurnReply): ProactiveDecision? {
        if (isViewing(reply.botId)) return null
        val candidate: ProactiveCandidate = ProactiveTurnReply.candidate(
            botId = reply.botId,
            botName = botName(reply.botId),
            sessionId = reply.sessionId,
            turn = reply.turn,
            text = reply.text,
            rowSeq = reply.rowSeq,
            createdAt = reply.at,
        ) ?: return null
        return engine.consider(candidate)
    }
}

/** `NotificationManagerCompat` deliverer; the tap opens the App at the notification's deep link. */
internal class AndroidProactiveNotificationDelivery(
    private val context: Context,
) : ProactiveDelivering {
    @SuppressLint("MissingPermission")
    override fun deliver(notification: ProactiveNotification): ProactiveDeliveryResult {
        ProactiveDeliveryRequirements.rejection(notification)?.let { throw ProactiveDeliveryException(it) }
        val deepLink = checkNotNull(notification.deepLink)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw ProactiveDeliveryException("notificationPermissionDenied")
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            throw ProactiveDeliveryException("notificationsDisabled")
        }
        val system = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: throw ProactiveDeliveryException("notificationServiceUnavailable")
        if (system.getNotificationChannel(CHANNEL_ID) == null) {
            system.createNotificationChannel(NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.pdsh_bot_reply_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ))
        }
        val id = notification.dedupeKey.hashCode()
        val open = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink), context, com.phonedsh.probe.MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            context, id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val built = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(id, built)
        } catch (error: SecurityException) {
            throw ProactiveDeliveryException("notificationPermissionDenied")
        }
        return ProactiveDeliveryResult(delivered = true, channel = notification.channel)
    }

    companion object {
        const val CHANNEL_ID: String = "bot-replies"
    }
}

// phone-dsh — :app / com.phonedsh.probe.phonetools: clipboard.read/write and notify.local.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe.phonetools

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.dsh.host.PhoneToolPayload
import com.phonedsh.ui.page.PhoneCapability
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Injectable clipboard backend for pure-JVM and Robolectric tests. */
internal interface ClipboardBackend {
    fun readPlainText(): String?
    fun writePlainText(text: String)
}

/** Injectable notification backend for pure-JVM and Robolectric tests. */
internal fun interface LocalNotificationBackend {
    fun notify(id: Int, channelId: String, title: String, body: String, deepLink: String?)
}

/** Provides `clipboard.read`, `clipboard.write`, and `notify.local`. */
internal class AndroidClipboardAndNotifyProvider(
    private val clipboard: ClipboardBackend,
    private val notifications: LocalNotificationBackend,
    private val clipboardDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    suspend fun clipboardRead(): PhoneToolPayload {
        val rawText = withContext(clipboardDispatcher) {
            clipboard.readPlainText()
        }
        if (rawText.isNullOrEmpty()) {
            throw PhoneToolException(PhoneToolError.NoData("剪贴板没有文本"))
        }
        val truncated = PhoneToolEnvelope.truncateUtf8ByCodePoint(rawText, MAX_CLIPBOARD_BYTES)
        val data = JSONObject()
            .put("text", truncated.text)
            .put("hasString", true)
            .put("originalBytes", truncated.originalBytes)
            .put("returnedBytes", truncated.returnedBytes)
        return PhoneToolPayload(
            data = data,
            truncated = truncated.truncated,
        )
    }

    suspend fun clipboardWrite(args: JSONObject): PhoneToolPayload {
        PhoneToolEnvelope.requireConfirmation(args)
        val text = PhoneToolEnvelope.text(args, "text", required = true, limit = MAX_CLIPBOARD_BYTES)
            ?: throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 text"))
        val utf8Bytes = PhoneToolEnvelope.utf8ByteSize(text)
        if (utf8Bytes > MAX_CLIPBOARD_BYTES) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("text 超过 8 KiB"))
        }
        withContext(clipboardDispatcher) {
            clipboard.writePlainText(text)
        }
        val data = JSONObject()
            .put("status", "written")
            .put("characters", text.length)
            .put("bytes", utf8Bytes)
        return PhoneToolPayload(data = data)
    }

    fun notifyLocal(args: JSONObject): PhoneToolPayload {
        PhoneToolEnvelope.requireConfirmation(args)
        val title = PhoneToolEnvelope.text(args, "title", required = true, limit = 200)
            ?: throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 title"))
        val body = PhoneToolEnvelope.text(args, "body", required = true, limit = 4000)
            ?: throw PhoneToolException(PhoneToolError.InvalidArguments("缺少 body"))
        val deepLink = PhoneToolEnvelope.text(args, "deepLink", required = false, limit = 512)
        val numericId = NOTIFICATION_SEQUENCE.getAndIncrement()
        val identifier = "phone-dsh-${UUID.randomUUID().toString().lowercase()}"
        notifications.notify(
            id = numericId,
            channelId = NOTIFICATION_CHANNEL_ID,
            title = title,
            body = body,
            deepLink = deepLink,
        )
        val data = JSONObject()
            .put("status", "delivered")
            .put("id", identifier)
            .put("notificationId", numericId)
            .put("channelId", NOTIFICATION_CHANNEL_ID)
        return PhoneToolPayload(data = data)
    }

    companion object {
        const val MAX_CLIPBOARD_BYTES: Int = 8 * 1024
        const val NOTIFICATION_CHANNEL_ID: String = "phone_dsh_local_tools"
        private const val NOTIFICATION_CHANNEL_NAME: String = "Phone DSH 本地通知"
        private val NOTIFICATION_SEQUENCE = AtomicInteger(7000)

        fun create(
            context: Context,
            clipboardDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
        ): AndroidClipboardAndNotifyProvider {
            val appContext = context.applicationContext ?: context
            return AndroidClipboardAndNotifyProvider(
                clipboard = AndroidClipboardBackend(appContext),
                notifications = AndroidLocalNotificationBackend(appContext),
                clipboardDispatcher = clipboardDispatcher,
            )
        }
    }
}

private class AndroidClipboardBackend(
    private val context: Context,
) : ClipboardBackend {
    private fun manager(): ClipboardManager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.CLIPBOARD.id, "系统剪贴板服务不可用"),
            )

    override fun readPlainText(): String? {
        val cm = manager()
        if (!cm.hasPrimaryClip()) return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0)?.coerceToText(context)?.toString()
    }

    override fun writePlainText(text: String) {
        val cm = manager()
        cm.setPrimaryClip(ClipData.newPlainText("phone-dsh", text))
    }
}

private class AndroidLocalNotificationBackend(
    private val context: Context,
) : LocalNotificationBackend {
    @SuppressLint("MissingPermission")
    override fun notify(id: Int, channelId: String, title: String, body: String, deepLink: String?) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.NOTIFICATIONS.id, "系统通知服务不可用"),
            )
        if (nm.getNotificationChannel(channelId) == null) {
            val channel = NotificationChannel(
                channelId,
                "Phone DSH 本地通知",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            nm.createNotificationChannel(channel)
        }
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
        if (!deepLink.isNullOrEmpty()) {
            builder.extras.putString("deepLink", deepLink)
        }
        NotificationManagerCompat.from(context).notify(id, builder.build())
    }
}

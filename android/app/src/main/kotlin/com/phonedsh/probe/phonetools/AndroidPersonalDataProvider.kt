// phone-dsh — :app / com.phonedsh.probe.phonetools: contacts.get, calendar.list, photos.recent/search.
// SPDX-License-Identifier: MIT
//
// Security and resource invariants:
//   * Every ContentResolver.query uses `?` placeholders + `selectionArgs`
//     (never string interpolation into `selection`).
//   * Every non-null Cursor (including empty cursors and error paths) is closed
//     via `.use {}`; null cursors degrade safely without NPE.
//   * `contacts.get` slices the page (<= 50) before loading phones/emails so
//     large address books never trigger full-table N+1 queries; phone/email
//     values are masked by default (`reveal = false`).
//   * `photos.*` strictly distinguishes `DATE_TAKEN` (milliseconds) from
//     `DATE_ADDED`/`DATE_MODIFIED` (seconds * 1000) and reads metadata only.

package com.phonedsh.probe.phonetools

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.dsh.host.PhoneToolPayload
import org.json.JSONArray
import org.json.JSONObject

/** Provides `contacts.get`, `calendar.list`, `photos.recent`, and `photos.search`. */
internal class AndroidPersonalDataProvider(
    private val contentResolver: ContentResolver,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun contactsGet(args: JSONObject): PhoneToolPayload {
        val id = PhoneToolEnvelope.text(args, "id", required = false, limit = 128)
        val query = PhoneToolEnvelope.text(args, "query", required = false, limit = 200)
        val reveal = PhoneToolEnvelope.flag(args, "reveal", default = false)
        val cursorOffset = PhoneToolEnvelope.integer(args, "cursor", default = 0, minimum = 0, maximum = MAX_CURSOR)
        val limit = PhoneToolEnvelope.integer(args, "limit", default = 20, minimum = 1, maximum = MAX_CONTACTS_LIMIT)

        if (id != null) {
            val match = queryContactsById(id)
                ?: throw PhoneToolException(PhoneToolError.NoData("未找到指定联系人"))
            val phonesByContact = queryPhonesForContacts(listOf(match.id))
            val emailsByContact = queryEmailsForContacts(listOf(match.id))
            val item = contactToJson(
                record = match,
                phones = phonesByContact[match.id].orEmpty(),
                emails = emailsByContact[match.id].orEmpty(),
                reveal = reveal,
            )
            return PhoneToolPayload(data = item)
        }

        val allContacts = queryContactsList(query)
        if (cursorOffset > allContacts.size) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("cursor 超出结果范围"))
        }
        val page = allContacts.drop(cursorOffset).take(limit)
        val pageIds = page.map { it.id }
        val phonesByContact = if (pageIds.isEmpty()) emptyMap() else queryPhonesForContacts(pageIds)
        val emailsByContact = if (pageIds.isEmpty()) emptyMap() else queryEmailsForContacts(pageIds)

        val items = JSONArray()
        for (contact in page) {
            items.put(
                contactToJson(
                    record = contact,
                    phones = phonesByContact[contact.id].orEmpty(),
                    emails = emailsByContact[contact.id].orEmpty(),
                    reveal = reveal,
                ),
            )
        }
        val next = cursorOffset + page.size
        val hasMore = next < allContacts.size
        val data = JSONObject()
            .put("items", items)
            .put("count", page.size)
            .put("total", allContacts.size)
        return PhoneToolPayload(
            data = data,
            nextCursor = if (hasMore) next else null,
            truncated = hasMore,
        )
    }

    fun calendarList(args: JSONObject): PhoneToolPayload {
        val now = nowMillis()
        val startMs = PhoneToolEnvelope.parseDateEpochMillis(args, "from", alias = "start", defaultEpochMillis = now)
        val endMs = PhoneToolEnvelope.parseDateEpochMillis(
            obj = args,
            key = "to",
            alias = "end",
            defaultEpochMillis = startMs + DEFAULT_CALENDAR_WINDOW_MS,
        )
        if (endMs <= startMs || (endMs - startMs) > MAX_WINDOW_MS) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("日历范围必须大于 0 且不超过 366 天"))
        }
        val cursorOffset = PhoneToolEnvelope.integer(args, "cursor", default = 0, minimum = 0, maximum = MAX_CURSOR)
        val limit = PhoneToolEnvelope.integer(args, "limit", default = 20, minimum = 1, maximum = MAX_CALENDAR_LIMIT)
        val calendarFilters = PhoneToolEnvelope.stringList(args, "calendars", maxItems = 20)?.toSet()

        val uriBuilder = CalendarContract.Instances.CONTENT_URI.buildUpon()
        ContentUris.appendId(uriBuilder, startMs)
        ContentUris.appendId(uriBuilder, endMs)

        val matched = ArrayList<CalendarRecord>()
        contentResolver.query(
            uriBuilder.build(),
            CALENDAR_PROJECTION,
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_ID)
            val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
            val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
            val endIdx = cursor.getColumnIndex(CalendarContract.Instances.END)
            val calIdIdx = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_ID)
            val calNameIdx = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
            val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)
            val locIdx = cursor.getColumnIndex(CalendarContract.Instances.EVENT_LOCATION)

            while (cursor.moveToNext()) {
                val calId = cursor.safeString(calIdIdx)
                val calName = cursor.safeString(calNameIdx)
                if (calendarFilters != null && calId !in calendarFilters && calName !in calendarFilters) {
                    continue
                }
                matched.add(
                    CalendarRecord(
                        id = cursor.safeString(idIdx),
                        title = cursor.safeString(titleIdx),
                        beginMs = cursor.safeLong(beginIdx),
                        endMs = cursor.safeLong(endIdx),
                        calendarName = calName,
                        allDay = cursor.safeInt(allDayIdx) != 0,
                        location = cursor.safeString(locIdx),
                    ),
                )
            }
        }

        matched.sortBy { it.beginMs }
        if (cursorOffset > matched.size) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("cursor 超出结果范围"))
        }
        val page = matched.drop(cursorOffset).take(limit)
        val items = JSONArray()
        for (event in page) {
            items.put(
                JSONObject()
                    .put("id", event.id)
                    .put("title", event.title)
                    .put("start", PhoneToolEnvelope.iso8601(event.beginMs))
                    .put("end", PhoneToolEnvelope.iso8601(event.endMs))
                    .put("calendar", event.calendarName)
                    .put("allDay", event.allDay)
                    .put("location", event.location),
            )
        }
        val next = cursorOffset + page.size
        val hasMore = next < matched.size
        val data = JSONObject()
            .put("items", items)
            .put("count", page.size)
            .put("total", matched.size)
        return PhoneToolPayload(
            data = data,
            nextCursor = if (hasMore) next else null,
            truncated = hasMore,
        )
    }

    fun photosRecent(args: JSONObject, scope: String): PhoneToolPayload =
        queryPhotos(args = args, search = false, scope = scope)

    fun photosSearch(args: JSONObject, scope: String): PhoneToolPayload =
        queryPhotos(args = args, search = true, scope = scope)

    private fun queryPhotos(args: JSONObject, search: Boolean, scope: String): PhoneToolPayload {
        val cursorOffset = PhoneToolEnvelope.integer(args, "cursor", default = 0, minimum = 0, maximum = MAX_CURSOR)
        val limit = PhoneToolEnvelope.integer(args, "limit", default = 20, minimum = 1, maximum = MAX_PHOTOS_LIMIT)
        val now = nowMillis()
        val endMs = PhoneToolEnvelope.parseDateEpochMillis(args, "to", alias = "end", defaultEpochMillis = now)
        val startMs = if (search) {
            val parsedStart = PhoneToolEnvelope.parseDateEpochMillis(
                obj = args,
                key = "from",
                alias = "start",
                defaultEpochMillis = endMs - DEFAULT_PHOTOS_WINDOW_MS,
            )
            if ((endMs - parsedStart) > MAX_WINDOW_MS) {
                throw PhoneToolException(PhoneToolError.InvalidArguments("照片搜索范围不能超过 366 天"))
            }
            parsedStart
        } else {
            val days = PhoneToolEnvelope.integer(args, "days", default = 30, minimum = 1, maximum = 30)
            endMs - days.toLong() * DAY_MS
        }
        if (endMs <= startMs) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("照片查询的结束时间必须晚于开始时间"))
        }

        val nameQuery = if (search) {
            PhoneToolEnvelope.text(args, "query", required = false, limit = 200)
        } else {
            null
        }
        val selection = if (nameQuery != null) "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?" else null
        val selectionArgs = if (nameQuery != null) arrayOf("%$nameQuery%") else null

        val matched = ArrayList<PhotoRecord>()
        @Suppress("DEPRECATION")
        val dateTakenCol = MediaStore.Images.Media.DATE_TAKEN
        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            PHOTO_PROJECTION,
            selection,
            selectionArgs,
            "$dateTakenCol DESC, ${MediaStore.Images.Media.DATE_ADDED} DESC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
            val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
            val takenIdx = cursor.getColumnIndex(dateTakenCol)
            val addedIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_ADDED)
            val modIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
            val widthIdx = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
            val heightIdx = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
            val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)

            while (cursor.moveToNext()) {
                val id = cursor.safeLong(idIdx)
                val dateTakenMs = cursor.safeLong(takenIdx)
                val dateAddedSec = cursor.safeLong(addedIdx)
                val dateModifiedSec = cursor.safeLong(modIdx)

                // MediaStore unit contract: DATE_TAKEN is ms, DATE_ADDED/DATE_MODIFIED are seconds.
                val createdAtMs = when {
                    dateTakenMs > 0L -> dateTakenMs
                    dateAddedSec > 0L -> dateAddedSec * 1000L
                    dateModifiedSec > 0L -> dateModifiedSec * 1000L
                    else -> 0L
                }
                val modifiedAtMs = if (dateModifiedSec > 0L) dateModifiedSec * 1000L else createdAtMs

                if (createdAtMs < startMs || createdAtMs >= endMs) {
                    continue
                }
                val displayName = cursor.safeString(nameIdx)
                val contentUri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    id,
                ).toString()
                matched.add(
                    PhotoRecord(
                        id = id.toString(),
                        displayName = displayName,
                        mimeType = cursor.safeString(mimeIdx),
                        contentUri = contentUri,
                        createdAtMs = createdAtMs,
                        modifiedAtMs = modifiedAtMs,
                        width = cursor.safeInt(widthIdx),
                        height = cursor.safeInt(heightIdx),
                        sizeBytes = cursor.safeLong(sizeIdx),
                    ),
                )
            }
        }

        matched.sortByDescending { it.createdAtMs }
        if (cursorOffset > matched.size) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("cursor 超出结果范围"))
        }
        val page = matched.drop(cursorOffset).take(limit)
        val items = JSONArray()
        for (photo in page) {
            items.put(
                JSONObject()
                    .put("id", photo.id)
                    .put("displayName", photo.displayName)
                    .put("mimeType", photo.mimeType)
                    .put("contentUri", photo.contentUri)
                    .put("createdAt", PhoneToolEnvelope.iso8601(photo.createdAtMs))
                    .put("modifiedAt", PhoneToolEnvelope.iso8601(photo.modifiedAtMs))
                    .put("width", photo.width)
                    .put("height", photo.height)
                    .put("pixelWidth", photo.width)
                    .put("pixelHeight", photo.height)
                    .put("sizeBytes", photo.sizeBytes)
                    .put("mediaType", "image"),
            )
        }
        val next = cursorOffset + page.size
        val hasMore = next < matched.size
        val data = JSONObject()
            .put("items", items)
            .put("count", page.size)
            .put("total", matched.size)
        return PhoneToolPayload(
            data = data,
            nextCursor = if (hasMore) next else null,
            truncated = hasMore,
            scope = scope,
        )
    }

    private fun queryContactsById(id: String): ContactRecord? {
        var found: ContactRecord? = null
        contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            CONTACTS_PROJECTION,
            "${ContactsContract.Contacts._ID} = ?",
            arrayOf(id),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                found = ContactRecord(
                    id = cursor.safeString(idIdx),
                    name = cursor.safeString(nameIdx),
                )
            }
        }
        return found
    }

    private fun queryContactsList(query: String?): List<ContactRecord> {
        val selection = if (query != null) {
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ?"
        } else {
            null
        }
        val selectionArgs = if (query != null) arrayOf("%$query%") else null
        val list = ArrayList<ContactRecord>()
        contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            CONTACTS_PROJECTION,
            selection,
            selectionArgs,
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} ASC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
            val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            while (cursor.moveToNext()) {
                list.add(
                    ContactRecord(
                        id = cursor.safeString(idIdx),
                        name = cursor.safeString(nameIdx),
                    ),
                )
            }
        }
        list.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        return list
    }

    private fun queryPhonesForContacts(contactIds: List<String>): Map<String, List<String>> {
        if (contactIds.isEmpty()) return emptyMap()
        val placeholders = contactIds.joinToString(",") { "?" }
        val map = LinkedHashMap<String, MutableList<String>>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            PHONE_PROJECTION,
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} IN ($placeholders)",
            contactIds.toTypedArray(),
            null,
        )?.use { cursor ->
            val contactIdIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val contactId = cursor.safeString(contactIdIdx)
                val number = cursor.safeString(numberIdx)
                if (contactId.isNotEmpty() && number.isNotEmpty()) {
                    map.getOrPut(contactId) { ArrayList() }.add(number)
                }
            }
        }
        return map
    }

    private fun queryEmailsForContacts(contactIds: List<String>): Map<String, List<String>> {
        if (contactIds.isEmpty()) return emptyMap()
        val placeholders = contactIds.joinToString(",") { "?" }
        val map = LinkedHashMap<String, MutableList<String>>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            EMAIL_PROJECTION,
            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} IN ($placeholders)",
            contactIds.toTypedArray(),
            null,
        )?.use { cursor ->
            val contactIdIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
            val addrIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
            while (cursor.moveToNext()) {
                val contactId = cursor.safeString(contactIdIdx)
                val address = cursor.safeString(addrIdx)
                if (contactId.isNotEmpty() && address.isNotEmpty()) {
                    map.getOrPut(contactId) { ArrayList() }.add(address)
                }
            }
        }
        return map
    }

    private fun contactToJson(
        record: ContactRecord,
        phones: List<String>,
        emails: List<String>,
        reveal: Boolean,
    ): JSONObject {
        val phoneArray = JSONArray()
        for (phone in phones) {
            phoneArray.put(if (reveal) phone else maskPhone(phone))
        }
        val emailArray = JSONArray()
        for (email in emails) {
            emailArray.put(if (reveal) email else maskEmail(email))
        }
        return JSONObject()
            .put("id", record.id)
            .put("name", record.name)
            .put("phones", phoneArray)
            .put("emails", emailArray)
            .put("masked", !reveal)
            .put("scope", if (reveal) "revealed" else "masked")
    }

    private fun Cursor.safeString(columnIndex: Int): String =
        if (columnIndex >= 0 && !isNull(columnIndex)) getString(columnIndex).orEmpty() else ""

    private fun Cursor.safeLong(columnIndex: Int): Long =
        if (columnIndex >= 0 && !isNull(columnIndex)) getLong(columnIndex) else 0L

    private fun Cursor.safeInt(columnIndex: Int): Int =
        if (columnIndex >= 0 && !isNull(columnIndex)) getInt(columnIndex) else 0

    private data class ContactRecord(
        val id: String,
        val name: String,
    )

    private data class CalendarRecord(
        val id: String,
        val title: String,
        val beginMs: Long,
        val endMs: Long,
        val calendarName: String,
        val allDay: Boolean,
        val location: String,
    )

    private data class PhotoRecord(
        val id: String,
        val displayName: String,
        val mimeType: String,
        val contentUri: String,
        val createdAtMs: Long,
        val modifiedAtMs: Long,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
    )

    companion object {
        private const val DAY_MS: Long = 86_400_000L
        private const val DEFAULT_CALENDAR_WINDOW_MS: Long = 30L * DAY_MS
        private const val DEFAULT_PHOTOS_WINDOW_MS: Long = 30L * DAY_MS
        private const val MAX_WINDOW_MS: Long = 366L * DAY_MS
        private const val MAX_CURSOR: Int = 100_000
        private const val MAX_CONTACTS_LIMIT: Int = 50
        private const val MAX_CALENDAR_LIMIT: Int = 100
        private const val MAX_PHOTOS_LIMIT: Int = 50

        private val CONTACTS_PROJECTION = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
        )

        private val PHONE_PROJECTION = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )

        private val EMAIL_PROJECTION = arrayOf(
            ContactsContract.CommonDataKinds.Email.CONTACT_ID,
            ContactsContract.CommonDataKinds.Email.ADDRESS,
        )

        private val CALENDAR_PROJECTION = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
        )

        @Suppress("DEPRECATION")
        private val PHOTO_PROJECTION = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.SIZE,
        )

        /** Masks a phone number to `***<last4>` or `***` when fewer than 4 digits exist. */
        fun maskPhone(value: String): String {
            val digits = value.filter(Char::isDigit)
            if (digits.length < 4) return "***"
            return "***${digits.takeLast(4)}"
        }

        /** Masks an email address to `<first>***@<domain>` or `***` when malformed. */
        fun maskEmail(value: String): String {
            val parts = value.split("@")
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return "***"
            val first = parts[0].first()
            return "$first***@${parts[1]}"
        }

        fun create(
            context: Context,
            nowMillis: () -> Long = System::currentTimeMillis,
        ): AndroidPersonalDataProvider {
            val appContext = context.applicationContext ?: context
            return AndroidPersonalDataProvider(
                contentResolver = appContext.contentResolver,
                nowMillis = nowMillis,
            )
        }
    }
}

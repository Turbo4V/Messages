package org.fossify.messages.extensions

import android.content.Context
import android.net.Uri
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import org.fossify.commons.extensions.baseConfig
import org.fossify.commons.extensions.getLongValue
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.extensions.hasPermission
import org.fossify.commons.extensions.queryCursor
import org.fossify.commons.helpers.ContactLookupResult
import org.fossify.commons.helpers.DAY_SECONDS
import org.fossify.commons.helpers.MyContactsContentProvider
import org.fossify.commons.helpers.PERMISSION_READ_CONTACTS
import org.fossify.commons.helpers.PERMISSION_READ_SMS
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.helpers.JUNK_MAX_AGE_DAYS
import org.fossify.messages.helpers.refreshConversations

private val junkLock = Any()

private fun Context.privateContacts(): List<SimpleContact> {
    val cursor = getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true)
    return MyContactsContentProvider.getSimpleContacts(this, cursor)
}

private fun Context.threadNumbers(threadId: Long): List<String> {
    return getThreadParticipants(threadId, null)
        .flatMap { contact -> contact.phoneNumbers.map { it.normalizedNumber } }
}

private fun Context.isKnownNumber(number: String, privateContacts: List<SimpleContact>): Boolean {
    return SimpleContactsHelper(this).existsSync(number, null) == ContactLookupResult.Found
            || privateContacts.any { it.doesHavePhoneNumber(number) }
}

private fun Context.hasOutgoingMessages(threadId: Long): Boolean {
    val args = arrayOf(threadId.toString())
    val queries = listOf(
        Sms.CONTENT_URI to "${Sms.THREAD_ID} = ? AND ${Sms.TYPE} IN (" +
                "${Sms.MESSAGE_TYPE_SENT}, ${Sms.MESSAGE_TYPE_OUTBOX}, " +
                "${Sms.MESSAGE_TYPE_FAILED}, ${Sms.MESSAGE_TYPE_QUEUED})",
        Mms.CONTENT_URI to "${Mms.THREAD_ID} = ? AND ${Mms.MESSAGE_BOX} IN (" +
                "${Mms.MESSAGE_BOX_SENT}, ${Mms.MESSAGE_BOX_OUTBOX}, ${Mms.MESSAGE_BOX_FAILED})"
    )

    return queries.any { (uri, selection) ->
        // when in doubt, keep the message out of junk
        runCatching {
            contentResolver.query(uri, arrayOf(Sms._ID), selection, args, null)?.use { it.count > 0 }
        }.getOrNull() ?: true
    }
}

private fun Context.shouldGoToJunk(sender: String, threadId: Long): Boolean {
    if (!baseConfig.blockUnknownNumbers || threadId <= 0L) return false
    if (config.notJunkThreads.contains(threadId.toString())) return false

    val privateCursor = getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true)
    val result = SimpleContactsHelper(this).existsSync(sender, privateCursor)
    if (result != ContactLookupResult.NotFound) return false

    // a conversation you have written in, or a group with a contact in it, is not junk
    if (!config.isJunk(threadId) && hasOutgoingMessages(threadId)) return false
    val privateContacts = privateContacts()
    return threadNumbers(threadId).none { isKnownNumber(it, privateContacts) }
}

/** Decides where an incoming message belongs. Returns true if it went to junk. */
fun Context.applyJunkFilter(sender: String, threadId: Long): Boolean {
    val isJunk = shouldGoToJunk(sender, threadId)
    synchronized(junkLock) {
        val id = threadId.toString()
        config.junkThreads = if (isJunk) config.junkThreads.plus(id) else config.junkThreads.minus(id)
    }

    if (isJunk && shortcutHelper.getShortcut(threadId) != null) {
        shortcutHelper.removeShortcutForThread(threadId)
    }
    return isJunk
}

fun Context.removeFromJunk(threadId: Long) {
    synchronized(junkLock) {
        config.junkThreads = config.junkThreads.minus(threadId.toString())
    }
}

fun Context.markNotJunk(threadId: Long) {
    synchronized(junkLock) {
        config.junkThreads = config.junkThreads.minus(threadId.toString())
        config.notJunkThreads = config.notJunkThreads.plus(threadId.toString())
    }
}

/** Senders who have been added to contacts since leave the junk folder. */
private fun Context.releaseKnownJunkThreads(): Boolean {
    val junk = config.junkThreads
    if (junk.isEmpty()) return false

    val privateContacts = privateContacts()
    var changed = false
    junk.map { it.toLong() }.forEach { threadId ->
        if (threadNumbers(threadId).any { isKnownNumber(it, privateContacts) }) {
            removeFromJunk(threadId)
            changed = true
        }
    }
    return changed
}

private fun Context.messageIds(uri: Uri, selection: String, args: Array<String>): List<Long> {
    val ids = ArrayList<Long>()
    queryCursor(uri, arrayOf(Sms._ID), selection, args) { ids.add(it.getLongValue(Sms._ID)) }
    return ids
}

private fun Context.deleteOldJunkMessages(): Boolean {
    val cutoff = System.currentTimeMillis() - JUNK_MAX_AGE_DAYS * DAY_SECONDS * 1000L
    var changed = false
    config.junkThreads.map { it.toLong() }.forEach { threadId ->
        val thread = threadId.toString()
        // SMS dates are stored in milliseconds, MMS dates in seconds
        val oldSms = messageIds(
            Sms.CONTENT_URI, "${Sms.THREAD_ID} = ? AND ${Sms.DATE} < ?", arrayOf(thread, cutoff.toString())
        )
        val oldMms = messageIds(
            Mms.CONTENT_URI, "${Mms.THREAD_ID} = ? AND ${Mms.DATE} < ?", arrayOf(thread, (cutoff / 1000).toString())
        )
        if (oldSms.isEmpty() && oldMms.isEmpty()) return@forEach

        oldSms.forEach { deleteMessage(it, false) }
        oldMms.forEach { deleteMessage(it, true) }
        changed = true

        val remaining = messageIds(Sms.CONTENT_URI, "${Sms.THREAD_ID} = ?", arrayOf(thread)) +
                messageIds(Mms.CONTENT_URI, "${Mms.THREAD_ID} = ?", arrayOf(thread))
        if (remaining.isEmpty()) {
            deleteConversation(threadId)
        } else {
            updateLastConversationMessage(threadId)
        }
    }
    return changed
}

/** Safe to call often, the age based deletion runs at most once a day unless forced. */
fun Context.cleanUpJunk(force: Boolean = false) {
    if (!hasPermission(PERMISSION_READ_SMS) || !hasPermission(PERMISSION_READ_CONTACTS)) return

    ensureBackgroundThread {
        try {
            var changed = releaseKnownJunkThreads()
            val due = config.lastJunkCheck < System.currentTimeMillis() - DAY_SECONDS * 1000L
            if (config.autoDeleteJunk && (force || due)) {
                config.lastJunkCheck = System.currentTimeMillis()
                changed = deleteOldJunkMessages() || changed
            }

            if (changed) {
                refreshConversations()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}

fun Context.emptyJunk() {
    config.junkThreads.map { it.toLong() }.forEach { deleteConversation(it) }
}

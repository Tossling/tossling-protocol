package com.kopylovis.tossling.protocol.alerts

import com.kopylovis.tossling.protocol.AttachmentLimits
import com.kopylovis.tossling.protocol.network.NtfyEvent
import kotlinx.serialization.Serializable

/**
 * The picture that came with a project notification, as long as it still has to be downloaded. Anyone who can publish
 * to the topic picks [url], so the token goes there only when it is the project's own server, and [type] and [size] are
 * what the sender says: the downloaded file is checked again.
 */
@Serializable
data class AlertImage(
    val url: String,
    val type: String,
    val size: Long? = null,
    val expires: Long? = null,
) {
    /** [expires] is in seconds, like the time of an event; without it the address has no term. */
    fun isExpired(nowSeconds: Long): Boolean = expires != null && expires <= nowSeconds

    companion object {
        val TYPES: Set<String> = setOf("image/jpeg", "image/png", "image/webp", "image/gif")
    }
}

/** The image attached to [event], or null when there is none, it is of another type or larger than a device downloads. */
fun alertImageOf(event: NtfyEvent): AlertImage? {
    val attachment = event.attachment ?: return null
    if (WEB_SCHEMES.none { attachment.url.startsWith(prefix = it, ignoreCase = true) }) return null
    val type = imageType(type = attachment.type, name = attachment.name ?: attachment.url.substringBefore('?').substringBefore('#')) ?: return null
    if (AttachmentLimits.exceeds(size = attachment.size, limit = AttachmentLimits.ALERT_IMAGE)) return null
    return AlertImage(url = attachment.url, type = type, size = attachment.size, expires = attachment.expires?.takeIf { it > 0 })
}

// ntfy gives the type of the files it keeps itself. For an address of another server it sends only the name.
private fun imageType(type: String?, name: String): String? {
    val given = type?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    val found = given.ifEmpty { EXTENSIONS[name.substringAfterLast('.', missingDelimiterValue = "").lowercase()].orEmpty() }
    return (if (found == "image/jpg") "image/jpeg" else found).takeIf { it in AlertImage.TYPES }
}

private val WEB_SCHEMES = listOf("https://", "http://")
private val EXTENSIONS = mapOf("jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "gif" to "image/gif")

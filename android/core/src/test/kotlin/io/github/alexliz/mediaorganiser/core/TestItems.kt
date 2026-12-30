package io.github.alexliz.mediaorganiser.core

import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId

val TODAY: LocalDate = LocalDate.of(2026, 12, 28)
val UTC: ZoneId = ZoneId.of("UTC")

fun item(
    path: String,
    size: Long = 1,
    isVideo: Boolean = false,
    modifiedSeconds: Long? = null,
    takenMillis: Long? = null,
    volume: String = "external_primary",
    generation: Long = 1,
    volumeVersion: String = "v1",
) = PhoneItem(
    uri = "$volume:$path", volume = volume, path = path, name = path.substringAfterLast('/'), isVideo = isVideo,
    size = size, modifiedSeconds = modifiedSeconds, generation = generation, volumeVersion = volumeVersion,
    takenMillis = takenMillis,
)

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

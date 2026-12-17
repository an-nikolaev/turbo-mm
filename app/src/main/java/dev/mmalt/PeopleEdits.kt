package dev.mmalt

import java.io.IOException
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

internal data class ProfileSettings(val person: Person, val canChangeNickname: Boolean, val canChangePosition: Boolean)
internal class ProfileConflict : IOException()
internal enum class ProfileWrite { Saved, Denied, Conflict, Failed }

internal enum class StatusExpiry(val wire: String) {
    Keep("date_and_time"), HalfHour("thirty_minutes"), Hour("one_hour"), FourHours("four_hours"),
    Today("today"), ThisWeek("this_week"), Never("");

    fun until(previous: Instant?, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): Instant? =
        when (this) {
            Keep -> previous
            HalfHour -> now.plusSeconds(1800)
            Hour -> now.plusSeconds(3600)
            FourHours -> now.plusSeconds(14400)
            Today -> now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().minusMillis(1)
            ThisWeek -> now.atZone(zone).toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY))
                .atStartOfDay(zone).toInstant()
            Never -> null
        }
}

private val statusEmojiName = Regex("[a-zA-Z0-9_+-]{1,64}")

internal sealed interface ProfileChange {
    data class Availability(val value: Presence) : ProfileChange

    data class Custom(val value: UserStatus?, val expiry: StatusExpiry = StatusExpiry.Never) : ProfileChange {
        fun valid(at: Instant = Instant.now()) = value == null ||
            statusEmojiName.matches(value.emoji) && value.text.length <= 100 && value.active(at) &&
            (value.until == null) == (expiry == StatusExpiry.Never)
    }

    data class Fields(val before: ProfileSettings, val nickname: String, val position: String) : ProfileChange {
        fun valid(): Boolean {
            val nicknameChanged = before.person.nickname != nickname
            val positionChanged = before.person.position != position
            return (nicknameChanged || positionChanged) &&
                (!nicknameChanged || before.canChangeNickname && nickname.length <= 64 && nickname.none { it.isISOControl() }) &&
                (!positionChanged || before.canChangePosition && position.length <= 128 && position.none { it.isISOControl() })
        }
    }
}

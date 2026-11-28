package io.github.lcebot.ferryqr.content

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The sample follows an event as Google Calendar exports it, which ends with its reminders: a
 * notification and an email, each a VALARM with a description and the email's summary of its own.
 */
class EventParserTest {

    @Test
    fun readsTheEventRatherThanItsReminders() {
        val calendar = listOf(
            "BEGIN:VCALENDAR",
            "PRODID:-//Google Inc//Google Calendar 70.9054//EN",
            "VERSION:2.0",
            "BEGIN:VEVENT",
            "DTSTART:20261203T090000Z",
            "DTEND:20261203T100000Z",
            "UID:7kukuqrfedlm2f9t0vrqi4fj8s@google.com",
            "DESCRIPTION:Agenda in the shared notes",
            "LOCATION:Room 4",
            "SUMMARY:Design review",
            "BEGIN:VALARM",
            "ACTION:DISPLAY",
            "DESCRIPTION:This is an event reminder",
            "TRIGGER:-P0DT0H30M0S",
            "END:VALARM",
            "BEGIN:VALARM",
            "ACTION:EMAIL",
            "DESCRIPTION:This is an event reminder",
            "SUMMARY:Alarm notification",
            "ATTENDEE:mailto:alex@example.com",
            "TRIGGER:-P0DT0H30M0S",
            "END:VALARM",
            "END:VEVENT",
            "END:VCALENDAR",
        ).joinToString("\r\n")
        val event = EventParser.parse(calendar)!!
        assertEquals("Design review", event.title)
        assertEquals("Agenda in the shared notes", event.description)
        assertEquals("Room 4", event.location)
        assertEquals(Instant.parse("2026-12-03T09:00:00Z").toEpochMilli(), event.begin)
        assertEquals(Instant.parse("2026-12-03T10:00:00Z").toEpochMilli(), event.end)
    }
}

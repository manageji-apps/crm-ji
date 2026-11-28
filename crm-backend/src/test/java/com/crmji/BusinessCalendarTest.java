package com.crmji;

import com.crmji.support.BusinessCalendar;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SLA clock arithmetic: Mon-Fri 09:00-18:00 in Asia/Kolkata (no daylight saving) unless a test says otherwise. */
class BusinessCalendarTest {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final BusinessCalendar cal = BusinessCalendar.of("Asia/Kolkata", "09:00", "18:00", "1,2,3,4,5");

    private static Instant ist(String iso) { return ZonedDateTime.parse(iso + "[Asia/Kolkata]").toInstant(); }
    private static String show(Instant i) { return i.atZone(IST).toLocalDateTime().toString(); }

    @Test
    void deadlineInsideTheSameDay() {
        // Monday 2026-11-23 10:00 + 2 working hours
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-23T10:00:00+05:30"), 120))).isEqualTo("2026-11-23T12:00");
    }

    @Test
    void deadlineRollsOverTheEndOfTheDay() {
        // 17:00 + 2 h: one hour today, one hour the next morning
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-23T17:00:00+05:30"), 120))).isEqualTo("2026-11-24T10:00");
    }

    @Test
    void weekendsAreSkipped() {
        // Friday 2026-11-27 17:00 + 2 h -> Monday 10:00
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-27T17:00:00+05:30"), 120))).isEqualTo("2026-11-30T10:00");
    }

    @Test
    void clockStartsAtOpeningWhenTheTicketArrivesOutOfHours() {
        // Saturday 11:00 and Monday 06:00 both start counting Monday 09:00
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-28T11:00:00+05:30"), 60))).isEqualTo("2026-11-30T10:00");
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-30T06:00:00+05:30"), 60))).isEqualTo("2026-11-30T10:00");
        // after closing on Tuesday evening -> Wednesday morning
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-24T20:00:00+05:30"), 30))).isEqualTo("2026-11-25T09:30");
    }

    @Test
    void exactlyFillingTheDayEndsAtClosingTime() {
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-23T09:00:00+05:30"), 540))).isEqualTo("2026-11-23T18:00");
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-23T09:00:00+05:30"), 541))).isEqualTo("2026-11-24T09:01");
    }

    @Test
    void multiDayTargetsCountOnlyWorkingHours() {
        // 1440 minutes = 24 working hours = 2 days 6 hours: Monday 09:00 -> Wednesday 15:00
        assertThat(show(cal.plusWorkingMinutes(ist("2026-11-23T09:00:00+05:30"), 1440))).isEqualTo("2026-11-25T15:00");
        assertThat(cal.plusWorkingMinutes(ist("2026-11-23T09:00:00+05:30"), 0)).isEqualTo(ist("2026-11-23T09:00:00+05:30"));
    }

    @Test
    void workingMinutesBetweenIgnoresNightsAndWeekends() {
        // Friday 16:00 -> Monday 10:00 = 2 h on Friday + 1 h on Monday
        assertThat(cal.workingMinutesBetween(ist("2026-11-27T16:00:00+05:30"), ist("2026-11-30T10:00:00+05:30"))).isEqualTo(180);
        assertThat(cal.workingMinutesBetween(ist("2026-11-28T10:00:00+05:30"), ist("2026-11-29T10:00:00+05:30"))).isZero();
        assertThat(cal.workingMinutesBetween(ist("2026-11-23T12:00:00+05:30"), ist("2026-11-23T11:00:00+05:30"))).as("reversed").isZero();
    }

    @Test
    void addingThenMeasuringIsConsistent() {
        Instant from = ist("2026-11-26T15:20:00+05:30");
        for (long m : new long[] {1, 59, 240, 541, 1440, 4320}) {
            assertThat(cal.workingMinutesBetween(from, cal.plusWorkingMinutes(from, m))).as("minutes=" + m).isEqualTo(m);
        }
    }

    @Test
    void customDaysAndHours() {
        BusinessCalendar sixDays = BusinessCalendar.of("Asia/Kolkata", "10:00", "14:00", "1,2,3,4,5,6");
        // Saturday 13:00 + 2 h -> 1 h Saturday, then Monday (Sunday off) 11:00
        assertThat(show(sixDays.plusWorkingMinutes(ist("2026-11-28T13:00:00+05:30"), 120))).isEqualTo("2026-11-30T11:00");
        assertThat(sixDays.isOpen(ist("2026-11-28T11:00:00+05:30"))).isTrue();
        assertThat(sixDays.isOpen(ist("2026-11-29T11:00:00+05:30"))).isFalse();
        assertThat(sixDays.isOpen(ist("2026-11-28T14:00:00+05:30"))).as("closing time is exclusive").isFalse();
    }

    @Test
    void daylightSavingDoesNotShiftTheWindow() {
        // New York springs forward on 2026-03-08; Friday 17:00 EST + 2 h -> Monday 10:00 EDT
        BusinessCalendar ny = BusinessCalendar.of("America/New_York", "09:00", "18:00", "1,2,3,4,5");
        Instant r = ny.plusWorkingMinutes(ZonedDateTime.parse("2026-03-06T17:00:00-05:00[America/New_York]").toInstant(), 120);
        assertThat(r.atZone(ZoneId.of("America/New_York")).toLocalDateTime().toString()).isEqualTo("2026-03-09T10:00");
    }

    @Test
    void invalidConfigurationIsRejected() {
        assertThatThrownBy(() -> BusinessCalendar.of("Asia/Kolkata", "18:00", "09:00", "1,2")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BusinessCalendar.of("Asia/Kolkata", "09:00", "18:00", "8")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> BusinessCalendar.of("Not/AZone", "09:00", "18:00", "1")).isInstanceOf(RuntimeException.class);
    }
}

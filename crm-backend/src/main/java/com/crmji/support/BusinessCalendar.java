package com.crmji.support;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Set;

/**
 * The tenant's support hours (SRS 5.10: "business hours"). Pure and deterministic, so SLA arithmetic can be tested without a database.
 * Working time is measured in real elapsed seconds inside the daily window on the configured weekdays, in the tenant's time zone.
 * Public holidays are not modelled yet.
 */
public final class BusinessCalendar {
    private static final int MAX_DAYS = 3700;   // guard: ten years of days, so a bad configuration cannot loop forever

    private final ZoneId zone;
    private final LocalTime start, end;
    private final Set<DayOfWeek> days;

    public BusinessCalendar(ZoneId zone, LocalTime start, LocalTime end, Set<DayOfWeek> days) {
        if (!end.isAfter(start)) throw new IllegalArgumentException("support hours must end after they start");
        if (days.isEmpty()) throw new IllegalArgumentException("at least one working day is required");
        this.zone = zone; this.start = start; this.end = end; this.days = Set.copyOf(days);
    }

    /** @param daysCsv ISO weekday numbers, 1 = Monday ... 7 = Sunday, e.g. "1,2,3,4,5" */
    public static BusinessCalendar of(String zone, String start, String end, String daysCsv) {
        Set<DayOfWeek> d = EnumSet.noneOf(DayOfWeek.class);
        for (String s : daysCsv.split(",")) d.add(DayOfWeek.of(Integer.parseInt(s.trim())));
        return new BusinessCalendar(ZoneId.of(zone), LocalTime.parse(start), LocalTime.parse(end), d);
    }

    private ZonedDateTime at(LocalDate date, LocalTime t) { return ZonedDateTime.of(date, t, zone); }

    /** The instant at which {@code minutes} of working time have passed since {@code from}. */
    public Instant plusWorkingMinutes(Instant from, long minutes) {
        if (minutes < 0) throw new IllegalArgumentException("minutes must not be negative");
        long left = minutes * 60;
        ZonedDateTime t = from.atZone(zone);
        for (int i = 0; i < MAX_DAYS; i++) {
            LocalDate day = t.toLocalDate();
            if (days.contains(day.getDayOfWeek())) {
                ZonedDateTime open = at(day, start), close = at(day, end);
                ZonedDateTime from2 = t.isBefore(open) ? open : t;
                if (from2.isBefore(close)) {
                    long avail = Duration.between(from2, close).getSeconds();
                    if (left <= avail) return from2.plusSeconds(left).toInstant();
                    left -= avail;
                }
            }
            t = at(day.plusDays(1), start);
        }
        throw new IllegalStateException("could not place the deadline within ten years");
    }

    /** Whole working minutes between two instants (zero if {@code to} is not after {@code from}). */
    public long workingMinutesBetween(Instant from, Instant to) {
        if (!to.isAfter(from)) return 0;
        long seconds = 0;
        ZonedDateTime t = from.atZone(zone), stop = to.atZone(zone);
        for (int i = 0; i < MAX_DAYS && t.isBefore(stop); i++) {
            LocalDate day = t.toLocalDate();
            if (days.contains(day.getDayOfWeek())) {
                ZonedDateTime open = at(day, start), close = at(day, end);
                ZonedDateTime a = t.isBefore(open) ? open : t, b = stop.isBefore(close) ? stop : close;
                if (a.isBefore(b)) seconds += Duration.between(a, b).getSeconds();
            }
            t = at(day.plusDays(1), start);
        }
        return seconds / 60;
    }

    public boolean isOpen(Instant when) {
        ZonedDateTime t = when.atZone(zone);
        return days.contains(t.getDayOfWeek()) && !t.toLocalTime().isBefore(start) && t.toLocalTime().isBefore(end);
    }
}

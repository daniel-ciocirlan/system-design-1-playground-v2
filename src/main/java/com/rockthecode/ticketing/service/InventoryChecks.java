package com.rockthecode.ticketing.service;

import com.rockthecode.ticketing.domain.SeatWithPrice;
import com.rockthecode.ticketing.domain.SectionKind;
import com.rockthecode.ticketing.domain.StandingOrder;
import com.rockthecode.ticketing.repository.SectionRepository;
import org.jdbi.v3.core.Handle;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Input-shape checks shared by the booking and hold claim paths. */
final class InventoryChecks {

    private InventoryChecks() {}

    /**
     * Standing orders must reference existing, STANDING-kind sections of this event.
     * Takes the ordered row locks (FOR UPDATE) that serialize count-vs-capacity checks.
     */
    static Map<Long, SectionRepository.SectionInfo> validateStandingSections(
            Handle handle, SectionRepository sections, long eventId, List<StandingOrder> standing) {
        List<Long> sectionIds = standing.stream().map(StandingOrder::sectionId).toList();
        // for update: holds a row lock per section until this claim commits, so the
        // count-vs-capacity check below cannot race a concurrent claim (write skew)
        Map<Long, SectionRepository.SectionInfo> found = sections.findByIdsForUpdate(handle, sectionIds).stream()
                .collect(Collectors.toMap(SectionRepository.SectionInfo::id, Function.identity()));

        List<Long> unknown = sectionIds.stream().filter(id -> !found.containsKey(id)).toList();
        if (!unknown.isEmpty()) {
            throw new ValidationException("standing", "unknown section ids: " + unknown);
        }
        List<Long> foreign = found.values().stream()
                .filter(section -> section.eventId() != eventId)
                .map(SectionRepository.SectionInfo::id)
                .toList();
        if (!foreign.isEmpty()) {
            throw new ValidationException("standing",
                    "sections do not belong to event " + eventId + ": " + foreign);
        }
        List<Long> seated = found.values().stream()
                .filter(section -> section.kind() != SectionKind.STANDING)
                .map(SectionRepository.SectionInfo::id)
                .toList();
        if (!seated.isEmpty()) {
            throw new ValidationException("standing",
                    "sections are seated, not standing: " + seated + " (book seats there instead)");
        }
        return found;
    }

    static void rejectUnknownOrForeignSeats(long eventId, List<Long> requestedIds, List<SeatWithPrice> found) {
        if (found.size() != requestedIds.size()) {
            Set<Long> foundIds = new HashSet<>();
            for (SeatWithPrice seat : found) {
                foundIds.add(seat.id());
            }
            List<Long> unknown = requestedIds.stream().filter(id -> !foundIds.contains(id)).toList();
            throw new ValidationException("seatIds", "unknown seat ids: " + unknown);
        }
        List<Long> foreign = found.stream()
                .filter(seat -> seat.eventId() != eventId)
                .map(SeatWithPrice::id)
                .toList();
        if (!foreign.isEmpty()) {
            throw new ValidationException("seatIds",
                    "seats do not belong to event " + eventId + ": " + foreign);
        }
    }
}

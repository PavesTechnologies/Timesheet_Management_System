package com.intranet.service;

import com.intranet.dto.AddEntryDTO;
import com.intranet.dto.DeleteTimeSheetEntriesRequest;
import com.intranet.dto.TimeSheetEntryCreateDTO;
import com.intranet.dto.TimeSheetUpdateRequest;
import com.intranet.entity.TimeSheet;
import com.intranet.entity.TimeSheetEntry;
import com.intranet.repository.HolidayExcludeUsersRepo;
import com.intranet.repository.InternalProjectRepo;
import com.intranet.repository.TimeSheetEntryRepo;
import com.intranet.repository.TimeSheetOnHolidaysRepo;
import com.intranet.repository.TimeSheetRepo;
import com.intranet.repository.WeekInfoRepo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S1: entry add / update / delete must only work on the caller's own, non-approved timesheet. */
@ExtendWith(MockitoExtension.class)
class TimeSheetEntryOwnershipTest {

    private static final long OWNER = 7L;
    private static final long OTHER = 8L;

    @Mock private TimeSheetRepo timeSheetRepository;
    @Mock private WeekInfoRepo weekInfoRepository;
    @Mock private InternalProjectRepo internalProjectRepository;
    @Mock private TimeSheetEntryRepo entryRepository;
    @Mock private HolidayExcludeUsersRepo holidayExcludeUsersRepository;
    @Mock private TimeSheetOnHolidaysRepo timeSheetOnHolidaysRepository;
    @Mock private TimesheetSettingsService timesheetSettingsService;

    @InjectMocks private TimeSheetService service;

    private TimeSheet sheet;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "timeSheetEntryRepository", entryRepository);
        sheet = new TimeSheet();
        sheet.setId(100L);
        sheet.setUserId(OWNER);
        sheet.setStatus(TimeSheet.Status.SUBMITTED);
        sheet.setEntries(new ArrayList<>());
        when(timeSheetRepository.findById(100L)).thenReturn(Optional.of(sheet));
    }

    private static AddEntryDTO addOneEntry() {
        TimeSheetEntryCreateDTO e = new TimeSheetEntryCreateDTO();
        e.setFromTime(LocalDateTime.of(2026, 12, 7, 9, 0));
        e.setToTime(LocalDateTime.of(2026, 12, 7, 10, 0));
        AddEntryDTO dto = new AddEntryDTO();
        dto.setTimeSheetId(100L);
        dto.setEntries(List.of(e));
        return dto;
    }

    @Test
    void addEntriesToSomeoneElsesSheetIsForbidden() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.addEntriesToTimeSheet(OTHER, addOneEntry()));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(timeSheetRepository, never()).save(any());
    }

    @Test
    void deleteEntriesFromSomeoneElsesSheetIsForbidden() {
        DeleteTimeSheetEntriesRequest req = new DeleteTimeSheetEntriesRequest();
        req.setEntryIds(List.of(1L));
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.deleteEntries(OTHER, 100L, req));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verifyNoInteractions(entryRepository);
    }

    @Test
    void updateEntriesOnSomeoneElsesSheetIsForbidden() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.updateEntries(OTHER, 100L, updateOf(1L)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void approvedSheetCannotBeEditedEvenByOwner() {
        sheet.setStatus(TimeSheet.Status.APPROVED);
        assertThrows(IllegalArgumentException.class, () -> service.updateEntries(OWNER, 100L, updateOf(1L)));
        verify(entryRepository, never()).save(any());
    }

    @Test
    void updateRejectsEntryFromAnotherTimesheet() {
        TimeSheet otherSheet = new TimeSheet();
        otherSheet.setId(999L);
        TimeSheetEntry foreign = new TimeSheetEntry();
        foreign.setId(55L);
        foreign.setTimeSheet(otherSheet);
        foreign.setFromTime(LocalDateTime.of(2026, 12, 7, 9, 0));
        foreign.setToTime(LocalDateTime.of(2026, 12, 7, 10, 0));
        when(entryRepository.findByTimeSheet_IdOrderByFromTimeAsc(100L)).thenReturn(List.of());
        when(entryRepository.findById(55L)).thenReturn(Optional.of(foreign));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntries(OWNER, 100L, updateOf(55L)));
        assertTrue(ex.getMessage().contains("does not belong"));
        verify(entryRepository, never()).save(any());
    }

    @Test
    void ownerCanDeleteOwnEntry() {
        TimeSheetEntry keep = entry(1L, 9);
        TimeSheetEntry drop = entry(2L, 11);
        sheet.getEntries().addAll(List.of(keep, drop));
        DeleteTimeSheetEntriesRequest req = new DeleteTimeSheetEntriesRequest();
        req.setEntryIds(List.of(2L));

        String msg = service.deleteEntries(OWNER, 100L, req);

        assertTrue(msg.startsWith("Selected entries deleted"));
        verify(entryRepository).deleteAll(List.of(drop));
        verify(timeSheetRepository).save(sheet);
    }

    private TimeSheetEntry entry(long id, int hour) {
        TimeSheetEntry e = new TimeSheetEntry();
        e.setId(id);
        e.setTimeSheet(sheet);
        e.setFromTime(LocalDateTime.of(2026, 12, 7, hour, 0));
        e.setToTime(LocalDateTime.of(2026, 12, 7, hour + 1, 0));
        return e;
    }

    private static TimeSheetUpdateRequest updateOf(long entryId) {
        TimeSheetUpdateRequest.EntryUpdateDto dto = new TimeSheetUpdateRequest.EntryUpdateDto();
        dto.setId(entryId);
        TimeSheetUpdateRequest req = new TimeSheetUpdateRequest();
        req.setEntries(List.of(dto));
        return req;
    }
}

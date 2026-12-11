package com.intranet.service;

import com.intranet.dto.AddEntryDTO;
import com.intranet.dto.DeleteTimeSheetEntriesRequest;
import com.intranet.dto.TimeSheetEntryCreateDTO;
import com.intranet.dto.TimeSheetUpdateRequest;
import com.intranet.entity.TimeSheet;
import com.intranet.entity.TimeSheetEntry;
import com.intranet.entity.WeekInfo;
import com.intranet.entity.WeeklyTimeSheetReview;
import com.intranet.repository.TimeSheetEntryRepo;
import com.intranet.repository.TimeSheetRepo;
import com.intranet.repository.WeeklyTimeSheetReviewRepo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Entry add / update / delete may only touch the caller's own timesheet, and only while the day
 * and its week are still editable (not APPROVED / PARTIALLY_APPROVED, not auto-generated).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TimeSheetServiceEditGuardTest {

    private static final long OWNER = 7L;
    private static final long SOMEONE_ELSE = 99L;
    private static final long TS_ID = 1L;
    private static final LocalDate TUESDAY = LocalDate.of(2026, 12, 8);

    @Mock private TimeSheetRepo timeSheetRepository;
    @Mock private TimeSheetEntryRepo entryRepository;
    @Mock private WeeklyTimeSheetReviewRepo weeklyTimeSheetReviewRepository;
    @Mock private TimesheetSettingsService timesheetSettingsService;

    @InjectMocks private TimeSheetService service;

    private TimeSheet timeSheet;
    private TimeSheetEntry entry;

    @BeforeEach
    void setUp() {
        // TimeSheetService also has one field-injected repository that @InjectMocks leaves null.
        ReflectionTestUtils.setField(service, "timeSheetEntryRepository", entryRepository);

        WeekInfo week = new WeekInfo();
        week.setId(50L);

        timeSheet = new TimeSheet();
        timeSheet.setId(TS_ID);
        timeSheet.setUserId(OWNER);
        timeSheet.setWorkDate(TUESDAY);
        timeSheet.setStatus(TimeSheet.Status.SUBMITTED);
        timeSheet.setWeekInfo(week);

        entry = entry(100L, 9, 18);
        entry.setTimeSheet(timeSheet);
        timeSheet.setEntries(new ArrayList<>(List.of(entry)));

        when(timeSheetRepository.findById(TS_ID)).thenReturn(Optional.of(timeSheet));
        when(entryRepository.findByTimeSheet_IdOrderByFromTimeAsc(TS_ID)).thenReturn(new ArrayList<>(List.of(entry)));
        when(weeklyTimeSheetReviewRepository.findByUserIdAndWeekInfo_Id(OWNER, 50L)).thenReturn(Optional.empty());
        when(timesheetSettingsService.getMinHoursFor(any())).thenReturn(new BigDecimal("8.00"));
    }

    // ---- ownership --------------------------------------------------------------------------

    @Test
    void addEntries_onSomeoneElsesTimesheet_isForbidden() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> service.addEntriesToTimeSheet(addRequest(18, 19), SOMEONE_ELSE));
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
        verify(timeSheetRepository, never()).save(any());
    }

    @Test
    void updateEntries_onSomeoneElsesTimesheet_isForbidden() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> service.updateEntries(TS_ID, updateRequest(100L), SOMEONE_ELSE));
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
        verify(entryRepository, never()).save(any());
    }

    @Test
    void deleteEntries_onSomeoneElsesTimesheet_isForbidden() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> service.deleteEntries(TS_ID, deleteRequest(100L), SOMEONE_ELSE));
        assertEquals(HttpStatus.FORBIDDEN, e.getStatusCode());
        verify(entryRepository, never()).deleteAll(any());
    }

    @Test
    void missingCurrentUser_isForbidden() {
        assertThrows(ResponseStatusException.class,
                () -> service.deleteEntries(TS_ID, deleteRequest(100L), null));
    }

    // ---- locks ------------------------------------------------------------------------------

    @Test
    void approvedDay_cannotBeEdited() {
        timeSheet.setStatus(TimeSheet.Status.APPROVED);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntries(TS_ID, updateRequest(100L), OWNER));
        assertTrue(e.getMessage().contains("APPROVED"));
    }

    @Test
    void partiallyApprovedDay_cannotBeEdited() {
        timeSheet.setStatus(TimeSheet.Status.PARTIALLY_APPROVED);
        assertThrows(IllegalArgumentException.class,
                () -> service.addEntriesToTimeSheet(addRequest(18, 19), OWNER));
    }

    @Test
    void dayInApprovedWeek_cannotBeDeleted() {
        WeeklyTimeSheetReview week = new WeeklyTimeSheetReview();
        week.setStatus(WeeklyTimeSheetReview.Status.PARTIALLY_APPROVED);
        when(weeklyTimeSheetReviewRepository.findByUserIdAndWeekInfo_Id(OWNER, 50L)).thenReturn(Optional.of(week));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.deleteEntries(TS_ID, deleteRequest(100L), OWNER));
        assertTrue(e.getMessage().contains("week"));
        verify(entryRepository, never()).deleteAll(any());
    }

    @Test
    void autoGeneratedHolidayOrLeaveDay_cannotBeEdited() {
        timeSheet.setAutoGenerated(true);
        assertThrows(IllegalArgumentException.class,
                () -> service.updateEntries(TS_ID, updateRequest(100L), OWNER));
    }

    // ---- entry must belong to the timesheet ------------------------------------------------

    @Test
    void updateEntries_withEntryFromAnotherTimesheet_isRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.updateEntries(TS_ID, updateRequest(555L), OWNER));
        assertTrue(e.getMessage().contains("does not belong"));
        verify(entryRepository, never()).save(any());
    }

    // ---- still allowed ----------------------------------------------------------------------

    @Test
    void rejectedOwnDay_canStillBeCorrected() {
        timeSheet.setStatus(TimeSheet.Status.REJECTED);
        String result = service.updateEntries(TS_ID, updateRequest(100L), OWNER);
        assertTrue(result.startsWith("Entries updated successfully"));
        verify(entryRepository).save(entry);
        verify(timeSheetRepository).save(timeSheet);
    }

    @Test
    void submittedOwnDay_canAddEntries() {
        String result = service.addEntriesToTimeSheet(addRequest(18, 19), OWNER);
        assertTrue(result.startsWith("Entries added successfully"));
        assertEquals(2, timeSheet.getEntries().size());
    }

    @Test
    void draftOwnDay_canDeleteEntries() {
        timeSheet.setStatus(TimeSheet.Status.DRAFT);
        TimeSheetEntry second = entry(101L, 18, 19);
        timeSheet.getEntries().add(second);

        String result = service.deleteEntries(TS_ID, deleteRequest(101L), OWNER);
        assertTrue(result.startsWith("Selected entries deleted"));
        verify(entryRepository).deleteAll(List.of(second));
    }

    @Test
    void deleteEntries_withoutIds_isRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> service.deleteEntries(TS_ID, new DeleteTimeSheetEntriesRequest(), OWNER));
    }

    // ---- helpers ----------------------------------------------------------------------------

    private static TimeSheetEntry entry(long id, int fromHour, int toHour) {
        TimeSheetEntry e = new TimeSheetEntry();
        e.setId(id);
        e.setProjectId(10L);
        e.setTaskId(20L);
        e.setFromTime(TUESDAY.atTime(fromHour, 0));
        e.setToTime(TUESDAY.atTime(toHour, 0));
        e.setHoursWorked(new BigDecimal(toHour - fromHour));
        return e;
    }

    private static AddEntryDTO addRequest(int fromHour, int toHour) {
        TimeSheetEntryCreateDTO dto = new TimeSheetEntryCreateDTO();
        dto.setProjectId(10L);
        dto.setTaskId(21L);
        dto.setFromTime(TUESDAY.atTime(fromHour, 0));
        dto.setToTime(TUESDAY.atTime(toHour, 0));
        AddEntryDTO req = new AddEntryDTO();
        req.setTimeSheetId(TS_ID);
        req.setEntries(List.of(dto));
        return req;
    }

    private static TimeSheetUpdateRequest updateRequest(long entryId) {
        TimeSheetUpdateRequest.EntryUpdateDto dto = new TimeSheetUpdateRequest.EntryUpdateDto();
        dto.setId(entryId);
        dto.setDescription("updated");
        dto.setFromTime(TUESDAY.atTime(9, 0));
        dto.setToTime(TUESDAY.atTime(18, 0));
        TimeSheetUpdateRequest req = new TimeSheetUpdateRequest();
        req.setEntries(List.of(dto));
        return req;
    }

    private static DeleteTimeSheetEntriesRequest deleteRequest(long entryId) {
        DeleteTimeSheetEntriesRequest req = new DeleteTimeSheetEntriesRequest();
        req.setEntryIds(List.of(entryId));
        return req;
    }
}

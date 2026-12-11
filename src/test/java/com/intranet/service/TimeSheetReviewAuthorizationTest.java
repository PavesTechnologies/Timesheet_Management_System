package com.intranet.service;

import com.intranet.dto.TimeSheetBulkReviewRequestDTO;
import com.intranet.dto.UserDTO;
import com.intranet.entity.TimeSheet;
import com.intranet.entity.TimeSheetEntry;
import com.intranet.entity.WeekInfo;
import com.intranet.repository.InternalProjectRepo;
import com.intranet.repository.TimeSheetRepo;
import com.intranet.repository.TimeSheetReviewRepo;
import com.intranet.repository.WeekInfoRepo;
import com.intranet.repository.WeeklyTimeSheetReviewRepo;
import com.intranet.service.email.managerReviews.TimeSheetNotificationService;
import com.intranet.util.cache.UserDirectoryService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** S3 (project-manager review) and S4 (internal review) authorization. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TimeSheetReviewAuthorizationTest {

    private static final long EMPLOYEE = 7L;
    private static final long PROJECT = 300L;

    @Mock private TimeSheetRepo timeSheetRepo;
    @Mock private TimeSheetReviewRepo reviewRepo;
    @Mock private WeeklyTimeSheetReviewRepo weeklyReviewRepo;
    @Mock private WeekInfoRepo weekInfoRepo;
    @Mock private TimeSheetNotificationService timeSheetNotificationService;
    @Mock private UserDirectoryService userDirectoryService;
    @Mock private InternalProjectRepo internalProjectRepo;
    @Mock private TeamScopeService teamScopeService;
    @Mock private RestTemplate restTemplate;

    @InjectMocks private TimeSheetReviewService service;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "restTemplate", restTemplate);
        ReflectionTestUtils.setField(service, "pmsBaseUrl", "http://pms.test");
    }

    private static TimeSheet sheet(long id, long userId) {
        WeekInfo week = new WeekInfo();
        week.setId(1L);
        week.setStartDate(LocalDate.now().minusDays(3));
        week.setEndDate(LocalDate.now());
        TimeSheetEntry e = new TimeSheetEntry();
        e.setProjectId(PROJECT);
        TimeSheet ts = new TimeSheet();
        ts.setId(id);
        ts.setUserId(userId);
        ts.setWeekInfo(week);
        ts.setStatus(TimeSheet.Status.SUBMITTED);
        ts.setEntries(new ArrayList<>(List.of(e)));
        e.setTimeSheet(ts);
        return ts;
    }

    private static TimeSheetBulkReviewRequestDTO approve(Long userId, Long... ids) {
        TimeSheetBulkReviewRequestDTO dto = new TimeSheetBulkReviewRequestDTO();
        dto.setTimesheetIds(List.of(ids));
        dto.setStatus("APPROVED");
        dto.setUserId(userId);
        return dto;
    }

    @SuppressWarnings("unchecked")
    private void pmsReturns(List<Map<String, Object>> projects) {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class),
                any(ParameterizedTypeReference.class)))
                .thenReturn(ResponseEntity.ok(projects));
    }

    private static Map<String, Object> projectOwnedBy(long ownerId) {
        return Map.of("id", PROJECT, "owner", Map.of("id", ownerId));
    }

    // ---------------- S3 ----------------

    @Test
    void s3_reviewerWhoDoesNotOwnTheProjectIsForbidden() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));
        pmsReturns(List.of(projectOwnedBy(99L)));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.reviewMultipleTimesheets(42L, approve(EMPLOYEE, 10L)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s3_pmsUnavailableIs503AndNothingReviewed() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));
        pmsReturns(List.of());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.reviewMultipleTimesheets(42L, approve(EMPLOYEE, 10L)));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s3_userIdNotMatchingSheetsIsBadRequest() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));

        assertThrows(IllegalArgumentException.class,
                () -> service.reviewMultipleTimesheets(42L, approve(12345L, 10L)));
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s3_sheetsOfDifferentUsersAreRejected() {
        when(timeSheetRepo.findAllById(List.of(10L, 11L)))
                .thenReturn(List.of(sheet(10L, EMPLOYEE), sheet(11L, 8L)));

        assertThrows(IllegalArgumentException.class,
                () -> service.reviewMultipleTimesheets(42L, approve(null, 10L, 11L)));
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s3_projectOwnerPassesTheOwnershipCheck() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));
        pmsReturns(List.of(projectOwnedBy(42L)));

        // Past the ownership check the real flow continues; a failure here must not be a 403.
        try {
            service.reviewMultipleTimesheets(42L, approve(EMPLOYEE, 10L));
        } catch (ResponseStatusException e) {
            fail("Owner must not be rejected: " + e.getReason());
        } catch (RuntimeException ignored) {
            // later steps (mocks returning defaults) are out of scope for this test
        }
        verify(reviewRepo, atLeastOnce()).save(any());
    }

    // ---------------- S4 ----------------

    private static UserDTO reviewer() {
        UserDTO u = new UserDTO();
        u.setId(42L);
        u.setEmployee_id("E42");
        return u;
    }

    @Test
    void s4_reviewerWhoIsNotTheReportingManagerIsForbidden() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
                .when(teamScopeService).assertIsDirectReport(any(), eq(EMPLOYEE));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.reviewInternalTimesheets(reviewer(), approve(EMPLOYEE, 10L)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s4_userIdIsTakenFromSheetsNotFromRequest() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));

        assertThrows(IllegalArgumentException.class,
                () -> service.reviewInternalTimesheets(reviewer(), approve(12345L, 10L)));
        verify(teamScopeService, never()).assertIsDirectReport(any(), any());
        verify(reviewRepo, never()).save(any());
    }

    @Test
    void s4_directReportIsCheckedAgainstTheSheetOwner() {
        when(timeSheetRepo.findAllById(List.of(10L))).thenReturn(List.of(sheet(10L, EMPLOYEE)));
        try {
            service.reviewInternalTimesheets(reviewer(), approve(null, 10L));
        } catch (RuntimeException ignored) {
            // later steps are out of scope here
        }
        verify(teamScopeService).assertIsDirectReport(any(), eq(EMPLOYEE));
    }
}

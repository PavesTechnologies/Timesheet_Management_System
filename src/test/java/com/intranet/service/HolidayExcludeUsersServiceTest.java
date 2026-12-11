package com.intranet.service;

import com.intranet.dto.HolidayExcludeUsersRequestDTO;
import com.intranet.dto.UserDTO;
import com.intranet.entity.HolidayExcludeUsers;
import com.intranet.repository.HolidayExcludeUsersRepo;
import com.intranet.repository.TimeSheetRepo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HolidayExcludeUsersServiceTest {

    @Mock private TeamScopeService teamScopeService;
    @Mock private TimeSheetRepo timeSheetRepo;
    @Mock private HolidayExcludeUsersRepo repository;
    @Mock private com.intranet.util.cache.UserDirectoryService userDirectoryService;

    @InjectMocks private HolidayExcludeUsersService service;

    @org.junit.jupiter.api.BeforeEach
    void wireFieldInjectedRepo() {
        // `repository` is @Autowired field-injected; @InjectMocks only uses the constructor here.
        org.springframework.test.util.ReflectionTestUtils.setField(service, "repository", repository);
    }

    private static UserDTO manager() {
        UserDTO u = new UserDTO();
        u.setId(10L);
        return u;
    }

    private static HolidayExcludeUsersRequestDTO request(Long userId) {
        HolidayExcludeUsersRequestDTO r = new HolidayExcludeUsersRequestDTO();
        r.setUserId(userId);
        r.setHolidayDate(LocalDate.of(2026, 12, 25));
        r.setReason("Release support");
        return r;
    }

    @Test
    void createsWhenTargetIsInTeam() {
        assertEquals("Holiday exclusion created successfully", service.createHolidayExclude(manager(), request(5L)));
        verify(teamScopeService).assertCanManageUser(any(), eq(5L));
        verify(repository).save(any(HolidayExcludeUsers.class));
    }

    @Test
    void rejectsAndSavesNothingWhenTargetOutsideTeam() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
                .when(teamScopeService).assertCanManageUser(any(), eq(99L));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.createHolidayExclude(manager(), request(99L)));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(repository, never()).save(any());
    }

    @Test
    void nullUserIdIsBadRequest() {
        assertThrows(IllegalArgumentException.class, () -> service.createHolidayExclude(manager(), request(null)));
        verifyNoInteractions(teamScopeService);
        verify(repository, never()).save(any());
    }

    private static <T> T eq(T v) { return org.mockito.ArgumentMatchers.eq(v); }
}

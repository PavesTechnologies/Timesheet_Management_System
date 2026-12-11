package com.intranet.service;

import com.intranet.dto.UserDTO;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TeamScopeServiceTest {

    /** Test double: fixed authorities and team lookups, no HTTP. */
    private static TeamScopeService scope(Set<String> authorities, Set<Long> projectMembers,
                                          Set<Long> directReports, boolean lookupsFail) {
        return new TeamScopeService(null) {
            @Override protected Set<String> currentAuthorities() { return authorities; }
            @Override protected HttpEntity<Void> currentAuthEntity() { return new HttpEntity<>(new HttpHeaders()); }
            @Override public Set<Long> projectMemberIds(HttpEntity<Void> auth) {
                if (lookupsFail) throw new ResourceAccessException("PMS down");
                return projectMembers;
            }
            @Override public Set<Long> directReportIds(HttpEntity<Void> auth, String empId) {
                if (lookupsFail) throw new ResourceAccessException("EOS down");
                return directReports;
            }
        };
    }

    private static UserDTO caller() {
        UserDTO u = new UserDTO();
        u.setId(1L);
        u.setEmployee_id("E1");
        return u;
    }

    @Test
    void adminMayTargetAnyone() {
        assertDoesNotThrow(() -> scope(Set.of(TeamScopeService.ADMIN), Set.of(), Set.of(), false)
                .assertCanManageUser(caller(), 999L));
    }

    @Test
    void projectManagerMayTargetProjectMember() {
        assertDoesNotThrow(() -> scope(Set.of(TeamScopeService.PROJECT_MANAGER), Set.of(5L), Set.of(), false)
                .assertCanManageUser(caller(), 5L));
    }

    @Test
    void projectManagerCannotTargetNonMember() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.PROJECT_MANAGER), Set.of(5L), Set.of(6L), false)
                        .assertCanManageUser(caller(), 6L));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void reportingManagerMayTargetDirectReport() {
        assertDoesNotThrow(() -> scope(Set.of(TeamScopeService.REPORTING_MANAGER), Set.of(), Set.of(7L), false)
                .assertCanManageUser(caller(), 7L));
    }

    @Test
    void reportingManagerCannotTargetNonReport() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.REPORTING_MANAGER), Set.of(8L), Set.of(7L), false)
                        .assertCanManageUser(caller(), 8L));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void managerCannotTargetSelfUnlessInOwnTeam() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.PROJECT_MANAGER, TeamScopeService.REPORTING_MANAGER),
                        Set.of(5L), Set.of(7L), false)
                        .assertCanManageUser(caller(), 1L));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void lookupOutageIs503NotForbidden() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.PROJECT_MANAGER), Set.of(), Set.of(), true)
                        .assertCanManageUser(caller(), 5L));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
    }

    @Test
    void directReportCheckPassesForReport() {
        assertDoesNotThrow(() -> scope(Set.of(TeamScopeService.REPORTING_MANAGER), Set.of(), Set.of(7L), false)
                .assertIsDirectReport(caller(), 7L));
    }

    @Test
    void directReportCheckIgnoresProjectMembership() {
        // A PM-only relationship is not enough for internal review.
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.REPORTING_MANAGER, TeamScopeService.PROJECT_MANAGER),
                        Set.of(5L), Set.of(7L), false)
                        .assertIsDirectReport(caller(), 5L));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
    }

    @Test
    void directReportCheckAdminBypass() {
        assertDoesNotThrow(() -> scope(Set.of(TeamScopeService.ADMIN), Set.of(), Set.of(), false)
                .assertIsDirectReport(caller(), 999L));
    }

    @Test
    void directReportCheckEosOutageIs503() {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () ->
                scope(Set.of(TeamScopeService.REPORTING_MANAGER), Set.of(), Set.of(), true)
                        .assertIsDirectReport(caller(), 7L));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ex.getStatusCode());
    }

    @Test
    void nullTargetIsBadRequest() {
        assertThrows(IllegalArgumentException.class, () ->
                scope(Set.of(TeamScopeService.ADMIN), Set.of(), Set.of(), false)
                        .assertCanManageUser(caller(), null));
    }
}

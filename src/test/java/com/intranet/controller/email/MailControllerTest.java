package com.intranet.controller.email;

import com.intranet.dto.UserDTO;
import com.intranet.service.TeamScopeService;
import com.intranet.service.email.usertoManger.EmailService;
import com.intranet.util.cache.UserDirectoryService;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** S6: /send_reminder may only email users in the caller's team. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MailControllerTest {

    @Mock private EmailService emailService;
    @Mock private TeamScopeService teamScopeService;
    @Mock private UserDirectoryService userDirectoryService;
    @Mock private HttpServletRequest request;

    @InjectMocks private MailController controller;

    private final UserDTO caller = new UserDTO();

    @BeforeEach
    void setUp() {
        caller.setId(42L);
        when(request.getHeader("Authorization")).thenReturn("Bearer t");
        when(userDirectoryService.fetchAllUsers("Bearer t")).thenReturn(Map.of(
                1L, Map.of("email", "alice@corp.com"),
                2L, Map.of("email", "bob@corp.com")));
        when(teamScopeService.isAdmin()).thenReturn(false);
        when(teamScopeService.teamMemberIds(any())).thenReturn(Set.of(1L));
    }

    @Test
    void sendsToTeamMembers() {
        ResponseEntity<String> res = controller.sendReminders(caller, List.of("Alice@corp.com"), request);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        verify(emailService).sendReminderEmails(List.of("alice@corp.com"));
    }

    @Test
    void refusesWholeBatchIfAnyRecipientOutsideTeam() {
        ResponseEntity<String> res = controller.sendReminders(caller,
                List.of("alice@corp.com", "bob@corp.com"), request);
        assertEquals(HttpStatus.FORBIDDEN, res.getStatusCode());
        verifyNoInteractions(emailService);
    }

    @Test
    void refusesUnknownAddress() {
        ResponseEntity<String> res = controller.sendReminders(caller, List.of("attacker@evil.com"), request);
        assertEquals(HttpStatus.FORBIDDEN, res.getStatusCode());
        verifyNoInteractions(emailService);
    }

    @Test
    void adminMayRemindAnyKnownUser() {
        when(teamScopeService.isAdmin()).thenReturn(true);
        ResponseEntity<String> res = controller.sendReminders(caller,
                List.of("alice@corp.com", "bob@corp.com"), request);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        verify(emailService).sendReminderEmails(any());
    }

    @Test
    void directoryOutageIs503() {
        when(userDirectoryService.fetchAllUsers("Bearer t")).thenReturn(Map.of());
        ResponseEntity<String> res = controller.sendReminders(caller, List.of("alice@corp.com"), request);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, res.getStatusCode());
        verifyNoInteractions(emailService);
    }
}

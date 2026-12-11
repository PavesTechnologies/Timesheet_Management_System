package com.intranet.controller.email;

import lombok.RequiredArgsConstructor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import com.intranet.dto.UserDTO;
import com.intranet.security.CurrentUser;
import com.intranet.service.TeamScopeService;
import com.intranet.service.email.usertoManger.EmailService;
import com.intranet.util.cache.UserDirectoryService;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/api/timesheet")
@RequiredArgsConstructor
public class MailController {

    /** Upper bound on one reminder batch; a manager's team is far smaller than this. */
    static final int MAX_RECIPIENTS = 200;

    private final EmailService emailService;
    private final TeamScopeService teamScopeService;
    private final UserDirectoryService userDirectoryService;

    @PreAuthorize("hasAuthority('APPROVE_TIMESHEET')")
    @PostMapping("/send_reminder")
    @Operation(summary = "Send reminder emails to users who have not logged their timesheet for 15 days.")
    public ResponseEntity<String> sendReminders(@CurrentUser UserDTO caller,
                                                @RequestBody List<String> emailList,
                                                HttpServletRequest request) {
        if (emailList == null || emailList.isEmpty()) {
            return ResponseEntity.badRequest().body("Email list cannot be empty ❌");
        }

        // Normalise + de-duplicate.
        Set<String> requested = emailList.stream()
                .filter(Objects::nonNull)
                .map(e -> e.trim().toLowerCase(Locale.ROOT))
                .filter(e -> !e.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (requested.isEmpty()) {
            return ResponseEntity.badRequest().body("Email list cannot be empty ❌");
        }
        if (requested.size() > MAX_RECIPIENTS) {
            return ResponseEntity.badRequest().body("Too many recipients (max " + MAX_RECIPIENTS + ")");
        }

        // S6: only known users in the caller's team may be emailed (admins: any known user).
        Map<Long, Map<String, Object>> directory =
                userDirectoryService.fetchAllUsers(request.getHeader("Authorization"));
        if (directory.isEmpty()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("Could not load the user directory; please try again");
        }

        Set<Long> allowedIds;
        try {
            allowedIds = teamScopeService.isAdmin() ? directory.keySet() : teamScopeService.teamMemberIds(caller);
        } catch (ResponseStatusException e) {
            return ResponseEntity.status(e.getStatusCode()).body(e.getReason());
        }

        Set<String> allowedEmails = directory.entrySet().stream()
                .filter(en -> allowedIds.contains(en.getKey()))
                .map(en -> en.getValue().get("email"))
                .filter(Objects::nonNull)
                .map(e -> e.toString().trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());

        long rejected = requested.stream().filter(e -> !allowedEmails.contains(e)).count();
        if (rejected > 0) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(rejected + " of " + requested.size()
                            + " recipient(s) are not in your team; no reminders were sent");
        }

        emailService.sendReminderEmails(List.copyOf(requested));
        return ResponseEntity.ok("Reminder emails sent successfully to " + requested.size() + " recipients ✅");
    }
}

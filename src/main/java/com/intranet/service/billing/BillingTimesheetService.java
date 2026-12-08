package com.intranet.service.billing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.intranet.dto.billing.BillingSnapshotResponseDTO;
import com.intranet.dto.billing.BillingTimesheetItemDTO;
import com.intranet.entity.TimeSheet;
import com.intranet.repository.TimeSheetEntryRepo;
import com.intranet.util.cache.UserDirectoryService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class BillingTimesheetService {

    private final TimeSheetEntryRepo timeSheetEntryRepo;
    private final UserDirectoryService userDirectoryService;

    public BillingSnapshotResponseDTO getApprovedBillableTimesheets(
            Long projectId, LocalDate startDate, LocalDate endDate) {

        String authHeader = getAuthorizationHeader();

        Map<Long, Map<String, Object>> userDirectory =
                userDirectoryService.fetchAllUsers(authHeader);

        List<Object[]> rows = timeSheetEntryRepo.findApprovedBillableTimesheetsByProjectAndDateRange(
                projectId, TimeSheet.Status.APPROVED, startDate, endDate);

        // UMS's user listing carries no role, so roles are fetched per user (cached, and only
        // for the handful of resources that actually booked time in this billing period).
        Map<Long, String> rolesByUserId = resolveRoles(rows, authHeader);

        List<BillingTimesheetItemDTO> timesheets = rows.stream()
                .map(row -> {
                    Long timesheetId = ((Number) row[0]).longValue();
                    Long userId = row[1] != null ? ((Number) row[1]).longValue() : null;
                    LocalDate workDate = (LocalDate) row[2];
                    BigDecimal hours = row[3] != null ? (BigDecimal) row[3] : BigDecimal.ZERO;
                    TimeSheet.Status approvalStatus = row[4] != null ? (TimeSheet.Status) row[4] : TimeSheet.Status.APPROVED;

                    Map<String, Object> user = userDirectory.get(userId);
                    String resourceName = user != null && user.get("name") != null
                            ? user.get("name").toString()
                            : "Unknown Resource";
                    String role = resolveRole(rolesByUserId.get(userId), user);

                    return new BillingTimesheetItemDTO(
                            String.valueOf(timesheetId),
                            userId,
                            resourceName,
                            workDate,
                            hours,
                            role,
                            approvalStatus.name());
                })
                .collect(Collectors.toCollection(ArrayList::new));

        BillingSnapshotResponseDTO response = new BillingSnapshotResponseDTO();
        response.setProjectId(projectId);
        response.setBillingPeriodStart(startDate);
        response.setBillingPeriodEnd(endDate);
        response.setTimesheets(timesheets);

        return response;
    }

    /**
     * Role per user id for the resources on these rows, from UMS
     * {@code /admin/users/{id}/roles}. One call per distinct user, and the
     * result is cached in {@code userRoleCache}, so a billing period with
     * seven timesheets from two people costs at most two UMS calls.
     */
    private Map<Long, String> resolveRoles(List<Object[]> rows, String authHeader) {
        Set<Long> userIds = rows.stream()
                .map(row -> row[1])
                .filter(Objects::nonNull)
                .map(value -> ((Number) value).longValue())
                .collect(Collectors.toSet());

        Map<Long, String> roles = new HashMap<>();
        for (Long userId : userIds) {
            String role = userDirectoryService.fetchUserRole(userId, authHeader);
            if (role != null && !role.isBlank()) {
                roles.put(userId, role.trim());
            }
        }
        return roles;
    }

    /**
     * The user's UMS role, falling back to anything the user directory happens
     * to carry, and only then to "Unknown" — never a silent blank, since AR
     * uses this value to look up ROLE_BASED rate cards.
     */
    private static String resolveRole(String umsRole, Map<String, Object> directoryUser) {
        if (umsRole != null && !umsRole.isBlank()) {
            return umsRole.trim();
        }

        Object directoryRole = directoryUser == null ? null : directoryUser.get("role");
        if (directoryRole != null && !directoryRole.toString().isBlank()) {
            return directoryRole.toString().trim();
        }

        return "Unknown";
    }

    private String getAuthorizationHeader() {
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs == null) {
            return null;
        }

        HttpServletRequest request = attrs.getRequest();
        return request.getHeader("Authorization");
    }
}

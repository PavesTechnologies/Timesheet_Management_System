package com.intranet.service;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import com.intranet.dto.UserDTO;
import com.intranet.util.PmsProjectUtils;

import lombok.RequiredArgsConstructor;

/**
 * Single source of truth for "is this user in the caller's team?".
 *
 * <ul>
 *   <li>Project-manager team = members of PMS projects the caller owns ({@code /projects/owner}).</li>
 *   <li>Reporting-manager team = the caller's direct reports in EOS
 *       ({@code /hr/reporting-manager/{empId}/employees}).</li>
 *   <li>{@code TIMESHEET_ADMIN} may act on anyone.</li>
 * </ul>
 *
 * The UI dropdowns are already scoped by these same lookups; this class lets the backend
 * enforce them instead of trusting the {@code userId} sent in a request body.
 */
@Service
@RequiredArgsConstructor
public class TeamScopeService {

    public static final String ADMIN = "TIMESHEET_ADMIN";
    public static final String PROJECT_MANAGER = "APPROVE_TIMESHEET";
    public static final String REPORTING_MANAGER = "REVIEW_INTERNAL_TIMESHEET";

    private static final String NO_OBS_EMP_ID = "No OBS User UUID";

    private final RestTemplate restTemplate;

    @Value("${pms.api.base-url}")
    private String pmsBaseUrl;

    @Value("${eos.api.base-url}")
    private String eosBaseUrl;

    // ------------------------------------------------------------------
    // Team lookups
    // ------------------------------------------------------------------

    /** Member ids of every PMS project the caller (identified by the bearer token) owns. */
    public Set<Long> projectMemberIds(HttpEntity<Void> auth) {
        String url = String.format("%s/projects/owner", pmsBaseUrl);
        ResponseEntity<List<Map<String, Object>>> response = restTemplate.exchange(
                url, HttpMethod.GET, auth, new ParameterizedTypeReference<List<Map<String, Object>>>() {});
        return PmsProjectUtils.extractMemberIds(response.getBody());
    }

    /**
     * Direct reports of the given reporting manager in EOS. Returns an empty set when the
     * manager has no usable employee id.
     *
     * @throws RestClientException when EOS cannot be reached or answers with an error
     */
    @SuppressWarnings("unchecked")
    public Set<Long> directReportIds(HttpEntity<Void> auth, String managerEmpId) {
        if (managerEmpId == null || managerEmpId.isBlank() || NO_OBS_EMP_ID.equals(managerEmpId)) {
            return Collections.emptySet();
        }
        String url = String.format("%s/hr/reporting-manager/%s/employees", eosBaseUrl, managerEmpId);
        ResponseEntity<Map<String, Object>> res = restTemplate.exchange(
                url, HttpMethod.GET, auth, new ParameterizedTypeReference<Map<String, Object>>() {});

        Map<String, Object> body = res.getBody();
        if (body == null || !(body.get("employees") instanceof List<?>)) {
            return Collections.emptySet();
        }
        List<Map<String, Object>> employees = (List<Map<String, Object>>) body.get("employees");
        return employees.stream()
                .filter(e -> e != null && e.get("employee_id") != null)
                .map(e -> e.get("employee_id"))
                .map(id -> id instanceof Number n ? n.longValue() : Long.parseLong(id.toString().trim()))
                .collect(Collectors.toSet());
    }

    // ------------------------------------------------------------------
    // Enforcement
    // ------------------------------------------------------------------

    /**
     * Throws 403 unless the caller may act on {@code targetUserId}: admins may act on anyone,
     * project managers on members of projects they own, reporting managers on their direct
     * reports. Throws 503 if the team could not be looked up and no other rule allowed it, so
     * an outage of PMS or EOS is not reported as "not in your team".
     */
    public void assertCanManageUser(UserDTO caller, Long targetUserId) {
        if (caller == null || caller.getId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Caller is not authenticated");
        }
        if (targetUserId == null) {
            throw new IllegalArgumentException("userId is required");
        }

        Set<String> authorities = currentAuthorities();
        if (authorities.contains(ADMIN)) {
            return;
        }

        HttpEntity<Void> auth = currentAuthEntity();
        boolean lookupFailed = false;

        if (authorities.contains(PROJECT_MANAGER)) {
            try {
                if (projectMemberIds(auth).contains(targetUserId)) return;
            } catch (RestClientException e) {
                lookupFailed = true;
            }
        }
        if (authorities.contains(REPORTING_MANAGER)) {
            try {
                if (directReportIds(auth, caller.getEmployee_id()).contains(targetUserId)) return;
            } catch (RestClientException | NumberFormatException e) {
                lookupFailed = true;
            }
        }

        if (lookupFailed) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not verify team membership right now; please try again");
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "You can only perform this action for users in your team");
    }

    /**
     * Everyone the caller manages: PMS project members (if a project manager) plus EOS direct
     * reports (if a reporting manager). Not meaningful for admins; check {@link #isAdmin()} first.
     *
     * @throws ResponseStatusException 503 if a lookup the caller qualifies for fails
     */
    public Set<Long> teamMemberIds(UserDTO caller) {
        Set<String> authorities = currentAuthorities();
        HttpEntity<Void> auth = currentAuthEntity();
        Set<Long> team = new java.util.HashSet<>();
        try {
            if (authorities.contains(PROJECT_MANAGER)) team.addAll(projectMemberIds(auth));
            if (authorities.contains(REPORTING_MANAGER) && caller != null) {
                team.addAll(directReportIds(auth, caller.getEmployee_id()));
            }
        } catch (RestClientException | NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not verify team membership right now; please try again");
        }
        return team;
    }

    /** True when the current caller holds {@code TIMESHEET_ADMIN}. */
    public boolean isAdmin() {
        return currentAuthorities().contains(ADMIN);
    }

    /**
     * Throws 403 unless {@code targetUserId} is one of the caller's EOS direct reports.
     * Admins always pass. Throws 503 if EOS cannot be reached.
     */
    public void assertIsDirectReport(UserDTO caller, Long targetUserId) {
        if (caller == null || caller.getId() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Caller is not authenticated");
        }
        if (targetUserId == null) {
            throw new IllegalArgumentException("userId is required");
        }
        if (isAdmin()) {
            return;
        }
        Set<Long> reports;
        try {
            reports = directReportIds(currentAuthEntity(), caller.getEmployee_id());
        } catch (RestClientException | NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Could not verify reporting line right now; please try again");
        }
        if (!reports.contains(targetUserId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "You can only review timesheets of your direct reports");
        }
    }

    // ------------------------------------------------------------------
    // Request-context helpers
    // ------------------------------------------------------------------

    protected Set<String> currentAuthorities() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) return Collections.emptySet();
        Collection<? extends GrantedAuthority> granted = authentication.getAuthorities();
        return granted.stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    protected HttpEntity<Void> currentAuthEntity() {
        HttpHeaders headers = new HttpHeaders();
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            String authHeader = attrs.getRequest().getHeader("Authorization");
            if (authHeader != null && !authHeader.isBlank()) {
                headers.set("Authorization", authHeader);
            }
        }
        return new HttpEntity<>(headers);
    }
}

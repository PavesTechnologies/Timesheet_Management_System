package com.intranet.util.cache;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import lombok.RequiredArgsConstructor;

import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class UserDirectoryService {

    @Value("${ums.api.base-url}")
    private String umsBaseUrl;

    private final RestTemplate restTemplate = new RestTemplate();

    private static final int UMS_PAGE_SIZE = 500;
    private static final int UMS_MAX_PAGES = 200;

    /**
     * Fetch all users from UMS and return a user cache:
     * key = userId, value = Map with "name", "email", etc.
     * <p>
     * Empty results (UMS failure, no users) are not cached, so a transient
     * UMS outage cannot make every later billing response show "Unknown".
     */
    @Cacheable(value = "userCache", key = "'allUsers'", unless = "#result == null || #result.isEmpty()")
    public Map<Long, Map<String, Object>> fetchAllUsers(String authHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", authHeader);
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        // Walk every page: a single page of 500 misses any user beyond it.
        // Stops on the first empty page, so a UMS that caps the page size still works.
        Map<Long, Map<String, Object>> directory = new HashMap<>();
        try {
            for (int page = 1; page <= UMS_MAX_PAGES; page++) {
                String umsUrl = String.format("%s/admin/users?page=%d&limit=%d",
                        umsBaseUrl, page, UMS_PAGE_SIZE);

                ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                        umsUrl, HttpMethod.GET, entity,
                        new ParameterizedTypeReference<>() {}
                );

                Map<String, Object> body = response.getBody();
                if (body == null || !(body.get("users") instanceof List<?> users) || users.isEmpty()) {
                    break;
                }

                for (Object item : users) {
                    if (!(item instanceof Map<?, ?> raw)) continue;
                    Long userId = toLong(raw.get("user_id"));
                    // One malformed row must not discard the whole directory.
                    if (userId == null) continue;
                    directory.putIfAbsent(userId, toUserMap(raw));
                }
            }
            return directory;

        } catch (Exception e) {
            System.err.println("⚠️ Failed to fetch users from UMS: " + e.getMessage());
            // Return nothing rather than a partial directory: a partial result is non-empty,
            // so @Cacheable would keep it and it would stay wrong until restart.
            return Collections.emptyMap();
        }
    }

    private static Long toLong(Object value) {
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String text(Map<?, ?> user, String key) {
        Object value = user.get(key);
        return value == null ? "" : value.toString().trim();
    }

    private Map<String, Object> toUserMap(Map<?, ?> user) {
        String fullName = (text(user, "first_name") + " " + text(user, "last_name")).trim();
        String email = text(user, "mail");

        Map<String, Object> userMap = new HashMap<>();
        userMap.put("name", fullName.isEmpty() ? "Unknown User" : fullName);
        userMap.put("email", email.isEmpty() ? "unknown@example.com" : email);
        userMap.put("role", extractRole(user));
        return userMap;
    }

    public List<Map<String, Object>> fetchAllUsers2(String authHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", authHeader);
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        String umsUrl = String.format("%s/admin/users?page=1&limit=500", umsBaseUrl);

        try {
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    umsUrl, HttpMethod.GET, entity,
                    new ParameterizedTypeReference<>() {}
            );

            Map<String, Object> body = response.getBody();
            if (body == null || !body.containsKey("users")) return List.of();

            List<Map<String, Object>> users = (List<Map<String, Object>>) body.get("users");

            return users.stream()
                    .map(u -> {
                        Long id = ((Number) u.get("user_id")).longValue();
                        String firstName = (String) u.getOrDefault("first_name", "");
                        String lastName = (String) u.getOrDefault("last_name", "");
                        String fullName = (firstName + " " + lastName).trim();
                        String email = (String) u.getOrDefault("mail", "unknown@example.com");

                        Map<String, Object> userMap = new HashMap<>();
                        userMap.put("id", id);
                        userMap.put("name", fullName.isEmpty() ? "Unknown User" : fullName);
                        userMap.put("email", email);
                        userMap.put("role", extractRole(u));
                        return userMap;
                    })
                    .collect(Collectors.toList());

        } catch (Exception e) {
            System.err.println("⚠️ Failed to fetch users from UMS: " + e.getMessage());
            return List.of();
        }
        }

    /**
     * Fetch the role of one user from UMS.
     * <p>
     * UMS's {@code /admin/users} listing carries no role at all (user_id,
     * first_name, last_name, mail, contact, is_active only), so roles have to
     * come from the per-user endpoint {@code /admin/users/{id}/roles}, which
     * answers {@code {"roles": ["Developer", ...]}}. Without this call every
     * billing timesheet reported its role as "Unknown".
     * <p>
     * Returns {@code null} when the user has no role or UMS cannot be reached;
     * null is never cached, so a transient outage does not stick.
     */
    @Cacheable(value = "userRoleCache", key = "#userId", unless = "#result == null")
    public String fetchUserRole(Long userId, String authHeader) {
        if (userId == null) {
            return null;
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", authHeader);
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        String umsUrl = String.format("%s/admin/users/%d/roles", umsBaseUrl, userId);

        try {
            ResponseEntity<Map<String, Object>> response = restTemplate.exchange(
                    umsUrl, HttpMethod.GET, entity,
                    new ParameterizedTypeReference<>() {}
            );

            Map<String, Object> body = response.getBody();
            return body == null ? null : firstRoleName(body.get("roles"));

        } catch (Exception e) {
            System.err.println("⚠️ Failed to fetch roles for user " + userId + " from UMS: " + e.getMessage());
            return null;
        }
    }

    /**
     * First usable role name from a UMS roles payload. Accepts a list of plain
     * names ({@code ["Developer"]}) or of role objects
     * ({@code [{"role_name": "Developer"}]}).
     */
    private static String firstRoleName(Object roles) {
        if (!(roles instanceof List<?> roleList)) {
            return null;
        }

        for (Object role : roleList) {
            if (role instanceof String roleText && !roleText.isBlank()) {
                return roleText.trim();
            }
            if (role instanceof Map<?, ?> roleMap) {
                String name = text(roleMap, "role_name");
                if (name.isEmpty()) {
                    name = text(roleMap, "name");
                }
                if (!name.isEmpty()) {
                    return name;
                }
            }
        }
        return null;
    }

    private String extractRole(Map<?, ?> user) {
        Object role = user.get("role");
        if (role instanceof String roleText && !roleText.isBlank()) {
            return roleText;
        }

        Object roleName = user.get("role_name");
        if (roleName instanceof String roleNameText && !roleNameText.isBlank()) {
            return roleNameText;
        }

        Object roles = user.get("roles");
        if (roles instanceof List<?> roleList && !roleList.isEmpty()) {
            Object firstRole = roleList.get(0);
            if (firstRole instanceof String firstRoleText && !firstRoleText.isBlank()) {
                return firstRoleText;
            }
        }

        return "Unknown";
    }

}

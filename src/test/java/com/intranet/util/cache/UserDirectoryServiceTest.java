package com.intranet.util.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.springframework.http.MediaType;

/**
 * Covers the directory lookup behind the billing endpoint's resourceName/role:
 * when it returns nothing for a user, TMS sends "Unknown Resource"/"Unknown"
 * and AR stores that verbatim.
 */
class UserDirectoryServiceTest {

    private static final String BASE_URL = "http://ums.test";
    private static final ObjectMapper JSON = new ObjectMapper();

    private UserDirectoryService service;
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        service = new UserDirectoryService();
        ReflectionTestUtils.setField(service, "umsBaseUrl", BASE_URL);
        RestTemplate restTemplate = (RestTemplate) ReflectionTestUtils.getField(service, "restTemplate");
        server = MockRestServiceServer.createServer(restTemplate);
    }

    private String usersPage(List<Map<String, Object>> users) throws Exception {
        return JSON.writeValueAsString(Map.of("users", users));
    }

    private Map<String, Object> user(Object id, String first, String last, String role) {
        Map<String, Object> u = new HashMap<>();
        u.put("user_id", id);
        u.put("first_name", first);
        u.put("last_name", last);
        u.put("mail", first + "@test.com");
        u.put("role", role);
        return u;
    }

    private void expectPage(int page, String body) {
        server.expect(requestTo(BASE_URL + "/admin/users?page=" + page + "&limit=500"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }

    /** A user beyond the first page used to resolve to "Unknown Resource". */
    @Test
    void fetchesEveryPageSoLaterUsersStillResolve() throws Exception {
        List<Map<String, Object>> firstPage = new ArrayList<>();
        for (int i = 1; i <= 500; i++) {
            firstPage.add(user((long) i, "User" + i, "Last", "Developer"));
        }
        expectPage(1, usersPage(firstPage));
        expectPage(2, usersPage(List.of(user(777L, "Jane", "Doe", "Tester"))));
        expectPage(3, usersPage(List.of()));

        Map<Long, Map<String, Object>> directory = service.fetchAllUsers("Bearer t");

        server.verify();
        assertEquals(501, directory.size());
        assertEquals("Jane Doe", directory.get(777L).get("name"));
        assertEquals("Tester", directory.get(777L).get("role"));
    }

    /** One row with a null user_id used to throw and discard the whole directory. */
    @Test
    void skipsMalformedRowsInsteadOfDiscardingDirectory() throws Exception {
        List<Map<String, Object>> page = new ArrayList<>();
        page.add(user(null, "Broken", "Row", "Developer"));
        page.add(user(42L, "Jane", "Doe", "Developer"));
        expectPage(1, usersPage(page));
        expectPage(2, usersPage(List.of()));

        Map<Long, Map<String, Object>> directory = service.fetchAllUsers("Bearer t");

        server.verify();
        assertEquals(1, directory.size());
        assertEquals("Jane Doe", directory.get(42L).get("name"));
    }

    /** A string user_id must still key the directory. */
    @Test
    void acceptsStringUserIds() throws Exception {
        expectPage(1, usersPage(List.of(user("42", "Jane", "Doe", "Developer"))));
        expectPage(2, usersPage(List.of()));

        Map<Long, Map<String, Object>> directory = service.fetchAllUsers("Bearer t");

        server.verify();
        assertEquals("Jane Doe", directory.get(42L).get("name"));
    }

    /** A UMS failure yields an empty map, which @Cacheable's unless clause refuses to cache. */
    @Test
    void returnsEmptyMapWhenUmsFails() {
        server.expect(requestTo(BASE_URL + "/admin/users?page=1&limit=500"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withServerError());

        Map<Long, Map<String, Object>> directory = service.fetchAllUsers("Bearer t");

        server.verify();
        assertTrue(directory.isEmpty());
    }

    /** A partial page followed by a failure must not be kept. */
    @Test
    void discardsPartialDirectoryWhenALaterPageFails() throws Exception {
        expectPage(1, usersPage(List.of(user(42L, "Jane", "Doe", "Developer"))));
        server.expect(requestTo(BASE_URL + "/admin/users?page=2&limit=500"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withServerError());

        Map<Long, Map<String, Object>> directory = service.fetchAllUsers("Bearer t");

        server.verify();
        assertTrue(directory.isEmpty());
        assertFalse(directory.containsKey(42L));
    }
}

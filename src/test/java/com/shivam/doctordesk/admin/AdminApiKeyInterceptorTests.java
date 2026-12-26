package com.shivam.doctordesk.admin;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.shivam.doctordesk.common.JsonSupport;

import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Admin API-key auth (issue #14): correct key passes, everything else fails closed. */
class AdminApiKeyInterceptorTests {

    private final JsonSupport json = new JsonSupport(new ObjectMapper());

    private MockHttpServletRequest request(String apiKey) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/admin/clinics/x/doctor-unavailability");
        if (apiKey != null) {
            request.addHeader(AdminApiKeyInterceptor.API_KEY_HEADER, apiKey);
        }
        return request;
    }

    @Test
    void correctKeyPasses() throws Exception {
        AdminApiKeyInterceptor interceptor = new AdminApiKeyInterceptor(json, "secret-key");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request("secret-key"), response, new Object())).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void missingBlankAndWrongKeysAre401ProblemJson() throws Exception {
        AdminApiKeyInterceptor interceptor = new AdminApiKeyInterceptor(json, "secret-key");
        for (String supplied : new String[] {null, "", "  ", "wrong-key", "secret-key-extra"}) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request(supplied), response, new Object())).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getContentType()).contains("application/problem+json");
            assertThat(response.getContentAsString()).contains("\"status\":401");
            assertThat(response.getContentAsString()).doesNotContain("secret-key");
        }
    }

    @Test
    void unconfiguredKeyFailsClosed() throws Exception {
        for (String configured : new String[] {null, "", "  "}) {
            AdminApiKeyInterceptor interceptor = new AdminApiKeyInterceptor(json, configured);
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request("anything"), response, new Object())).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
        }
    }
}

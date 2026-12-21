package com.shivam.doctordesk.metaConfig.controller.webhookconfig;

import com.shivam.doctordesk.metaConfig.entity.IncomingPayloadLog;
import com.shivam.doctordesk.metaConfig.repository.IncomingPayloadLogRepository;
import com.shivam.doctordesk.metaConfig.webhookconfig.CachedRequestBodyHttpServletRequestBodyFilter;
import com.shivam.doctordesk.metaConfig.webhookconfig.IncomingMessageInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;

class IncomingMessageInterceptorUnitTests {

    private IncomingPayloadLogRepository repository;
    private IncomingMessageInterceptor interceptor;

    @BeforeEach
    void setUp() {
        repository = mock(IncomingPayloadLogRepository.class);
        interceptor = new IncomingMessageInterceptor(repository);
        ReflectionTestUtils.setField(interceptor, "appSecret", "test-app-secret");
    }

    @Test
    void acceptsValidMetaSignature() throws Exception {
        String body = "{\"entry\":[]}";
        MockHttpServletRequest request = requestWithBody(body);
        request.addHeader("X-Hub-Signature-256", sign(body));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(cached, response, new Object()));
        assertEquals(200, response.getStatus());
        verify(repository).save(any(IncomingPayloadLog.class));
    }

    @Test
    void rejectsMissingSignature() throws Exception {
        MockHttpServletRequest request = requestWithBody("{\"entry\":[]}");
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(cached, response, new Object()));
        assertEquals(403, response.getStatus());
        verify(repository).save(any(IncomingPayloadLog.class));
    }

    @Test
    void rejectsWrongMetaSignature() throws Exception {
        String body = "{\"entry\":[]}";
        MockHttpServletRequest request = requestWithBody(body);
        request.addHeader("X-Hub-Signature-256", "sha256=" + "0".repeat(64));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(cached, response, new Object()));
        assertEquals(403, response.getStatus());
    }

    @Test
    void rejectsNullAppSecret() throws Exception {
        ReflectionTestUtils.setField(interceptor, "appSecret", null);
        String body = "{\"entry\":[]}";
        MockHttpServletRequest request = requestWithBody(body);
        request.addHeader("X-Hub-Signature-256", sign(body));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);

        assertFalse(interceptor.preHandle(cached, new MockHttpServletResponse(), new Object()));
    }

    @Test
    void rejectsMissingAppSecret() throws Exception {
        ReflectionTestUtils.setField(interceptor, "appSecret", " ");
        String body = "{\"entry\":[]}";
        MockHttpServletRequest request = requestWithBody(body);
        request.addHeader("X-Hub-Signature-256", sign(body));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(cached, response, new Object()));
        assertEquals(403, response.getStatus());
    }

    @Test
    void continuesWhenAuditPersistenceFails() throws Exception {
        doThrow(new IllegalStateException("database unavailable"))
                .when(repository).save(any(IncomingPayloadLog.class));
        String body = "{\"entry\":[]}";
        MockHttpServletRequest request = requestWithBody(body);
        request.addHeader("X-Hub-Signature-256", sign(body));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);

        assertTrue(interceptor.preHandle(cached, new MockHttpServletResponse(), new Object()));
    }

    @Test
    void rejectsRequestThatWasNotCached() throws Exception {
        MockHttpServletRequest request = requestWithBody("{\"entry\":[]}");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(500, response.getStatus());
    }

    @Test
    void handlesResponseWriteFailureDuringVerification() throws Exception {
        MockHttpServletRequest request = requestWithBody("{\"entry\":[]}");
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse() {
            @Override
            public void sendError(int status, String message) throws java.io.IOException {
                throw new java.io.IOException("response unavailable");
            }
        };

        assertFalse(interceptor.preHandle(cached, response, new Object()));
    }

    @Test
    void rejectsMalformedSignature() throws Exception {
        MockHttpServletRequest request = requestWithBody("{\"entry\":[]}");
        request.addHeader("X-Hub-Signature-256", "invalid-signature");
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(cached, response, new Object()));
        assertEquals(403, response.getStatus());
    }

    private MockHttpServletRequest requestWithBody(String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("test-app-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }
}

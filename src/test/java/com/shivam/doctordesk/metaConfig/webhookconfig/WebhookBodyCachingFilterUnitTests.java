package com.shivam.doctordesk.metaConfig.controller.webhookconfig;

import com.shivam.doctordesk.metaConfig.webhookconfig.CachedRequestBodyHttpServletRequestBodyFilter;
import com.shivam.doctordesk.metaConfig.webhookconfig.WebhookBodyCachingFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class WebhookBodyCachingFilterUnitTests {

    @Test
    void cachesPostWebhookRequestAndPassesWrappedRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook");
        request.setContent("hello".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            assertEquals("hello", new String(((CachedRequestBodyHttpServletRequestBodyFilter) req).getCachedBody(), StandardCharsets.UTF_8));
        };

        new WebhookBodyCachingFilter().doFilter(request, response, chain);
    }

    @Test
    void passesThroughGetWebhookRequestWithoutCaching() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/webhook");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        new WebhookBodyCachingFilter().doFilter(request, response, chain);
    }

    @Test
    void passesThroughPostRequestOutsideWebhookPath() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/health");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        new WebhookBodyCachingFilter().doFilter(request, response, chain);
    }

    @Test
    void rejectsOversizedPayload() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook");
        request.setContent(new byte[1024 * 1024 + 1]);
        MockHttpServletResponse response = new MockHttpServletResponse();

        new WebhookBodyCachingFilter().doFilter(request, response, mock(FilterChain.class));

        assertEquals(413, response.getStatus());
    }

    @Test
    void cachedWrapperReplayMethodsWork() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook");
        request.setContent("replay".getBytes(StandardCharsets.UTF_8));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);

        assertEquals("replay", new String(cached.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals("replay", cached.getReader().readLine());
    }

    @Test
    void exposedServletInputStreamReportsStatusAndRejectsReadListener() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook");
        request.setContent("x".getBytes(StandardCharsets.UTF_8));
        CachedRequestBodyHttpServletRequestBodyFilter cached =
                new CachedRequestBodyHttpServletRequestBodyFilter(request);
        jakarta.servlet.ServletInputStream input = cached.getInputStream();

        assertEquals(false, input.isFinished());
        assertEquals(true, input.isReady());
        assertEquals((int) 'x', input.read());
        assertEquals(true, input.isFinished());
        assertThrows(UnsupportedOperationException.class,
                () -> input.setReadListener(mock(ReadListener.class)));
    }

    @Test
    void rejectsPayloadOverSizeWhenOnlyStreamLengthIsKnown() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/webhook") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        request.setContent(new byte[1024 * 1024 + 1]);

        assertThrows(java.io.IOException.class,
                () -> new CachedRequestBodyHttpServletRequestBodyFilter(request));
    }
}

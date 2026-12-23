package com.shivam.doctordesk.whatsapp.inbound.security;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;


import org.springframework.util.StreamUtils;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import lombok.Getter;


/**
 * HTTP request wrapper that preserves the raw bytes of a Meta webhook callback.
 *
 * <p>The original Servlet input stream can only be read once. This wrapper copies it into
 * memory and exposes a replayable {@link ServletInputStream}, allowing the signature
 * interceptor and the Spring controller to read the same request payload independently.</p>
 */
@Getter
public class CachedRequestBodyHttpServletRequestBodyFilter extends HttpServletRequestWrapper {

    /*
     * Limit Meta callback buffering to prevent an unexpectedly large request from
     * consuming excessive application memory. This is a defensive bound for POST payloads.
     */
    private static final int MAX_BODY_SIZE = 1024 * 1024;

    private final byte[] cachedBody;

    /**
     * Constructs a request object wrapping the given request.
     *
     * @param request The request to wrap
     * @throws IllegalArgumentException if the request is null
     */
    public CachedRequestBodyHttpServletRequestBodyFilter(HttpServletRequest request) throws IOException {
        super(request);
        if (request.getContentLengthLong() > MAX_BODY_SIZE) {
            throw new IOException("Webhook payload exceeds the 1 MB size limit");
        }
        this.cachedBody = StreamUtils.copyToByteArray(request.getInputStream());
        if (this.cachedBody.length > MAX_BODY_SIZE) {
            throw new IOException("Webhook payload exceeds the 1 MB size limit");
        }
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream byteArrayInputStream = new ByteArrayInputStream(this.cachedBody);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return byteArrayInputStream.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read() {
                return byteArrayInputStream.read();
            }
        };
    }

    @Override
    public BufferedReader getReader() {
        return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }
}

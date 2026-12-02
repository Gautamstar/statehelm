package dev.statehelm.api;

import dev.statehelm.core.error.AwsStepFunctionsException;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * {@link HttpServletRequestWrapper} that eagerly caches the request body up to a strict byte limit
 * so both {@link SigV4AuthFilter} and Spring MVC controllers can read the payload safely.
 */
public final class BoundedCachedBodyRequestWrapper extends HttpServletRequestWrapper {

    public static final int DEFAULT_MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final int BUFFER_SIZE = 8192;

    private final byte[] cachedBody;

    public BoundedCachedBodyRequestWrapper(HttpServletRequest request) throws IOException {
        this(request, DEFAULT_MAX_BODY_BYTES);
    }

    public BoundedCachedBodyRequestWrapper(HttpServletRequest request, int maxBodyBytes) throws IOException {
        super(request);
        if (maxBodyBytes <= 0) {
            throw new IllegalArgumentException("maxBodyBytes must be > 0");
        }
        this.cachedBody = readBounded(request, maxBodyBytes);
    }

    /**
     * Returns a defensive copy or direct view of the cached request payload bytes.
     */
    public byte[] getCachedBody() {
        return cachedBody.clone();
    }

    @Override
    public ServletInputStream getInputStream() {
        ByteArrayInputStream byteStream = new ByteArrayInputStream(cachedBody);
        return new CachedServletInputStream(byteStream);
    }

    @Override
    public BufferedReader getReader() {
        String encoding = getCharacterEncoding();
        Charset charset = (encoding == null || encoding.isBlank())
                ? StandardCharsets.UTF_8
                : Charset.forName(encoding);
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }

    @Override
    public int getContentLength() {
        return cachedBody.length;
    }

    @Override
    public long getContentLengthLong() {
        return cachedBody.length;
    }

    private static byte[] readBounded(HttpServletRequest request, int maxBodyBytes) throws IOException {
        long declaredLength = request.getContentLengthLong();
        if (declaredLength > maxBodyBytes) {
            throw payloadTooLarge(maxBodyBytes);
        }

        int initialCapacity = declaredLength > 0 ? (int) Math.min(declaredLength, BUFFER_SIZE) : 256;
        ByteArrayOutputStream output = new ByteArrayOutputStream(initialCapacity);
        byte[] buffer = new byte[BUFFER_SIZE];
        int totalRead = 0;

        try (InputStream input = request.getInputStream()) {
            int read;
            while ((read = input.read(buffer)) != -1) {
                totalRead += read;
                if (totalRead > maxBodyBytes) {
                    throw payloadTooLarge(maxBodyBytes);
                }
                output.write(buffer, 0, read);
            }
        }
        return output.toByteArray();
    }

    private static AwsStepFunctionsException payloadTooLarge(int maxBodyBytes) {
        return new AwsStepFunctionsException(
                "ValidationException",
                413,
                "Request body exceeds maximum allowed size of " + maxBodyBytes + " bytes"
        );
    }

    private static final class CachedServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream delegate;

        private CachedServletInputStream(ByteArrayInputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() {
            return delegate.read();
        }

        @Override
        public int read(byte[] b, int off, int len) {
            return delegate.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
            return delegate.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException("Async ReadListener is not supported on cached request stream");
        }
    }
}

package com.example;

import io.opentelemetry.api.trace.Span;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;

@Component
public class HttpBodySizeFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Span serverSpan = Span.current();
        long requestLength = request.getContentLengthLong();
        if (serverSpan.isRecording() && requestLength >= 0) {
            serverSpan.setAttribute("http.request.body.size", requestLength);
        }

        CountingResponseWrapper wrappedResponse = new CountingResponseWrapper(response);
        try {
            filterChain.doFilter(request, wrappedResponse);
        } finally {
            wrappedResponse.flushBuffer();
            if (serverSpan.isRecording()) {
                serverSpan.setAttribute("http.response.body.size", wrappedResponse.getBodySize());
            }
        }
    }

    private static final class CountingResponseWrapper extends HttpServletResponseWrapper {
        private final CountingServletOutputStream outputStream;
        private PrintWriter writer;

        private CountingResponseWrapper(HttpServletResponse response) throws IOException {
            super(response);
            this.outputStream = new CountingServletOutputStream(response.getOutputStream());
        }

        @Override
        public ServletOutputStream getOutputStream() {
            return outputStream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                writer = new PrintWriter(new OutputStreamWriter(
                        outputStream, Charset.forName(getCharacterEncoding())), false);
            }
            return writer;
        }

        @Override
        public void flushBuffer() throws IOException {
            if (writer != null) {
                writer.flush();
            }
            outputStream.flush();
        }

        private long getBodySize() {
            return outputStream.getCount();
        }
    }

    private static final class CountingServletOutputStream extends ServletOutputStream {
        private final ServletOutputStream delegate;
        private long count;

        private CountingServletOutputStream(ServletOutputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(int value) throws IOException {
            delegate.write(value);
            count++;
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            delegate.write(data, offset, length);
            count += length;
        }

        @Override
        public void flush() throws IOException {
            delegate.flush();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            delegate.setWriteListener(writeListener);
        }

        private long getCount() {
            return count;
        }
    }
}

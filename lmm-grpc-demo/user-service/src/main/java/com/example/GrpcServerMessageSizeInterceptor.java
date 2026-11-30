package com.example;

import com.google.protobuf.MessageLite;
import io.grpc.Attributes;
import io.grpc.ForwardingServerCall;
import io.grpc.ForwardingServerCallListener;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@GrpcGlobalServerInterceptor
public class GrpcServerMessageSizeInterceptor implements ServerInterceptor {
    private static final String INSTRUMENTATION_NAME = "lmm-grpc-message-size";
    private static final int GRPC_FRAME_HEADER_SIZE = 5;
    private static final TextMapGetter<Metadata> METADATA_GETTER = new TextMapGetter<Metadata>() {
        @Override
        public Iterable<String> keys(Metadata carrier) {
            return carrier == null ? Collections.emptySet() : carrier.keys();
        }

        @Override
        public String get(Metadata carrier, String key) {
            if (carrier == null) {
                return null;
            }
            try {
                return carrier.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
    };

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
            ServerCall<ReqT, RespT> call,
            Metadata headers,
            ServerCallHandler<ReqT, RespT> next) {
        MethodDescriptor<ReqT, RespT> method = call.getMethodDescriptor();
        String fullMethodName = method.getFullMethodName();
        String serviceName = MethodDescriptor.extractFullServiceName(fullMethodName);
        String methodName = fullMethodName.substring(fullMethodName.lastIndexOf('/') + 1);
        Context parent = GlobalOpenTelemetry.getPropagators().getTextMapPropagator()
                .extract(Context.current(), headers, METADATA_GETTER);
        Tracer tracer = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);
        Span serverSpan = tracer.spanBuilder(fullMethodName)
                .setParent(parent)
                .setSpanKind(SpanKind.SERVER)
                .startSpan();
        serverSpan.setAttribute("rpc.system", "grpc");
        serverSpan.setAttribute("rpc.service", serviceName);
        serverSpan.setAttribute("rpc.method", methodName);
        applyTransportAddresses(serverSpan, call.getAttributes());
        Context serverContext = parent.with(serverSpan);
        AtomicBoolean ended = new AtomicBoolean();

        ServerCall<ReqT, RespT> wrappedCall =
                new ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                    @Override
                    public void sendMessage(RespT message) {
                        setSize(serverSpan, "rpc.response.body.size", message);
                        try (Scope ignored = serverContext.makeCurrent()) {
                            super.sendMessage(message);
                        }
                    }

                    @Override
                    public void close(Status status, Metadata trailers) {
                        serverSpan.setAttribute("rpc.grpc.status_code", (long) status.getCode().value());
                        try (Scope ignored = serverContext.makeCurrent()) {
                            super.close(status, trailers);
                        } finally {
                            endOnce(serverSpan, ended);
                        }
                    }
                };

        try (Scope ignored = serverContext.makeCurrent()) {
            ServerCall.Listener<ReqT> listener = next.startCall(wrappedCall, headers);
            return new ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT>(listener) {
                @Override
                public void onMessage(ReqT message) {
                    setSize(serverSpan, "rpc.request.body.size", message);
                    try (Scope ignored = serverContext.makeCurrent()) {
                        super.onMessage(message);
                    }
                }

                @Override
                public void onHalfClose() {
                    try (Scope ignored = serverContext.makeCurrent()) {
                        super.onHalfClose();
                    }
                }

                @Override
                public void onCancel() {
                    try (Scope ignored = serverContext.makeCurrent()) {
                        super.onCancel();
                    } finally {
                        endOnce(serverSpan, ended);
                    }
                }

                @Override
                public void onComplete() {
                    try (Scope ignored = serverContext.makeCurrent()) {
                        super.onComplete();
                    } finally {
                        endOnce(serverSpan, ended);
                    }
                }

                @Override
                public void onReady() {
                    try (Scope ignored = serverContext.makeCurrent()) {
                        super.onReady();
                    }
                }
            };
        } catch (RuntimeException error) {
            endOnce(serverSpan, ended);
            throw error;
        }
    }

    private static void applyTransportAddresses(Span span, Attributes attributes) {
        applyAddress(span, attributes.get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR), "net.peer.ip", "net.peer.port");
        applyAddress(span, attributes.get(Grpc.TRANSPORT_ATTR_LOCAL_ADDR), "net.host.ip", "net.host.port");
    }

    private static void applyAddress(Span span, SocketAddress address, String ipKey, String portKey) {
        if (address instanceof InetSocketAddress) {
            InetSocketAddress inet = (InetSocketAddress) address;
            if (inet.getAddress() != null) {
                span.setAttribute(ipKey, inet.getAddress().getHostAddress());
            }
            span.setAttribute(portKey, (long) inet.getPort());
        }
    }

    private static void setSize(Span span, String attribute, Object message) {
        if (span != null && span.isRecording() && message instanceof MessageLite) {
            span.setAttribute(attribute, (long) ((MessageLite) message).getSerializedSize() + GRPC_FRAME_HEADER_SIZE);
        }
    }

    private static void endOnce(Span span, AtomicBoolean ended) {
        if (ended.compareAndSet(false, true)) {
            span.end();
        }
    }
}

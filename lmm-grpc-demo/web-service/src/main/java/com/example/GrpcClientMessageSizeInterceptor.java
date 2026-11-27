package com.example;

import com.google.protobuf.MessageLite;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapSetter;
import net.devh.boot.grpc.client.interceptor.GrpcGlobalClientInterceptor;
import org.springframework.stereotype.Component;

@Component
@GrpcGlobalClientInterceptor
public class GrpcClientMessageSizeInterceptor implements ClientInterceptor {
    private static final String INSTRUMENTATION_NAME = "lmm-grpc-message-size";
    private static final int GRPC_FRAME_HEADER_SIZE = 5;
    private static final TextMapSetter<Metadata> METADATA_SETTER =
            (carrier, key, value) -> carrier.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        String fullMethodName = method.getFullMethodName();
        String serviceName = MethodDescriptor.extractFullServiceName(fullMethodName);
        String methodName = fullMethodName.substring(fullMethodName.lastIndexOf('/') + 1);
        Tracer tracer = GlobalOpenTelemetry.getTracer(INSTRUMENTATION_NAME);

        return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                next.newCall(method, callOptions)) {
            private Span clientSpan;
            private Context clientContext;

            @Override
            public void start(Listener<RespT> responseListener, Metadata headers) {
                clientSpan = tracer.spanBuilder(fullMethodName)
                        .setParent(Context.current())
                        .setSpanKind(SpanKind.CLIENT)
                        .startSpan();
                clientSpan.setAttribute("rpc.system", "grpc");
                clientSpan.setAttribute("rpc.service", serviceName);
                clientSpan.setAttribute("rpc.method", methodName);
                applyAuthority(clientSpan, next.authority());
                clientContext = Context.current().with(clientSpan);
                GlobalOpenTelemetry.getPropagators().getTextMapPropagator()
                        .inject(clientContext, headers, METADATA_SETTER);

                try (Scope ignored = clientContext.makeCurrent()) {
                    super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
                        @Override
                        public void onMessage(RespT message) {
                            setSize(clientSpan, "rpc.response.body.size", message);
                            try (Scope ignored = clientContext.makeCurrent()) {
                                super.onMessage(message);
                            }
                        }

                        @Override
                        public void onClose(Status status, Metadata trailers) {
                            clientSpan.setAttribute("rpc.grpc.status_code", (long) status.getCode().value());
                            try (Scope ignored = clientContext.makeCurrent()) {
                                super.onClose(status, trailers);
                            } finally {
                                clientSpan.end();
                            }
                        }
                    }, headers);
                }
            }

            @Override
            public void sendMessage(ReqT message) {
                setSize(clientSpan, "rpc.request.body.size", message);
                try (Scope ignored = clientContext.makeCurrent()) {
                    super.sendMessage(message);
                }
            }
        };
    }

    private static void applyAuthority(Span span, String authority) {
        if (authority == null || authority.isEmpty()) {
            return;
        }
        int separator = authority.lastIndexOf(':');
        if (separator > 0 && separator < authority.length() - 1) {
            span.setAttribute("net.peer.name", authority.substring(0, separator));
            try {
                span.setAttribute("net.peer.port", Long.parseLong(authority.substring(separator + 1)));
            } catch (NumberFormatException ignored) {
                // Keep the authority name even if it has no numeric port.
            }
        } else {
            span.setAttribute("net.peer.name", authority);
        }
    }

    private static void setSize(Span span, String attribute, Object message) {
        if (span != null && span.isRecording() && message instanceof MessageLite) {
            span.setAttribute(attribute, (long) ((MessageLite) message).getSerializedSize() + GRPC_FRAME_HEADER_SIZE);
        }
    }
}

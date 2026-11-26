FROM registry.cn-beijing.aliyuncs.com/deepflow-demo/opentelemetry-javaagent:1.15.0 AS otel-agent
FROM openjdk:8-jre-alpine
COPY --from=otel-agent /opentelemetry/agent/opentelemetry-javaagent.jar /home/opentelemetry-javaagent.jar
COPY target/order-service.jar /home/order-service.jar
COPY docker-entrypoint.sh /home/docker-entrypoint.sh
RUN chmod +x /home/docker-entrypoint.sh
ENV JAVA_TOOL_OPTIONS="-javaagent:/home/opentelemetry-javaagent.jar"
EXPOSE 9092
ENTRYPOINT ["/home/docker-entrypoint.sh"]

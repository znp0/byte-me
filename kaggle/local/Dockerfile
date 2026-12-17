FROM maven:3.9.11-eclipse-temurin-21 AS java
FROM mysql:8.4
USER root
RUN microdnf install -y python3 python3-requests procps-ng && microdnf clean all
# Existing fixture validation uses zip(strict=True), requiring Python >= 3.10.
RUN microdnf install -y python3.11 python3.11-pip && microdnf clean all \
    && python3.11 -m pip install --no-cache-dir requests \
    && ln -s /usr/bin/python3.11 /usr/local/bin/python3
COPY --from=java /opt/java/openjdk /opt/java/openjdk
COPY k6 /usr/local/bin/k6
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH=/opt/java/openjdk/bin:$PATH
ENTRYPOINT []

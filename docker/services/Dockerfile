# ScholarChain services runtime image (container build definition). Owner: build-engineer.
#
# Build it with `sbt dockerLocal`. That task assembles modules/services, stages the jar as
# app.jar in modules/services/target/docker-context, and passes JAVA_RUNTIME_IMAGE from the
# version ledger (project/Versions.scala). The argument has no default on purpose: a build
# without the pinned base image fails instead of floating to another runtime.
#
# Image registries, ECR repositories, Git-SHA tags, and ECS task definitions are not defined
# here (infra-engineer, infra/terraform/**; deploy-engineer runs the approved scripts).
ARG JAVA_RUNTIME_IMAGE
FROM ${JAVA_RUNTIME_IMAGE}

# Dedicated non-root runtime user with a fixed numeric UID and GID.
RUN groupadd --system --gid 10001 scholarchain \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /app \
      --shell /usr/sbin/nologin scholarchain

WORKDIR /app
# Root-owned and read-only for the runtime user.
COPY --chown=0:0 --chmod=0444 app.jar /app/app.jar

# Writable scratch space for the read-only root filesystem. ECS tasks mount a volume at /tmp
# (infra/terraform/modules/ecs). Fargate creates a bind volume root-owned 0755 unless the
# image declares the same path with VOLUME, in which case the image directory's ownership
# and mode are copied into the volume. snappy-java extracts its native library to
# java.io.tmpdir (/tmp), so the runtime user must own it. Private (0700), not world-writable.
RUN mkdir -p /tmp && chown 10001:10001 /tmp && chmod 0700 /tmp
VOLUME ["/tmp"]

USER 10001:10001

# Heap and initial heap are percentages of the container memory limit, so the task size set
# in infrastructure decides the heap. Operators may append flags with JAVA_TOOL_OPTIONS.
ENTRYPOINT ["java", "-XX:InitialRAMPercentage=50.0", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]

# syntax=docker/dockerfile:1
FROM golang:1.26.11-bookworm AS build
WORKDIR /src
ADD --checksum=sha256:be6d0bd3696c3a13a35f02d3a0280b64319c67918b4501c5c3d87f96d000085c https://codeload.github.com/minio/minio/tar.gz/refs/tags/RELEASE.2025-10-15T17-29-55Z /tmp/minio.tar.gz
RUN tar -xzf /tmp/minio.tar.gz --strip-components=1 -C /src
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    minio_package=github.com/minio/minio/cmd; \
    CGO_ENABLED=0 go build -tags kqueue -trimpath \
      -ldflags "-X ${minio_package}.Version=2025-10-15T17:29:55Z \
                -X ${minio_package}.ReleaseTag=RELEASE.2025-10-15T17-29-55Z \
                -X ${minio_package}.CommitID=9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a \
                -X ${minio_package}.ShortCommitID=9e49d5e7a648 \
                -X ${minio_package}.CopyrightYear=2025" \
      -o /out/minio .

FROM alpine:3.22
RUN addgroup -S -g 10001 minio && adduser -S -D -H -u 10001 -G minio minio \
    && mkdir -p /data && chown minio:minio /data
COPY --from=build /out/minio /usr/local/bin/minio
COPY --from=build /src/LICENSE /usr/share/licenses/minio/LICENSE
USER minio
EXPOSE 9000 9001
ENTRYPOINT ["/usr/local/bin/minio"]
CMD ["server", "/data", "--console-address", ":9001"]

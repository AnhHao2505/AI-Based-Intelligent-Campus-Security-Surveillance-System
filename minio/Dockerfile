# Stage 1: build MinIO từ mã nguồn tại tag cố định
FROM golang:1.24.6-alpine AS build

RUN apk add --no-cache git

WORKDIR /src
RUN git clone --depth 1 --branch RELEASE.2025-09-07T16-13-09Z https://github.com/minio/minio .

# Chèn phiên bản như bản release chính thức (Makefile của MinIO, target hotfix-vars): MINIO_RELEASE=RELEASE và thời
# điểm release RFC3339 suy từ tag, để minio --version in RELEASE.<thời điểm> và commit id của tag.
# gen-ldflags.go đọc commit id bằng git log trong /src.
RUN TAG=$(git describe --tags --abbrev=0) \
 && VERSION=$(echo "$TAG" | sed 's#^RELEASE\.\([0-9]*\)-\([0-9]*\)-\([0-9]*\)T\([0-9]*\)-\([0-9]*\)-\([0-9]*\)Z$#\1-\2-\3T\4:\5:\6Z#') \
 && LDFLAGS=$(MINIO_RELEASE=RELEASE go run buildscripts/gen-ldflags.go "$VERSION") \
 && CGO_ENABLED=0 go build -trimpath -ldflags "$LDFLAGS" -o /out/minio .

# Stage 2: image chạy
FROM alpine:3

COPY --from=build /out/minio /usr/bin/minio

EXPOSE 9000

ENTRYPOINT ["/usr/bin/minio"]

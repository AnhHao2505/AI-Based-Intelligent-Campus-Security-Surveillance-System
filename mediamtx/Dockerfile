# Bọc thêm ca-certificates từ alpine để MediaMTX xác minh được chứng chỉ TLS
# khi MEDIAMTX_AUTH_HTTP_ADDRESS trỏ tới Backend HTTPS (ví dụ Railway/Cloud),
# đồng thời vẫn giữ nguyên binary MediaMTX 1.21.1 và hành vi mặc định khi chạy HTTP local.
FROM bluenviron/mediamtx:1.21.1 AS mediamtx_bin

FROM alpine:3
RUN apk add --no-cache ca-certificates
COPY --from=mediamtx_bin /mediamtx /mediamtx

ENTRYPOINT ["/mediamtx"]

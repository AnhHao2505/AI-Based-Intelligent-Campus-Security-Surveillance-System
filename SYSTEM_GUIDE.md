# 🛡️ FPTU Campus Security — Hướng Dẫn Vận Hành Hệ Thống (System Guide)

> **Mã Đề Tài:** FA26SE040  
> **Dự Án:** _AI-Based Intelligent Campus Security Surveillance System for Restricted Area Access Control in Tân Uyên FPTU Campus_  
> **Phiên bản:** 1.0 (Local Development & Deployment)

---

## 📌 MỤC LỤC

1. [Danh Sách Đường Dẫn Web (Endpoints)](#1-danh-sách-đường-dẫn-web)
2. [Danh Sách Tài Khoản Kiểm Thử (Credentials)](#2-danh-sách-tài-khoản-kiểm-thử)
3. [Hướng Dẫn Quản Lý Dataset Khuôn Mặt (Face Dataset)](#3-hướng-dẫn-quản-lý-dataset-khuôn-mặt)
4. [Cẩm Nang Câu Lệnh Vận Hành (CLI Reference)](#4-cẩm-nang-câu-lệnh-vận-hành)

---

## 1. Danh Sách Đường Dẫn Web

### Giao diện Người dùng (Frontend):

- **Trang Đăng Nhập:** [http://localhost:5173/login](http://localhost:5173/login)
- **Trang Chủ / Dashboard Chung:** [http://localhost:5173/](http://localhost:5173/)
- **Bảng Điều Khiển Admin:** [http://localhost:5173/admin](http://localhost:5173/admin)
- **Quản Lý Dataset Khuôn Mặt:** [http://localhost:5173/admin/faces](http://localhost:5173/admin/faces)
- **Màn Hình Giám Sát Bảo Vệ (Guard Console):** [http://localhost:5173/guard](http://localhost:5173/guard)

### Giao diện Quản trị Dịch vụ (Service Consoles):

- **Kho ảnh MinIO (S3):** [http://localhost:9001](http://localhost:9001)
- **Tài liệu API AI Service (Swagger):** [http://localhost:8000/docs](http://localhost:8000/docs)
- **Web pgAdmin 4 (tuỳ chọn, chạy bằng `docker-compose.tools.yml`, xem mục 4):** [http://127.0.0.1:5050](http://127.0.0.1:5050)
- **Kiểm tra sức khỏe Backend (Actuator):** [http://localhost:8080/actuator/health](http://localhost:8080/actuator/health)

---

## 2. Danh Sách Tài Khoản Kiểm Thử

### 1. Tài khoản Người dùng Hệ thống (Đăng nhập tại `/login`):

| Vai trò (Role)                           | Email                     | Mật khẩu | Mã nhân sự (MSNV/MSSV) | Quyền hạn                                                   |
| :--------------------------------------- | :------------------------ | :------: | :--------------------: | :---------------------------------------------------------- |
| **Quản trị viên (ADMIN)**                | `admin@fpt.edu.vn`        | `123456` |        `AD-001`        | Toàn quyền hệ thống, quản lý tài khoản & dataset khuôn mặt  |
| **Bảo vệ (INTERNAL_GUARD)**              | `guard.an@fpt.edu.vn`     | `123456` |       `SEC-001`        | Xem camera trực tiếp, tiếp nhận cảnh báo đột nhập/lảng vảng |
| **Quản lý CSVC (FACILITY_MANAGER)**      | `manager.binh@fpt.edu.vn` | `123456` |        `FM-001`        | Quản lý thiết bị camera, xem báo cáo thống kê vi phạm       |
| **Sinh viên / Người dùng (NORMAL_USER)** | `student.tuan@fpt.edu.vn` | `123456` |        `SV-001`        | Người dùng sinh viên thông thường                           |

### 2. Danh sách Camera Mẫu Khởi Tạo (Seeded Cameras):

| Mã Camera | Tên Camera        | Trạng thái Hoạt động | Trạng thái Vận hành |
| :-------- | :---------------- | :------------------: | :-----------------: |
| `CAM-001` | Camera Cổng Chính |       `ACTIVE`       |      `ONLINE`       |
| `CAM-002` | Camera Sảnh A     |       `ACTIVE`       |      `ONLINE`       |
| `CAM-003` | Camera Thư Viện   |       `ACTIVE`       |      `OFFLINE`      |
| `CAM-004` | Camera Bãi Xe     |       `ACTIVE`       |      `ONLINE`       |

### 3. Tài khoản Dịch vụ Hạ tầng:

| Dịch vụ                 | Tên đăng nhập (User) | Mật khẩu (Password) | Ghi chú                                        |
| :---------------------- | :------------------- | :------------------ | :--------------------------------------------- |
| **PostgreSQL Database** | xem .env (POSTGRES_USER) | xem .env (POSTGRES_PASSWORD) | Tên CSDL: `campus_security`, Port `5432`       |
| **MinIO S3 Storage**    | xem .env (MINIO_ROOT_USER) | xem .env (MINIO_ROOT_PASSWORD) | Tên Bucket chính: `security-evidence`          |
| **pgAdmin 4 Web**       | xem .env (PGADMIN_DEFAULT_EMAIL) | xem .env (PGADMIN_DEFAULT_PASSWORD) | Chỉ chạy khi kèm `docker-compose.tools.yml`. Server host: `postgres`, DB: `campus_security` |

---

## 3. Hướng Dẫn Quản Lý Dataset Khuôn Mặt

Mô hình AI sử dụng kiến trúc **1 góc chụp** để nhận diện đối tượng ở mọi góc độ camera:

1. **Chính diện (0°):** Nhìn thẳng camera, khuôn mặt chiếm 50% - 70% khung hình.

> **💡 Tính năng tự động thông minh:** Hệ thống hỗ trợ mọi định dạng ảnh (`.JPG`, `.PNG`, `.WEBP`, `.BMP`) và **tự động chuyển đổi ngầm file `.HEIC` / `.HEIF` từ điện thoại iPhone/Samsung sang `.JPG`** ngay trong bộ nhớ.

### A. Nạp từng người ("➕ Thêm Hồ Sơ Mới"):

- Không cần quy tắc đặt tên. Chỉ cần điền Mã số (MSSV/MSNV), Họ tên và chọn 1 ảnh chân dung chính diện.

### B. Nạp hàng loạt ("📦 Nạp Hàng Loạt (.ZIP)"):

- Chuẩn bị file `.zip` chứa các file ảnh được đặt tên theo quy tắc:
  $$\text{[MÃ\_SỐ]}\_\text{[HỌ\_TÊN]}.\text{jpg} \quad \text{hoặc} \quad \text{[MÃ\_SỐ]}\_\text{[HỌ\_TÊN]}\_\text{front}.\text{jpg}$$
- **Ví dụ cụ thể:**
  - `SE194249_Nguyen-Hoang-Minh.jpg`
  - `SE194249_Nguyen-Hoang-Minh_front.jpg`
  - `SEC-001_Tran-Binh.jpg`

---

## 4. Cẩm Nang Câu Lệnh Vận Hành

Tất cả câu lệnh thực hiện từ thư mục gốc của dự án (`d:/DoAnSE/AI-Based-Intelligent-Campus-Security-Surveillance-System`):

### Khởi động & Dừng hệ thống:

> Backend bắt buộc có `JWT_SECRET`, `MINIO_ROOT_USER` và `MINIO_ROOT_PASSWORD` trong `.env` (`MINIO_ROOT_USER` không còn mặc định `minioadmin` từ PR #321); thiếu một trong ba thì backend không khởi động (lỗi `Could not resolve placeholder`).
>
> Backend cũng bắt buộc có `APP_SECURITY_CAMERA_SECRET` (khoá mã hoá mật khẩu camera đã lưu, ≥ 32 ký tự, không có giá trị mặc định). Thiếu hoặc ngắn hơn 32 ký tự thì backend dừng khi khởi động. **Phải giữ nguyên giá trị đã mã hoá dữ liệu hiện có**: đổi giá trị thì mật khẩu camera đã lưu không giải mã được, phải nhập lại từng camera. Chỉ môi trường mới (DB chưa có camera) mới sinh khoá mới bằng `openssl rand -hex 32`. Backend đọc `.env` ở thư mục chạy lệnh và thư mục cha (`spring.config.import` trong `application.yml`), nên chạy `./mvnw spring-boot:run` từ `backend/` là đọc được `.env` ở gốc repo.
>
> Khi chạy frontend ở địa chỉ khác `http://localhost:5173` (máy chủ demo, tên miền thật), đặt `APP_FRONTEND_BASE_URL` (địa chỉ gắn vào link đặt lại mật khẩu trong e-mail) và `APP_CORS_ALLOWED_ORIGINS` (các origin được gọi API, phân tách bằng dấu phẩy) trong `.env`. Bỏ trống thì dùng cổng dev 5173 / 5174 / 3000.
>
> pgAdmin tách sang `docker-compose.tools.yml`: không chạy cùng `docker compose up -d`, chỉ nghe trên `127.0.0.1:5050`, không tự khởi động lại. **Trước khi bật phải điền `PGADMIN_DEFAULT_EMAIL` và `PGADMIN_DEFAULT_PASSWORD` trong `.env`**; thiếu thì lệnh có `docker-compose.tools.yml` báo lỗi `required variable PGADMIN_DEFAULT_EMAIL is missing a value`. Lệnh chỉ dùng file chính không cần hai biến này.
>
> **MinIO build từ mã nguồn:** MinIO đã ngừng phát hành image Docker (`minio/minio:latest` không kéo được trên máy mới), nên service `minio` build từ `minio/Dockerfile`, cùng bản `RELEASE.2025-09-07T16-13-09Z` với bản cloud trên Railway, thành image cục bộ `sep/minio:RELEASE.2025-09-07T16-13-09Z`. Lần đầu `docker compose up` sẽ build image này: mất vài phút, cần mạng tới GitHub (tải mã nguồn MinIO) và Docker Hub (`golang:1.24.6-alpine`, `alpine:3`). Có thể build trước bằng `docker compose build minio`. Dữ liệu trong volume `miniodata` giữ nguyên vì cùng phiên bản MinIO.

```bash
# 1. Khởi động 4 container ngầm (postgres, minio, mosquitto, mediamtx); backend, frontend, ai-service chạy riêng (xem bên dưới)
docker compose up -d

# 2. Kiểm tra trạng thái các container (Đảm bảo các container đều healthy/Up)
docker ps

# 3. Dừng toàn bộ hệ thống
docker compose down

# 4. (Tuỳ chọn) Bật pgAdmin tại http://127.0.0.1:5050 (điền PGADMIN_DEFAULT_EMAIL / PGADMIN_DEFAULT_PASSWORD trong .env trước)
docker compose -f docker-compose.yml -f docker-compose.tools.yml up -d pgadmin

# 5. Dừng pgAdmin
docker compose -f docker-compose.yml -f docker-compose.tools.yml stop pgadmin

# 6. Kéo image mới: dùng --ignore-buildable vì sep/minio build tại máy, không có trên Docker Hub (pull trơn sẽ lỗi)
docker compose pull --ignore-buildable
```

### Xem Nhật Ký (Logs):

Backend, frontend và ai-service chạy trực tiếp (mục dưới) nên log hiện ngay trong terminal chạy lệnh. Log các container trong `docker-compose.yml`:

```bash
# Xem log một container hạ tầng (vd. minio, postgres, mosquitto, mediamtx)
docker compose logs -f minio

# Chỉ dùng khi bỏ comment service đó trong docker-compose.yml:
docker logs -f sep_backend
docker logs -f sep_ai_service
docker logs -f sep_frontend
```

### Chạy Backend / Frontend / AI Service khi sửa code:

Ba service này đang bị comment trong `docker-compose.yml`, chạy trực tiếp trên máy (mỗi service một terminal, sau khi `docker compose up -d`):

```bash
# Backend (Spring Boot, cổng 8080): sửa Java thì dừng (Ctrl+C) rồi chạy lại
cd backend
./mvnw spring-boot:run

# Frontend (Vite + React, cổng 5173): Vite tự nạp lại khi sửa giao diện
cd frontend
npm ci        # lần đầu hoặc khi package-lock.json đổi
npm run dev

# AI Service (FastAPI, cổng 8000): --reload tự nạp lại khi sửa Python
cd ai-service
python3.11 -m venv .venv          # lần đầu; Python 3.11 như ai-service/Dockerfile và CI
source .venv/bin/activate         # mỗi terminal mới (Windows: .venv\Scripts\activate)
pip install -r requirements.txt   # lần đầu hoặc khi requirements.txt đổi
python -m uvicorn src.main:app --host 0.0.0.0 --port 8000 --reload
```

```bash
# Chỉ dùng khi bỏ comment service đó trong docker-compose.yml: rebuild image rồi chạy lại container
docker compose up -d --build frontend
docker compose up -d --build backend
docker compose up -d --build ai-service
```

```
================================================================================
HƯỚNG DẪN CHẠY MINIO TRÊN LOCAL VÀ DOCKER
AI-Based Intelligent Campus Security Surveillance System (ICSS)
================================================================================

1. GIỚI THIỆU

---

MinIO là hệ thống Object Storage tương thích với Amazon S3, được sử dụng trong hệ
thống ICSS để lưu trữ ảnh hồ sơ khuôn mặt (`face-profiles`), ảnh bằng chứng vi
phạm an ninh (`security-evidence`) và ảnh tham chiếu ROI của camera (`camera-snapshots`).

Theo kiến trúc chuẩn của dự án:

- Backend (Spring Boot) và AI-Service kết nối MinIO bằng tài khoản trong .env; trình duyệt và app KHÔNG truy cập MinIO trực tiếp — ảnh được xem qua API backend có kiểm quyền.
- AI-Service ghi ảnh bằng chứng vào MinIO (bucket `security-evidence`).

Cấu hình tài khoản mặc định của dự án:

- Endpoint API : http://localhost:9000
- Console Web UI : http://localhost:9001
- Root Username : giá trị MINIO_ROOT_USER trong .env
- Root Password : giá trị MINIO_ROOT_PASSWORD trong .env

================================================================================ 2. CÁCH 1: CHẠY MINIO BẰNG DOCKER (KHUYÊN DÙNG)

---

2.1. Sử dụng Docker Compose (Cùng với toàn bộ Infrastructure của hệ thống)
Dự án đã tích hợp sẵn dịch vụ MinIO trong file `docker-compose.yml` ở thư mục gốc.

Bước 1: Mở terminal tại thư mục gốc dự án (`AI-Based-Intelligent-Campus-Security-Surveillance-System`).

Bước 2: Khởi chạy container MinIO (lần đầu sẽ build image từ `minio/Dockerfile`, mất vài phút, xem ghi chú "MinIO build từ mã nguồn" ở mục "4. Cẩm Nang Câu Lệnh Vận Hành"):
docker compose up -d minio

Bước 3: Kiểm tra trạng thái container:
docker compose ps minio

Bước 4: Kiểm tra log của MinIO:
docker compose logs -f minio

Bước 5: Dừng dịch vụ MinIO khi không sử dụng:
docker compose stop minio

2.2. Sử dụng Docker Command độc lập (Chỉ chạy MinIO container lẻ)
Nếu bạn chỉ muốn chạy duy nhất một container MinIO độc lập mà không cần docker compose
(build image trước bằng `docker compose build minio`; image `minio/minio` trên Docker Hub không còn phát hành):

docker run -d \
 --name minio-server \
 -p 9000:9000 \
 -p 9001:9001 \
 -e "MINIO_ROOT_USER=${MINIO_ROOT_USER}" \
 -e "MINIO_ROOT_PASSWORD=${MINIO_ROOT_PASSWORD}" \
 -v minio_data:/data \
 sep/minio:RELEASE.2025-09-07T16-13-09Z server /data --console-address ":9001"

================================================================================ 4. KẾT NỐI VÀ KIỂM TRA HỆ THỐNG

---

4.1. Truy cập Giao diện MinIO Console (Web Dashboard)

- Mở trình duyệt web và truy cập địa chỉ: http://localhost:9001
- Tên đăng nhập : MINIO_ROOT_USER trong .env
- Mật khẩu : MINIO_ROOT_PASSWORD trong .env
- Sau khi đăng nhập, Backend (Spring Boot) sẽ TỰ ĐỘNG tạo 3 Buckets khi khởi chạy:
  1. `face-profiles` : Chứa ảnh hồ sơ cán bộ / nhân viên / sinh viên.
  2. `security-evidence`: Chứa ảnh snapshot bằng chứng vi phạm an ninh.
  3. `camera-snapshots` : Ảnh tham chiếu ROI của camera.

  4.2. Cấu hình file `.env` của Backend
  Đảm bảo file `.env` ở thư mục gốc dự án hoặc trong thư mục `backend/` có các thông số:
  MINIO_ENDPOINT=http://localhost:9000
  MINIO_ROOT_USER=<đặt user của bạn>
  MINIO_ROOT_PASSWORD=<đặt mật khẩu ≥ 8 ký tự>

  4.3. Kiểm tra kết nối từ Backend
  Khi khởi chạy Backend (Spring Boot), kiểm tra dòng log sau để xác nhận kết nối MinIO thành công:
  [MINIO] Created MinIO bucket: face-profiles (hoặc verified thành công)
  [MINIO] Created MinIO bucket: security-evidence

================================================================================
```

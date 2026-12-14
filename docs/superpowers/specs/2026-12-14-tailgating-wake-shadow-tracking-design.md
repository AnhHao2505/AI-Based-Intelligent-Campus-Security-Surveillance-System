# Thiết Kế Chi Tiết: Phát Hiện Trà Trộn / Bám Đuôi Theo Vùng Bóng Quỹ Đạo (Co-Moving Wake & Shadow Tracking)

**Ngày:** 2026-12-14  
**Phạm vi:** `ai-service` (thuật toán `TailgatingDetector` & vòng đời đối soát `VideoPipeline`), `backend` (Flyway migration, `SecurityAlertMqttRouter`, `SuspicionService`), `frontend` (nhãn `trigger` & đồng bộ xoá thẻ `PENDING`).  
**Ngoài phạm vi:** `mobile` (ứng dụng Mobile không đăng ký/hiển thị luồng `/topic/suspicions`); không thêm phần cứng cửa từ (PACS) hay model AI phụ ngoài bộ `YOLO + ByteTrack + SCRFD/ArcFace` hiện có.

---

## 1. Mục đích & Bối cảnh (Intent & Why)

Tính năng `TAILGATING_SUSPECTED` (ra mắt ở `V180`, tinh chỉnh ở `V189`/`V191`/`V192`) có mục tiêu phát hiện **người cố tình trà trộn / bám đuôi sau một người hoặc nhóm người có quyền** để lọt vào vùng giám sát (ROI).

Tuy nhiên, thiết kế cũ dựa trên 2 nhánh tĩnh (`OCCLUSION` đè box 2D $\ge 50\%$ và `SUDDEN_APPEARANCE` sinh track mới giữa $\ge 2$ người) bộc lộ các hạn chế lớn trong thực tế vận hành CCTV:
1. **Nhánh `SUDDEN_APPEARANCE` gây báo giả cấu trúc**: Bất kỳ ai bước ra từ sau cột nhà, góc khuất, thang máy hoặc cửa phòng con nằm bên trong ROI khi đang có $\ge 2$ người đều bị báo nghi ngờ; ngược lại nếu nấp kín sau lưng **1** người rồi tách ra thì lại bị bỏ lọt do ngưỡng cứng `>= 2`.
2. **Nhánh `OCCLUSION` phụ thuộc góc lắp camera thấp & nghịch lý mất dấu**: Camera CCTV lắp cao chúc xuống 30°–45° nhìn hai người đi nối đuôi sát lưng chỉ có độ đè box 0%–35% (bỏ lọt); ngược lại nếu kẻ gian nấp sát kín 100% khiến YOLO/ByteTrack rơi mất box sau 2–3 frame thì bộ đếm cũng reset về 0 (bỏ lọt).
3. **Bỏ lọt trà trộn nhóm**: Người che trực tiếp ở hàng thứ 2 đang `VERIFYING` (do bị người `AUTHORIZED` đi đầu che mặt) không được tính làm `front`.
4. **Báo giả khi đứng yên / đi ngược chiều**: Không xét vector chuyển động nên hai người đứng nói chuyện hoặc đi lướt ngược chiều nhau vẫn kích hoạt.
5. **Rò rỉ `animal`, xung đột cooldown `30s`, và thiếu cơ chế tự xoá thẻ**: Chưa lọc `object_type == "person"`; cooldown cứng `30s` ở Edge làm mù camera trước kẻ trà trộn thứ 2 và vô hiệu hoá hàm `merge()` 30s của Backend; không tự xoá thẻ nghi ngờ khi người đi sau lộ mặt `AUTHORIZED` muộn hoặc khi đã nổ Sự cố đỏ (`UNKNOWN_PERSON` / `UNAUTHORIZED_PERSON` / ...).

---

## 2. Mục tiêu, Phi mục tiêu & Chống mục tiêu

### Mục tiêu (Goals)
1. **Loại bỏ hoàn toàn nhánh `SUDDEN_APPEARANCE`** và bộ đệm ảnh `_untracked` toàn vùng.
2. **Thay thế `OCCLUSION` tĩnh bằng thuật toán `Co-Moving Wake & Shadow Tracking`** dựa trên lịch sử quỹ đạo chân ngắn hạn và cụm dẫn đường có quyền, bắt trọn 3 mẫu hành vi:
   - **`TRAILING`** (*Đi bám sát sau người có quyền*): Bắt được cả góc camera treo cao (không đè box hoặc đè ít nhưng bám sát trong vùng đuôi ngược vector vận tốc và đi cùng hướng) lẫn góc thấp (đè box một phần khi đang cùng di chuyển).
   - **`SWALLOWED`** (*Nấp kín sau lưng người có quyền*): Người chưa xác thực đang bám sát sau cụm có quyền thì lách nấp kín làm biến mất box vào trong bóng của cụm đang tiếp tục đi trong ROI.
   - **`PEEL_OFF`** (*Tách ra từ sau người có quyền*): Người chưa xác thực tách trực tiếp ra từ hộp giới hạn của người/cụm có quyền đang di chuyển trong ROI.
3. **Hỗ trợ trà trộn sau nhóm (Transitive Group Bridging)**: Bắc cầu từ người `AUTHORIZED` dẫn đầu sang các thành viên đang di chuyển sát cùng cụm để bắt kẻ bám đuôi ở hàng thứ 2–3.
4. **Tự động xoá cứng thẻ nghi ngờ `PENDING` (`TAILGATING_RESOLVED`)** trong 2 trường hợp (đã chốt với Product Owner):
   - Người bị nghi ngờ lộ mặt muộn và được xác nhận **`AUTHORIZED`**.
   - Người bị nghi ngờ lộ diện đủ lâu tới mức hệ thống chính thức phát **Sự cố đỏ** (`UNKNOWN_PERSON`, `UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`, `FACE_SPOOF`, `DISGUISED_PERSON`) cho chính người đó — xoá thẻ nghi ngờ màu hổ phách trước đó để tránh trùng 2 thẻ và tránh tự nâng thành sự cố lần 2 sau 10 phút.
5. **Tương thích cấu hình & dữ liệu hiện có**: Giữ nguyên 2 khoá cấu hình UI (`AI_TAILGATING_COOLDOWN_SECONDS`, `SUSPICION_TTL_MINUTES`), công tắc `tailgating_alert_enabled` theo từng camera, và khả năng hiển thị các bản ghi lịch sử cũ (`OCCLUSION`, `SUDDEN_APPEARANCE`) trong DB.

### Phi mục tiêu (Non-goals)
- Không bắt Admin phải vẽ thêm vạch Tripwire hay hiệu chuẩn ma trận Homography 3D thủ công; tận dụng 100% Polygon ROI hiện có.
- Không nạp thêm mạng Deep Learning mới (như Re-ID hay Head Detector riêng) để bảo toàn FPS trên Edge.
- Không sửa đổi Mobile App.

### Chống mục tiêu (Anti-goals)
- **Không báo giả** khi hai người đứng yên trò chuyện hoặc đi ngược chiều cắt ngang nhau.
- **Không báo giả** trên track động vật (`object_type == "animal"`) hoặc lỗi detector vẽ box kép trên cùng 1 người (`is_double_box_glitch`).
- **Không bắn kép** 2 thẻ nghi ngờ cho cùng 1 kẻ gian vừa bị `SWALLOWED` rồi vài giây sau `PEEL_OFF` ra khỏi chính người dẫn đường đó.
- **Không xoá nhầm bằng chứng của kẻ lạ khác** khi 1 thẻ `PENDING` đang gộp 2 người bị nghi ngờ mà chỉ 1 người được giải toả (`AUTHORIZED` hoặc nổ Sự cố đỏ).

---

## 3. Các Phương án Đã Cân nhắc (Approaches)

1. **Phương án 1 — Tinh chỉnh `OCCLUSION` 2D + lọc chuyển động *(Bị loại)*:** Hạ ngưỡng đè box xuống ~30% và thêm kiểm tra di chuyển cùng chiều. *Lý do loại:* Vẫn thất bại trên camera lắp cao (hai người đi nối đuôi không đè box đủ 30%) và vẫn hở trường hợp nấp kín 100% làm YOLO mất box trước khi đủ 5 frame.
2. **Phương án 2 — Co-Moving Wake & Shadow Tracking *(Đã chọn)*:** Theo dõi vùng bóng quỹ đạo phía sau cụm người có quyền đang di chuyển kết hợp 3 mẫu `TRAILING` / `SWALLOWED` / `PEEL_OFF` và luồng thu hồi `TAILGATING_RESOLVED`. *Lý do chọn:* Giải quyết đồng thời góc camera cao, trà trộn nhóm, và nghịch lý nấp kín mất box mà không cần Admin vẽ thêm cấu hình mới.
3. **Phương án 3 — Đếm chênh lệch qua Vạch Cổng Ảo Tripwire *(Bị loại)*:** Bắt buộc vẽ vạch cửa có hướng và đếm $N_{\text{qua vạch}} > N_{\text{authorized}}$. *Lý do loại:* Phải thay đổi UI/DB cấu hình vùng camera, không dùng được cho vùng ROI mở, và vẫn hở khi kẻ gian nấp kín đúng khoảnh khắc đi qua vạch.

---

## 4. Thiết Kế Chi Tiết Theo Thành Phần

### 4.1. Thuật toán `TailgatingDetector` (`ai-service/src/core/tailgating_detector.py`)

#### A. Lọc đầu vào & Bộ nhớ quỹ đạo ngắn hạn (`_TrackMotionState`)
1. **Chỉ nhận `person`**:
   - Bỏ qua mọi phần tử trong `detected_tracks` có `getattr(bbox, "object_type", "person") != "person"` hoặc có bản ghi trong `persons` mang `getattr(person, "object_type", "person") != "person"`.
   - Với detection chưa được ByteTrack cấp ID (`track_id < 0`) nhưng là `person` trong ROI: chỉ giữ tối đa `2` frame gần nhất (`<= 0.6s`, giới hạn tối đa 6 mục) để nối `first_bbox` / `first_time` cho `PEEL_OFF` ngay khi ByteTrack vừa cấp ID ở frame kế tiếp; không còn giữ bộ đệm ảnh toàn vùng 30s như cũ.
2. **Lịch sử chuyển động theo track (`_TrackMotionState`)**:
   - Lưu hàng đợi mẫu `(timestamp, foot_point, bbox, in_roi)` trong cửa sổ trượt `_MOTION_WINDOW_SECONDS = 1.2s` (tự xoá track mất dấu quá `_TRACK_MEMORY_SECONDS = 60.0s`).
   - Lưu thêm `best_frame_crop: Optional[Tuple[np.ndarray, BoundingBox, Optional[np.ndarray]]]` cho các track chưa khớp mặt đang đi gần cụm có quyền (chỉ cập nhật khi diện tích box tốt hơn hoặc mới hơn, có trần tối đa `8` ảnh đệm trên mỗi camera để giới hạn RAM tuyệt đối).
   - **Vector dịch chuyển $\vec{v}$**: Tính từ mẫu cũ nhất cách hiện tại trong khoảng `[0.35s, 1.2s]` (hoặc mẫu đầu tiên của track nếu track đã sống $\ge 0.25\text{s}$ và có $\ge 3$ frame) tới `foot_point` hiện tại:
     $$\vec{v} = (x_{\text{now}} - x_{\text{old}},\; y_{\text{now}} - y_{\text{old}})$$
   - **Điều kiện đang di chuyển (`is_moving`)**:
     $$\frac{\|\vec{v}\|}{H} \ge \text{MIN\_MOVE\_RATIO} \quad (\text{mặc định } 0.20)$$
     trong đó $H$ là chiều cao trung bình của box track đó trong cửa sổ. Người đứng yên nói chuyện hoặc nhúc nhích tại chỗ có $\|\vec{v}\| / H < 0.20 \rightarrow \text{False}$.

#### B. Xây dựng Cụm dẫn đường có quyền (`Authorized Lead Cluster`)
1. **Hạt giống (`Seeds`)**:
   - Tập các track `tid` đang hiện diện ở frame này thoả đồng thời:
     - `has_own_face(persons.get(tid))` là `True` (`matched_code` tồn tại và `not is_inherited_identity`) VÀ `persons[tid].security_display_state == "AUTHORIZED"`.
     - `is_moving(tid)` là `True`.
     - Đang trong ROI (`in_roi(bbox)`) **hoặc** vừa bước ra khỏi ROI không quá `1.5s` (`roi_exit_time` cách `now <= 1.5s`) — giúp không đứt cặp khi người dẫn đầu vừa bước qua mép ra của vùng cửa 0.5–1 giây trước người bám đuôi vẫn còn trong ROI.
2. **Bắc cầu nhóm (`Transitive Cluster Expansion`)**:
   - Mở rộng cụm từ `Seeds` sang các track `M` đang hiện diện và đang di chuyển cùng hướng (`is_moving(M)` và $\cos(\vec{v}_{\text{seed}}, \vec{v}_M) \ge 0.60$) nếu `M` gắn kết không gian với một thành viên `L` đã thuộc cụm:
     - Đè box `occlusion_ratio(L.bbox, M.bbox) >= 0.25` (hoặc ngược lại), **hoặc**
     - Khoảng cách chân $d(\text{foot}_L, \text{foot}_M) \le 0.90 \times \overline{H}_{LM}$.
   - Mỗi thành viên trong cụm lưu tham chiếu tới `seed_identity_code` (mã nhân sự/khách `AUTHORIZED` gốc của cụm gần nhất) và vector vận tốc chuẩn hoá $\hat{v}_L$.
   - *Lưu ý quan trọng*: Một người `M` đi ở hàng thứ 2 chưa khớp mặt vừa được xét là **nghi phạm bám đuôi sau Seed**, vừa đóng vai trò **cầu nối vật lý** để bắt tiếp người `C` bám đuôi ở hàng thứ 3.

#### C. Ba Mẫu Phát Hiện Nghi Ngờ (Áp dụng cho `suspect` trong ROI, `not has_own_face(suspect)`)

Mọi cặp `(L, B)` trước khi xét đều phải qua bước lọc `not L.bbox.is_double_box_glitch(B.bbox)` để loại lỗi YOLO vẽ 2 box trùng khít cho 1 người.

1. **Mẫu 1 — `TRAILING` (Đi bám sát sau người/nhóm có quyền)**:
   - Track `B` hiện diện trong ROI, `not has_own_face(B)`, đi kèm thành viên cụm dẫn đường `L` thoả **một trong hai** điều kiện hình học:
     - *(Góc máy cao / chéo — Bám vùng bóng quỹ đạo)*: `is_moving(B)` là `True`, đi cùng chiều với `L` ($\cos(\vec{v}_L, \vec{v}_B) \ge 0.60$), khoảng cách chân $d(\text{foot}_L, \text{foot}_B) \le 0.95 \times \overline{H}_{LB}$, và chân `B` nằm ở **phía sau** `L` chiếu theo chiều di chuyển $\hat{v}_L$:
       $$(\text{foot}_L - \text{foot}_B) \cdot \hat{v}_L \ge 0.15 \times \overline{H}_{LB}$$
     - *(Góc máy thấp / ngang — Đè box động)*: `L.bbox.y2 > B.bbox.y2`, `L.bbox.is_front_back_pair(B.bbox, foot_tolerance)`, `occlusion_ratio(L.bbox, B.bbox) >= 0.25` (`AI_TAILGATING_OCCLUSION_RATIO` hạ mặc định từ `0.5` xuống `0.25`), và `B` không đi ngược chiều với `L` (nếu `B` đã có vector chuyển động đủ lớn thì $\cos(\vec{v}_L, \vec{v}_B) \ge 0.45$).
   - **Điều kiện bền vững**: Duy trì đủ `AI_TAILGATING_MIN_DURATION_SECONDS` (`1.0s`) và `AI_TAILGATING_MIN_FRAMES` (`5` frame), cho phép gián đoạn tối đa `AI_TAILGATING_GAP_TOLERANCE_SECONDS` (`0.5s`).

2. **Mẫu 2 — `SWALLOWED` (Nấp kín nhập vào bóng người/nhóm có quyền)**:
   - Khi `B` đang ở trạng thái ứng viên bám sát `L` (đã thấy `B` tối thiểu `>= 2` frame liên tiếp ở khoảng cách chân $\le 1.0 \times \overline{H}_{LB}$ phía sau `L` hoặc đè box $\ge 0.20$, đi cùng chiều hoặc tiệm cận `L`, ảnh rõ nhất của `B` đã lưu vào `best_frame_crop`):
   - Ở các frame kế tiếp, `B` **mất dấu khỏi `detected_tracks`** kéo dài vượt quá `gap_tolerance` (`> 0.5s`, và xét trong vòng `<= 1.5s` kể từ lúc mất dấu), trong khi:
     - `L` **vẫn hiện diện, đang di chuyển (`is_moving(L)`) bên trong ROI**.
     - Vị trí chân cuối cùng của `B` (trước khi biến mất) cách mép khung hình và mép thoát ROI đủ xa (không phải `B` tự bước ra ngoài khung hình/ra khỏi ROI ở hướng khác), và nằm trong vùng bóng bao quanh `L` tại thời điểm mất dấu ($d(\text{foot}_{B,\text{last}}, \text{foot}_{L,\text{at\_loss}}) \le 0.85 \times \overline{H}_{LB}$ hoặc `intersection_ratio >= 0.25`).
     - Vẫn chưa có `has_own_face(B)`.
   - Phát nghi ngờ `trigger = "SWALLOWED"` dùng chính `best_frame_crop` đã chụp lúc `B` còn thấy rõ ngay trước khi lách vào sau lưng `L`.
   - **Ghi "tín chỉ nhập bóng" (`_SwallowCredit`) lên cụm của `L` trong `5.0s`** mang theo `event_id` vừa phát: nếu trong `5.0s` có đúng 1 track mới tách ra từ `L` (`PEEL_OFF`), track mới đó **kế thừa `event_id` này** thay vì bắn trùng cảnh báo thứ 2 (và nhờ đó nếu track mới lộ mặt `AUTHORIZED` hoặc nổ Sự cố đỏ, hệ thống thu hồi được đúng thẻ `SWALLOWED` ban đầu dù ByteTrack đã cấp ID mới!).

3. **Mẫu 3 — `PEEL_OFF` (Tách ra từ bóng người/nhóm có quyền đang đi)**:
   - Chỉ hoạt động sau khi detector đã khởi động tối thiểu `>= 3` frame (tránh báo nhầm frame đầu tiên khi mở stream).
   - Một track `B` mới sinh trong ROI (`tid` chưa từng có trong `_tracks`), không phải `double_box_glitch` của track đang sống, không khớp với track độc lập nào vừa mất dấu ngoài vùng bóng trong `AI_TAILGATING_REAPPEAR_SECONDS` (`2.0s`).
   - Tại thời điểm xuất hiện đầu tiên (`first_bbox`, lấy từ frame `tid < 0` nối qua nếu có), `B` **tách trực tiếp ra từ một thành viên `L` đã tồn tại từ trước thuộc Cụm dẫn đường đang di chuyển**:
     - `first_bbox.intersection_ratio(L.prev_bbox) >= 0.25` (hoặc `first_bbox.intersection_ratio(L.bbox) >= 0.25`), **hoặc**
     - Khoảng cách chân $d(\text{foot}_{B,\text{first}}, \text{foot}_L) \le 0.65 \times \overline{H}_{LB}$.
   - Nếu `L` đang giữ `_SwallowCredit` còn hạn (`<= 5.0s`): tiêu thụ 1 credit để gắn `event_id` cũ sang `tid` mới của `B` (không phát thẻ mới).
   - Nếu không có credit: chờ `B` tồn tại đủ `AI_TAILGATING_MIN_FRAMES` (`5` frame) và `AI_TAILGATING_MIN_DURATION_SECONDS` (`1.0s`) mà vẫn `not has_own_face(B)` $\rightarrow$ phát nghi ngờ `trigger = "PEEL_OFF"` (kèm `front_identity_code` của cụm `L`, ảnh bằng chứng lúc vừa tách rõ mặt/dáng).

#### D. Quy tắc Chống lặp (Burst-aware Cooldown) & Gộp thẻ
- Mỗi `suspect_track_id` chỉ phát tối đa 1 sự kiện nghi ngờ.
- Khi sự kiện đầu tiên phát ra ở thời điểm $t_0$, camera mở một **cửa sổ gom đoàn ngắn `_GROUP_BURST_SECONDS = 5.0s`** (nhỏ hơn `SUSPICION_DEDUP_SECONDS = 30s` của Backend):
  - Trong vòng `5.0s` kể từ $t_0$: nếu có kẻ bám đuôi **thứ 2, thứ 3** khác `track_id` trong cùng đợt đi qua, Edge vẫn phát sự kiện để Backend `SuspicionService.merge()` gộp tất cả bằng chứng vào **cùng 1 thẻ `PENDING` duy nhất**.
  - Sau `5.0s` kể từ $t_0$: khoá phát đợt thẻ mới trên camera cho tới hết `t_0 + AI_TAILGATING_COOLDOWN_SECONDS` (mặc định `30s`, khớp chính xác mô tả cấu hình UI *"Khoảng thời gian chờ tối thiểu trước khi cùng một camera phát thêm một nghi ngờ người ẩn nấp sau người khác mới"*).
  - Nếu **tất cả** sự kiện trong đợt $t_0$ đều bị thu hồi bởi `TAILGATING_RESOLVED`, Edge xoá mốc cooldown $t_0$ ngay lập tức để một báo nhầm vừa tự xoá không làm mù camera trong 30 giây tiếp theo.

---

### 4.2. Cơ chế Tự động Thu hồi & Xoá Thẻ (`TAILGATING_RESOLVED`)

#### A. Phía `ai-service` (`TailgatingDetector` + `VideoPipeline`)
1. **Theo dõi liên kết nghi ngờ đang mở (`_PendingSuspicionLink`)**:
   - Khi phát `TAILGATING_SUSPECTED` cho `suspect_track_id`, lưu `track_id -> {event_id, camera_code, created_at}` (TTL dọn bộ nhớ `15 phút`).
   - Nếu `FrameAnalysisEngine` chuyển/gộp track (`old_tid -> new_tid`) hoặc `_SwallowCredit` nối `old_tid -> peel_off_tid`, ánh xạ `event_id` được chuyển sang `new_tid`.
2. **Hai điều kiện phát tin thu hồi `TAILGATING_RESOLVED`** (kiểm tra ở cuối bước phân tích mỗi frame trong `VideoPipeline.process_frame`, **sau** khi `alerts` đã đi qua `_gate_alerts`):
   - **Điều kiện 1 — `AUTHORIZED_LATE` (Xác minh mặt muộn có quyền)**:
     - Track `tid` đang giữ `event_id` nghi ngờ nay có `person = active_tracks.get(tid)` thoả: `has_own_face(person)` là `True` VÀ (`person.security_display_state == "AUTHORIZED"` hoặc `(person.face_info.access_checked and person.face_info.is_authorized)`).
   - **Điều kiện 2 — `SUPERSEDED_BY_INCIDENT` (Đã nổ Sự cố đỏ thật cho cùng người)**:
     - Trong danh sách `alerts` thực tế được phép phát đi ở frame này (đã qua `_gate_alerts`), có ít nhất một sự cố an ninh (`event_type` thuộc `UNKNOWN_PERSON`, `UNAUTHORIZED_PERSON`, `PERSON_INTRUSION`, `FACE_SPOOF`, `DISGUISED_PERSON`) có `alert.track_id == tid` (hoặc `person.alert_unknown_sent` / `person.alert_unauthorized_sent` / `person.alert_after_hours_sent` / `person.alert_disguised_sent` vừa bật cho `tid` và sự cố đã được gửi đi).
     - *Trường hợp đặc biệt*: Nếu camera **tắt** công tắc cảnh báo Người lạ (`_gate_alerts` chặn không gửi `UNKNOWN_PERSON`) mà chỉ **bật** `Nghi ngờ ẩn nấp`, thì không có Sự cố đỏ nào được bắn đi $\rightarrow$ **không** thu hồi thẻ nghi ngờ màu hổ phách.
3. **Định dạng gói tin MQTT `TAILGATING_RESOLVED`** (gửi trên cùng topic cảnh báo `icss/camera/{camera_code}/alert`, không cần upload ảnh):
   ```json
   {
     "event_id": "8f2e9c1a-...",
     "camera_code": "CAM-001",
     "event_type": "TAILGATING_RESOLVED",
     "target_event_id": "3b7a10d4-...",
     "resolution_reason": "AUTHORIZED_LATE",
     "user_code": "SE0001",
     "detected_at": "2026-12-14T15:58:00.123Z"
   }
   ```

#### B. Phía `backend` (`SecurityAlertMqttRouter`, `SuspicionService`, Flyway `V193`)
1. **Migration Flyway `V193__tailgating_wake_triggers.sql`**:
   - Cập nhật constraint `chk_surveillance_suspicions_trigger` trên bảng `surveillance_suspicions`:
     ```sql
     ALTER TABLE surveillance_suspicions
         DROP CONSTRAINT IF EXISTS chk_surveillance_suspicions_trigger;
     ALTER TABLE surveillance_suspicions
         ADD CONSTRAINT chk_surveillance_suspicions_trigger
         CHECK (trigger IN ('TRAILING', 'SWALLOWED', 'PEEL_OFF', 'OCCLUSION', 'SUDDEN_APPEARANCE'));
     ```
2. **Enum `SuspicionTrigger.java`**:
   - Bổ sung `TRAILING`, `SWALLOWED`, `PEEL_OFF`; giữ `OCCLUSION`, `SUDDEN_APPEARANCE` kèm chú thích `@Deprecated` (chỉ để đọc dữ liệu lịch sử cũ).
3. **Định tuyến MQTT tại `SecurityAlertMqttRouter.java`**:
   - Phân nhánh theo `event_type`:
     - `"TAILGATING_SUSPECTED"` $\rightarrow$ `suspicionService.ingest(...)` (như hiện tại).
     - `"TAILGATING_RESOLVED"` $\rightarrow$ `suspicionService.resolveByAi(...)` (cùng cơ chế bắt lỗi transient / dead-letter như `TAILGATING_SUSPECTED`; tuyệt đối không đẩy rơi sang `SecurityIncidentMqttConsumer`).
     - Các tin khác $\rightarrow$ `incidentConsumer.messageArrived(...)`.
4. **Logic xoá / gỡ gộp tại `SuspicionService.resolveByAi(SuspicionResolveEventDto dto)`**:
   - Validate `target_event_id` không rỗng (`<= 64` ký tự).
   - Tìm bản ghi `SurveillanceSuspicion` theo `event_id = :target` hoặc `evidence @> '{"events":[{"event_id":"..."}]}'` kèm khoá `PESSIMISTIC_WRITE` (`findByEventOrMergedEventForUpdate`).
   - Nếu không tìm thấy hoặc `status != SuspicionStatus.PENDING` (ví dụ bảo vệ đã bấm `Nâng thành sự cố` hoặc `Bỏ qua` trước đó): bỏ qua an toàn (idempotent), trả `Optional.empty()`.
   - Lọc bỏ phần tử có `event_id == target_event_id` khỏi mảng `evidence.events`:
     - **Trường hợp 1 — Mảng `events` sau khi lọc rỗng (chiếm đa số — thẻ 1 người hoặc tất cả người trong thẻ đều đã giải toả)**:
       - Xoá cứng bản ghi khỏi DB (`suspicionRepository.delete(suspicion); suspicionRepository.flush();`).
       - Sau khi transaction commit (`afterCommit`), đẩy thông báo xoá qua WebSocket `/topic/suspicions`:
         `Map.of("id", deletedId, "cameraId", camId, "cameraCode", camCode, "status", "DELETED", "deleted", true)`.
     - **Trường hợp 2 — Mảng `events` vẫn còn sự kiện của kẻ bám đuôi khác chưa giải toả (thẻ gộp nhiều người)**:
       - Ghi lại `evidence.events` mới; nếu sự kiện bị gỡ là sự kiện đầu tiên thì cập nhật lại `trigger`, `snapshotPath`, `cropPath` theo phần tử đầu tiên còn lại trong `events`.
       - Lưu DB và đẩy `SuspicionResponse` (`status = PENDING`) cập nhật qua `/topic/suspicions`.

#### C. Phía `frontend` (`suspicionHelpers.js`, `usePendingSuspicions.js`, `SuspicionHistoryPage.jsx`)
1. **`suspicionHelpers.js`**:
   - Cập nhật `SUSPICION_TRIGGER_LABELS` thêm 3 nhãn mới (`TRAILING`, `SWALLOWED`, `PEEL_OFF`) và giữ 2 nhãn lịch sử (`OCCLUSION`, `SUDDEN_APPEARANCE`).
   - Hàm `applyPendingUpdate(list, updated)` hiện tại đã tự loại mọi bản ghi có `updated.status !== "PENDING"`, nên khi nhận `{ id, status: "DELETED", deleted: true }` thẻ sẽ biến mất ngay lập tức khỏi `SuspicionPanel`, badge số trên chip camera, và viền nhấp nháy hổ phách trên ô video `GuardSurveillancePage`.
2. **`usePendingSuspicions.js`**:
   - Khi nhận payload có `updated.deleted === true` hoặc `updated.status === "DELETED"`, xoá `updated.id` khỏi `knownIdsRef.current` và gọi `apply(updated)` (không phát âm báo).
3. **`SuspicionHistoryPage.jsx`**:
   - Đã subscribe `SUSPICIONS_TOPIC` gọi `load()`, nên khi bản ghi bị xoá khỏi DB trang lịch sử cũng tự động làm mới không còn hiển thị thẻ đã xoá.

---

## 5. Phần Giao Lại Cho Builder Quyết Định Khi Code (Left to Builder)

- Cấu trúc class/helper nội bộ trong `tailgating_detector.py` và cách dọn các hằng số cũ không còn dùng trong `config.py` / `runtime_config.py` (miễn không làm gãy các test cấu hình runtime nếu có gọi tới `tailgating_cooldown_seconds`).
- Cách nối callback chuyển tiếp `track_id` khi `FrameAnalysisEngine` gộp track cũ sang track mới sang `TailgatingDetector` sao cho ít coupling nhất.
- Bố cục chi tiết của các test case trong `ai-service/tests/test_tailgating_detector.py`, `backend/src/test/java/com/fa26se040/icss/service/SuspicionIntegrationTest.java`, và test helper ở `frontend/src/utils/__tests__/`.

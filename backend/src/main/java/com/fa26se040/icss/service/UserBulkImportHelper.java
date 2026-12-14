package com.fa26se040.icss.service;

import com.fa26se040.icss.config.TechnicalDefaults;
import com.fa26se040.icss.dto.BulkImportRowResult;
import com.fa26se040.icss.dto.accesscontrol.snapshot.UserAccountAuditSnapshot;
import com.fa26se040.icss.enums.AuditAction;
import com.fa26se040.icss.enums.AuditTargetType;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.exception.AuditWriteException;
import com.fa26se040.icss.exception.FaceErrorCode;
import com.fa26se040.icss.exception.SystemErrorReference;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.util.StringNormalizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
@Slf4j
public class UserBulkImportHelper {

    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,6}$");

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final FaceDataService faceDataService;
    private final MinioStorageService minioStorageService;
    private final NotificationService notificationService;
    private final UserAccessLevelHelper userAccessLevelHelper;
    /** V140: USER_FACE_IMAGE_MAX_KB đọc mỗi dòng. */
    private final SystemConfigService systemConfigService;

    /** PR-AUDIT: field injection để giữ constructor; null thì không ghi audit. */
    @Autowired(required = false)
    private AuditService auditService;

    @org.springframework.beans.factory.annotation.Value("${icss.technical.user-face-image-max-kb:550}")
    private int userFaceImageMaxKb = TechnicalDefaults.USER_FACE_IMAGE_MAX_KB;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BulkImportRowResult processSingleRow(
            int rowIndex,
            String rawUserCode,
            String rawFullName,
            String rawEmail,
            Role role,
            UUID importBatchId,
            byte[] imageBytes,
            String imageFileName,
            String tempPassword
    ) {
        String userCode = StringNormalizer.normCode(rawUserCode);
        String fullName = StringNormalizer.normName(rawFullName);
        String email = StringNormalizer.normEmail(rawEmail);
        String roleStr = role != null ? role.name() : null;

        // 1. Validate fields & gom lý do lỗi
        List<String> errors = new ArrayList<>();
        if (userCode.isBlank()) {
            errors.add("Mã người dùng không được để trống");
        } else if (userCode.length() > 50) {
            errors.add("Mã người dùng không được vượt quá 50 ký tự");
        } else if (!userRepository.findExistingUserCodes(Set.of(userCode)).isEmpty()) {
            errors.add("Mã người dùng đã tồn tại trong hệ thống");
        }

        if (fullName.isBlank()) {
            errors.add("Họ và tên không được để trống");
        } else if (fullName.length() > 100) {
            errors.add("Họ và tên không được vượt quá 100 ký tự");
        }

        if (email.isBlank()) {
            errors.add("Email không được để trống");
        } else if (email.length() > 100) {
            errors.add("Email không được vượt quá 100 ký tự");
        } else if (!EMAIL_PATTERN.matcher(email).matches()) {
            errors.add("Định dạng Email không hợp lệ");
        } else if (!userRepository.findExistingEmails(Set.of(email)).isEmpty()) {
            errors.add("Email đã tồn tại trong hệ thống");
        }

        if (!errors.isEmpty()) {
            return buildError(rowIndex, userCode, fullName, email, roleStr, String.join(". ", errors));
        }

        // 2. Validate face image
        if (imageBytes == null || imageBytes.length == 0) {
            return buildError(rowIndex, userCode, fullName, email, roleStr, "Không tìm thấy file ảnh tương ứng trong thư mục images/ (yêu cầu images/" + userCode + ".jpg hoặc .png)",
                    FaceErrorCode.ERR_FACE_002.getCode());
        }
        // V140: cùng giới hạn USER_FACE_IMAGE_MAX_KB với đăng ký đơn lẻ (FaceDataService.registerFace)
        int maxKb = userFaceImageMaxKb;
        if (imageBytes.length > (long) maxKb * 1024) {
            return buildError(rowIndex, userCode, fullName, email, roleStr, FaceDataService.faceImageTooLargeMessage(maxKb, imageBytes.length),
                    FaceErrorCode.ERR_FACE_003.getCode());
        }

        String lowerImgName = imageFileName != null ? imageFileName.toLowerCase() : "";
        if (!(lowerImgName.endsWith(".jpg") || lowerImgName.endsWith(".jpeg") || lowerImgName.endsWith(".png"))) {
            return buildError(rowIndex, userCode, fullName, email, roleStr, "Định dạng file ảnh không hợp lệ. Chỉ chấp nhận file JPG hoặc PNG.",
                    FaceErrorCode.ERR_FACE_004.getCode());
        }

        // 3. Perform DB User creation & Face Registration inside try-catch
        try {
            Role effectiveRole = role != null ? role : Role.NORMAL_USER;
            int defaultAccessLevel = userAccessLevelHelper.resolveDefaultAccessLevel(effectiveRole);
            User user = User.builder()
                    .userCode(userCode)
                    .fullName(fullName)
                    .email(email)
                    .password(passwordEncoder.encode(tempPassword))
                    .role(effectiveRole)
                    .accessLevel(defaultAccessLevel)
                    .isActive(true)
                    .createdAt(OffsetDateTime.now())
                    .updatedAt(OffsetDateTime.now())
                    .importBatchId(importBatchId)
                    .build();

            userRepository.save(user);

            MultipartFile imageMultipart = new InMemoryMultipartFile(
                    "frontImage",
                    imageFileName,
                    getContentType(imageFileName),
                    imageBytes
            );

            faceDataService.registerFace(userCode, imageMultipart);

            // PR-AUDIT (B3): CREATE / USER_ACCOUNT trong transaction riêng của dòng (correlation = importBatchId do
            // UserBulkImportService đặt). Dòng lỗi rollback -> không có audit tài khoản (đã nằm trong số liệu của lô).
            if (auditService != null) {
                auditService.record(AuditTargetType.USER_ACCOUNT, AuditAction.CREATE, user.getId().toString(), null, user,
                        null, UserAccountAuditSnapshot.of(user.getUserCode(), effectiveRole.name(), defaultAccessLevel,
                                true, false, true), null, auditService.resolveCurrentActor("USER_BULK_IMPORT"));
            }

            // 6c. Gửi email chứa mật khẩu — M-04a: sau khi transaction REQUIRES_NEW của dòng này commit
            sendAccountSetupEmailAfterCommit(email, fullName, userCode, tempPassword);

            return BulkImportRowResult.builder()
                    .rowIndex(rowIndex)
                    .userCode(userCode)
                    .fullName(fullName)
                    .email(email)
                    .role(roleStr)
                    .status("SUCCESS")
                    .build();

        } catch (Exception e) {
            // Mark transaction as rollback-only so User/FaceData DB records are undone
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            // Ảnh đã tải lên (nếu có) được FaceDataService xoá sau khi transaction của dòng này rollback (afterCompletion);
            // không xoá thêm ở đây

            // B1: lỗi ảnh khuôn mặt (registerFace) giữ câu chuẩn và mang mã ERR_FACE_xxx vào kết quả dòng
            Optional<FaceErrorCode> faceErrorCode = FaceErrorCode.of(e);
            if (faceErrorCode.isPresent()) {
                log.error("Lỗi khi xử lý dòng {}: {}", rowIndex, e.getMessage());
                return buildError(rowIndex, userCode, fullName, email, roleStr, e.getMessage(), faceErrorCode.get().getCode());
            }
            // Ghi audit lỗi: câu cố định của AuditService, cùng mã ERR_AUDIT_001 như response HTTP
            if (e instanceof AuditWriteException auditError) {
                log.error("Lỗi khi xử lý dòng {}: {}", rowIndex, auditError.getMessage());
                return buildError(rowIndex, userCode, fullName, email, roleStr, auditError.getMessage(), auditError.getCode());
            }
            // Lỗi không lường trước (vd. RuntimeException "Lỗi xử lý khuôn mặt: ..." của registerFace): cột lỗi chỉ có câu
            // chung + mã tra cứu; lớp exception, message nội bộ và stack chỉ ghi log server kèm cùng mã
            String errorId = SystemErrorReference.newErrorId();
            log.error("Lỗi không lường trước khi xử lý dòng {} [{}] [errorId={}]: ", rowIndex, userCode, errorId, e);
            return buildError(rowIndex, userCode, fullName, email, roleStr, SystemErrorReference.message(errorId), null);
        }
    }

    /**
     * M-04a: mỗi dòng có transaction REQUIRES_NEW riêng (luồng nạp bên ngoài không có transaction), nên đăng ký vào
     * transaction của dòng: dòng commit thì mail đi ngay, không đợi cả lô; dòng bị setRollbackOnly ở nhánh catch thì
     * không gửi. Mail chạy nền (M-04b), lỗi xếp hàng chỉ ghi WARN, không ghi mật khẩu.
     */
    private void sendAccountSetupEmailAfterCommit(String email, String fullName, String userCode, String tempPassword) {
        Runnable task = () -> {
            try {
                notificationService.sendStaffAccountSetupEmail(email, fullName, userCode, tempPassword);
            } catch (Exception mailEx) {
                log.warn("Gửi email mật khẩu cho [{}] thất bại nhưng giữ tài khoản: {}", userCode, mailEx.getClass().getSimpleName());
            }
        };

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private BulkImportRowResult buildError(int rowIndex, String userCode, String fullName, String email, String role, String errorMessage) {
        return buildError(rowIndex, userCode, fullName, email, role, errorMessage, null);
    }

    private BulkImportRowResult buildError(int rowIndex, String userCode, String fullName, String email, String role, String errorMessage,
                                           String errorCode) {
        return BulkImportRowResult.builder()
                .rowIndex(rowIndex)
                .userCode(userCode)
                .fullName(fullName)
                .email(email)
                .role(role)
                .status("FAILED")
                .errorMessage(errorMessage)
                .errorCode(errorCode)
                .build();
    }

    private String getContentType(String filename) {
        if (filename == null) return "image/jpeg";
        String lower = filename.toLowerCase();
        if (lower.endsWith(".png")) return "image/png";
        return "image/jpeg";
    }

    public static class InMemoryMultipartFile implements MultipartFile {
        private final String name;
        private final String originalFilename;
        private final String contentType;
        private final byte[] bytes;

        public InMemoryMultipartFile(String name, String originalFilename, String contentType, byte[] bytes) {
            this.name = name;
            this.originalFilename = originalFilename;
            this.contentType = contentType;
            this.bytes = bytes;
        }

        @Override public String getName() { return name; }
        @Override public String getOriginalFilename() { return originalFilename; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return bytes == null || bytes.length == 0; }
        @Override public long getSize() { return bytes != null ? bytes.length : 0; }
        @Override public byte[] getBytes() { return bytes; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
        @Override public void transferTo(File dest) throws IOException {
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                fos.write(bytes);
            }
        }
    }
}

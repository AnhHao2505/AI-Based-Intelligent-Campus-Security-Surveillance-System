package com.fa26se040.icss.service;

import com.fa26se040.icss.config.AsyncConfig;
import com.fa26se040.icss.dto.AuthResponse;
import com.fa26se040.icss.dto.ForgotPasswordRequest;
import com.fa26se040.icss.dto.GoogleLoginRequest;
import com.fa26se040.icss.dto.LoginRequest;
import com.fa26se040.icss.dto.ResetPasswordRequest;
import com.fa26se040.icss.dto.UserInfo;
import com.fa26se040.icss.entity.PasswordResetToken;
import com.fa26se040.icss.entity.User;
import com.fa26se040.icss.enums.ConfigKey;
import com.fa26se040.icss.enums.NotificationType;
import com.fa26se040.icss.enums.Role;
import com.fa26se040.icss.exception.UnauthorizedException;
import com.fa26se040.icss.repository.PasswordResetTokenRepository;
import com.fa26se040.icss.repository.UserRepository;
import com.fa26se040.icss.repository.UserTokenVersionRepository;
import com.fa26se040.icss.security.GoogleTokenVerifier;
import com.fa26se040.icss.security.JwtTokenProvider;
import com.fa26se040.icss.security.LoginAttemptLimiter;
import com.fa26se040.icss.util.LogMasker;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    /**
     * PR-AU (BR-AU-32): một câu duy nhất cho MỌI lần đăng nhập thất bại (local và Google): e-mail không có tài khoản,
     * sai mật khẩu, tài khoản vô hiệu hoá / đã xoá (kể cả nhập đúng mật khẩu), đang bị khoá tạm, Google chưa đăng ký,
     * token Google sai. Khác câu là dò được e-mail nào có tài khoản.
     */
    public static final String LOGIN_FAILED_MESSAGE =
            "Thông tin đăng nhập không đúng. Nếu bạn chắc chắn thông tin đúng, hãy liên hệ quản trị viên.";

    /** PR-AU: một câu cho mọi lỗi token đặt lại mật khẩu (không hợp lệ, đã dùng, hết hạn, tài khoản khoá / không tồn tại). */
    public static final String RESET_LINK_INVALID_MESSAGE = "Liên kết không hợp lệ hoặc đã hết hạn.";

    /** Đổi mật khẩu: sai mật khẩu hiện tại. */
    public static final String CURRENT_PASSWORD_INCORRECT_MESSAGE = "Mật khẩu hiện tại không đúng.";
    /** Đổi mật khẩu: tài khoản chưa có mật khẩu cục bộ (chỉ đăng nhập bằng Google). Đặt mật khẩu qua luồng "Quên mật khẩu". */
    public static final String NO_LOCAL_PASSWORD_MESSAGE =
            "Tài khoản này đăng nhập bằng Google và chưa có mật khẩu. Để đặt mật khẩu, hãy dùng \"Quên mật khẩu?\" ở màn hình đăng nhập.";
    /** Đổi mật khẩu: mật khẩu mới trùng mật khẩu hiện tại. */
    public static final String NEW_PASSWORD_SAME_AS_CURRENT_MESSAGE = "Mật khẩu mới phải khác mật khẩu hiện tại.";
    /** Đổi mật khẩu: tài khoản đang trong đợt khoá tạm (dùng chung bộ đếm với đăng nhập). */
    public static final String CHANGE_PASSWORD_LOCKED_MESSAGE =
            "Bạn đã nhập sai mật khẩu quá nhiều lần. Vui lòng thử lại sau ít phút.";

    /** reference_type của thông báo ACCOUNT_LOCKED (reference_id = id tài khoản). */
    static final String REF_TYPE_USER = "USER";

    private final UserRepository userRepository;
    private final GoogleTokenVerifier googleTokenVerifier;
    private final JwtTokenProvider jwtTokenProvider;
    private final PasswordEncoder passwordEncoder;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final NotificationService notificationService;
    private final SystemConfigService systemConfigService;
    private final LoginAttemptLimiter loginAttemptLimiter;
    private final InAppNotificationService inAppNotificationService;
    /** V160: tăng phiên bản phiên đăng nhập khi đổi / đặt lại mật khẩu (thu hồi mọi JWT cũ). */
    private final UserTokenVersionRepository userTokenVersionRepository;

    /**
     * PR-AU2 (R1): pool nền có sẵn (AsyncConfig, luồng "mail-"). Cảnh báo khoá tài khoản chạy trên pool này để phản hồi
     * đăng nhập không phải chờ ghi thông báo / xếp mail — nếu chờ, lần sai làm khoá của e-mail có thật sẽ chậm hơn
     * e-mail không có thật và lộ tài khoản qua thời gian phản hồi. Inject qua field để giữ nguyên constructor.
     */
    @Autowired
    @Qualifier(AsyncConfig.MAIL_EXECUTOR)
    private TaskExecutor lockNotificationExecutor;

    /** PR-AUDIT: audit module AUTH; field injection để giữ constructor (unit test dựng bằng tay), null thì không ghi. */
    @Autowired(required = false)
    private AuthAuditRecorder authAudit;

    @Value("${app.jwt.expiration-ms}")
    private long jwtExpirationMs;

    @Value("${app.frontend-base-url}")
    private String frontendBaseUrl;

    /**
     * PR-AU (P2): hash BCrypt giả, tạo một lần lúc khởi động bằng chính PasswordEncoder của hệ thống (cùng cost với
     * hash thật). E-mail không có tài khoản vẫn chạy matches với hash này để thời gian phản hồi như e-mail có thật.
     */
    private String dummyPasswordHash;

    @PostConstruct
    void initDummyPasswordHash() {
        dummyPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * S2: không để lộ e-mail nào có tài khoản. Controller luôn trả cùng một câu; chỉ tài khoản tồn tại,
     * đang hoạt động và chưa xoá mới được tạo token và gửi mail. Lỗi gửi mail cũng không lộ ra ngoài.
     */
    public void sendResetLink(ForgotPasswordRequest request) {
        String email = request.getEmail();
        log.info("Sending reset password link to email: {}", LogMasker.maskEmail(email));

        User account = userRepository.findByEmailAndIsActiveTrue(email)
                .filter(u -> u.getDeletedAt() == null)
                .orElse(null);
        if (account == null) {
            log.info("Reset link not sent: no active account for the given email");
            return;
        }

        // PR-AUDIT (B3, B5): PASSWORD_RESET_REQUESTED trước khi tạo token. Ghi audit lỗi -> không tạo token, không gửi mail,
        // nhưng phản hồi vẫn là câu chung S2 (không để lộ e-mail có tài khoản qua mã lỗi). Không ghi token / link.
        if (authAudit != null) {
            try {
                authAudit.passwordResetRequested(LoginAttemptLimiter.normalize(email), account);
            } catch (RuntimeException e) {
                log.error("Reset link not sent for userId={}: audit write failed ({})", account.getId(), e.getClass().getSimpleName());
                return;
            }
        }

        // M-03: hạn link lấy từ cấu hình lúc tạo token; mail ghi đúng số phút này
        int validMinutes = systemConfigService.getInt(ConfigKey.PASSWORD_RESET_TOKEN_MINUTES);
        String token = java.util.UUID.randomUUID().toString();
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .token(token)
                .email(email)
                .expiredAt(java.time.OffsetDateTime.now().plusMinutes(validMinutes))
                .build();

        passwordResetTokenRepository.save(resetToken);

        String baseUrl = frontendBaseUrl.endsWith("/") ? frontendBaseUrl.substring(0, frontendBaseUrl.length() - 1) : frontendBaseUrl;
        String resetLink = baseUrl + "/?token=" + token;
        // M-04b: gửi nền, request trả về ngay (vẫn cùng một phản hồi S2). Chỉ lỗi xếp hàng (pool đầy) mới về tới đây;
        // không log link hay token
        try {
            notificationService.sendResetPasswordEmail(email, resetLink, validMinutes);
        } catch (Exception e) {
            log.warn("Could not queue reset password email: {}", e.getClass().getSimpleName());
        }
    }

    /**
     * KT-01: chính sách mật khẩu cho form đặt lại mật khẩu (chưa đăng nhập) — cùng nguồn với validateNewPassword,
     * đọc PASSWORD_MIN_LENGTH lúc gọi nên sửa cấu hình có hiệu lực ngay.
     */
    public com.fa26se040.icss.dto.PasswordPolicyResponse passwordPolicy() {
        return new com.fa26se040.icss.dto.PasswordPolicyResponse(
                systemConfigService.getInt(ConfigKey.PASSWORD_MIN_LENGTH), true);
    }

    /**
     * BE-06 (V119): mật khẩu mới dài ít nhất PASSWORD_MIN_LENGTH ký tự, có ít nhất 1 chữ cái và 1 chữ số.
     * Câu lỗi nội suy giá trị cấu hình hiện hành.
     */
    void validateNewPassword(String newPassword) {
        int minLength = systemConfigService.getInt(ConfigKey.PASSWORD_MIN_LENGTH);
        String value = newPassword != null ? newPassword : "";
        boolean hasLetter = value.codePoints().anyMatch(Character::isLetter);
        boolean hasDigit = value.codePoints().anyMatch(Character::isDigit);
        if (value.codePointCount(0, value.length()) < minLength || !hasLetter || !hasDigit) {
            throw new IllegalArgumentException(
                    "Mật khẩu mới phải có ít nhất " + minLength + " ký tự, gồm cả chữ cái và chữ số.");
        }
    }

    @org.springframework.transaction.annotation.Transactional
    public void resetPassword(ResetPasswordRequest request) {
        log.info("Resetting password using token");
        // PR-AU (P7): mọi lỗi token trả cùng một câu, lý do cụ thể chỉ ghi log
        PasswordResetToken token = passwordResetTokenRepository.findByToken(request.getToken()).orElse(null);
        if (token == null) {
            log.warn("Password reset rejected: token not found");
            throw new UnauthorizedException(RESET_LINK_INVALID_MESSAGE);
        }

        if (Boolean.TRUE.equals(token.getIsUsed())) {
            log.warn("Password reset rejected: token already used");
            throw new UnauthorizedException(RESET_LINK_INVALID_MESSAGE);
        }

        if (token.getExpiredAt().isBefore(java.time.OffsetDateTime.now())) {
            log.warn("Password reset rejected: token expired");
            throw new UnauthorizedException(RESET_LINK_INVALID_MESSAGE);
        }

        User user = userRepository.findByEmailAndIsActiveTrue(token.getEmail()).orElse(null);
        if (user == null) {
            log.warn("Password reset rejected: account of the token is missing, deactivated or deleted");
            throw new UnauthorizedException(RESET_LINK_INVALID_MESSAGE);
        }

        // BE-06: mật khẩu mới đủ độ dài (PASSWORD_MIN_LENGTH) và có cả chữ lẫn số; lỗi thì token chưa bị dùng
        validateNewPassword(request.getNewPassword());

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userRepository.save(user);
        // V160: mọi JWT phát trước đó hết hiệu lực; cùng transaction với mật khẩu mới
        revokeIssuedTokens(user);

        token.setIsUsed(true);
        passwordResetTokenRepository.save(token);
        // PR-AUDIT (B3, B5): cùng transaction với đổi mật khẩu — ghi audit lỗi thì mật khẩu không đổi, token chưa dùng
        if (authAudit != null) {
            authAudit.passwordResetCompleted(user);
        }
        log.info("Password successfully reset for user: {}", user.getId());
    }

    /**
     * Người đang đăng nhập tự đổi mật khẩu của chính mình (tài khoản lấy theo e-mail trong phiên, không nhận id từ client).
     * <ol>
     *   <li>tài khoản không có mật khẩu cục bộ (chỉ đăng nhập Google) -> 400 mã NO_LOCAL_PASSWORD ngay, không so mật khẩu,
     *       không đếm vào bộ đếm khoá, không audit, không đổi token_version (đặt mật khẩu qua "Quên mật khẩu");</li>
     *   <li>chạy passwordEncoder.matches đúng một lần với mật khẩu hiện tại;</li>
     *   <li>giữ một lượt thử trên CHUNG bộ đếm với đăng nhập (LoginAttemptLimiter, V114): đang khoá / hết lượt -> 429;</li>
     *   <li>sai mật khẩu hiện tại -> đếm, đủ LOGIN_MAX_FAILED_ATTEMPTS thì khoá LOGIN_LOCK_MINUTES phút, ghi ACCOUNT_LOCKED
     *       và báo chủ tài khoản + ADMIN như đăng nhập sai -> 400;</li>
     *   <li>đúng -> xoá bộ đếm; mật khẩu mới phải đạt chính sách (validateNewPassword) và khác mật khẩu hiện tại -> 400;</li>
     *   <li>lưu hash BCrypt, ghi audit PASSWORD_CHANGED cùng transaction (audit lỗi -> mật khẩu không đổi).</li>
     * </ol>
     * Lỗi 400 / 429 không rollback để bộ đếm vừa ghi được giữ lại. Không log mật khẩu, hash hay token.
     * V160: tăng phiên bản phiên đăng nhập cùng transaction -> mọi JWT cũ của tài khoản hết hiệu lực; trả JWT mới
     * (phiên bản mới) để phiên đang đổi mật khẩu dùng tiếp.
     */
    @org.springframework.transaction.annotation.Transactional(noRollbackFor = {IllegalArgumentException.class,
            com.fa26se040.icss.exception.RateLimitExceededException.class})
    public com.fa26se040.icss.dto.ChangePasswordResponse changePassword(String email,
            com.fa26se040.icss.dto.ChangePasswordRequest request) {
        User user = email == null ? null : userRepository.findByEmailAndIsActiveTrue(email)
                .filter(u -> u.getDeletedAt() == null)
                .orElse(null);
        if (user == null) {
            throw new UnauthorizedException("User session is invalid or account is deactivated");
        }
        String currentPassword = request.currentPassword() != null ? request.currentPassword() : "";
        String newPassword = request.newPassword() != null ? request.newPassword() : "";

        // Chưa có mật khẩu cục bộ: không phải lần nhập sai, nên không giữ lượt / đếm / khoá (không khoá lây sang đăng nhập Google).
        // Endpoint đã yêu cầu đăng nhập và chỉ nói về chính tài khoản của người gọi nên không lộ thông tin tài khoản khác.
        if (user.getPassword() == null || user.getPassword().isBlank()) {
            log.warn("Password change rejected: account has no local password, userId={}", user.getId());
            throw new com.fa26se040.icss.exception.NoLocalPasswordException(NO_LOCAL_PASSWORD_MESSAGE);
        }
        boolean currentMatches = passwordEncoder.matches(currentPassword, user.getPassword().trim());

        java.util.OptionalInt attempt = loginAttemptLimiter.reserveAccountAttempt(user);
        if (attempt.isEmpty()) {
            log.warn("Password change rejected: account temporarily locked for userId={}", user.getId());
            throw new com.fa26se040.icss.exception.RateLimitExceededException(CHANGE_PASSWORD_LOCKED_MESSAGE);
        }
        if (!currentMatches) {
            boolean newlyLocked = loginAttemptLimiter.lockAccountIfThresholdReached(user, attempt.getAsInt());
            log.warn("Password change rejected: wrong current password for userId={}", user.getId());
            if (newlyLocked) {
                auditAccountLocked(LoginAttemptLimiter.normalize(user.getEmail()), user);
                notifyAccountLockedAfterCommit(user);
            }
            throw new IllegalArgumentException(CURRENT_PASSWORD_INCORRECT_MESSAGE);
        }
        if (!loginAttemptLimiter.resetAccountIfNotLocked(user)) {
            log.warn("Password change rejected: account locked concurrently for userId={}", user.getId());
            throw new com.fa26se040.icss.exception.RateLimitExceededException(CHANGE_PASSWORD_LOCKED_MESSAGE);
        }

        validateNewPassword(newPassword);
        if (newPassword.equals(currentPassword)) {
            throw new IllegalArgumentException(NEW_PASSWORD_SAME_AS_CURRENT_MESSAGE);
        }

        user.setPassword(passwordEncoder.encode(newPassword));
        userRepository.save(user);
        revokeIssuedTokens(user);
        if (authAudit != null) {
            authAudit.passwordChanged(user);
        }
        log.info("Password changed by the account owner, userId={}", user.getId());
        return new com.fa26se040.icss.dto.ChangePasswordResponse(
                jwtTokenProvider.generateToken(user), "Bearer", jwtExpirationMs / 1000);
    }

    /**
     * G4 P1: nhập lại mật khẩu để xác nhận thao tác nhạy cảm (AI Profile). Dùng CHUNG bộ đếm với đăng nhập / đổi mật khẩu
     * (LoginAttemptLimiter, V114): đang khoá / hết lượt -> 429; sai -> đếm, đủ LOGIN_MAX_FAILED_ATTEMPTS thì khoá
     * LOGIN_LOCK_MINUTES phút, ghi ACCOUNT_LOCKED và báo chủ tài khoản + ADMIN như đăng nhập sai; đúng -> xoá bộ đếm.
     * Chạy trong transaction riêng để bộ đếm được lưu kể cả khi thao tác của người gọi rollback. Người gọi tự kiểm tài
     * khoản có mật khẩu cục bộ trước khi gọi.
     *
     * @return true nếu mật khẩu đúng
     */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
            noRollbackFor = com.fa26se040.icss.exception.RateLimitExceededException.class)
    public boolean confirmPassword(User user, String rawPassword) {
        boolean matches = rawPassword != null && passwordEncoder.matches(rawPassword, user.getPassword().trim());
        java.util.OptionalInt attempt = loginAttemptLimiter.reserveAccountAttempt(user);
        if (attempt.isEmpty()) {
            log.warn("Password confirmation rejected: account temporarily locked for userId={}", user.getId());
            throw new com.fa26se040.icss.exception.RateLimitExceededException(CHANGE_PASSWORD_LOCKED_MESSAGE);
        }
        if (!matches) {
            if (loginAttemptLimiter.lockAccountIfThresholdReached(user, attempt.getAsInt())) {
                auditAccountLocked(LoginAttemptLimiter.normalize(user.getEmail()), user);
                notifyAccountLockedAfterCommit(user);
            }
            log.warn("Password confirmation rejected: wrong password for userId={}", user.getId());
            return false;
        }
        if (!loginAttemptLimiter.resetAccountIfNotLocked(user)) {
            log.warn("Password confirmation rejected: account locked concurrently for userId={}", user.getId());
            throw new com.fa26se040.icss.exception.RateLimitExceededException(CHANGE_PASSWORD_LOCKED_MESSAGE);
        }
        return true;
    }

    /**
     * V160: tăng users.token_version bằng một câu UPDATE nguyên tử (trong transaction của người gọi) và ghi giá trị mới vào
     * entity để token phát ngay sau đó mang đúng phiên bản. Cột không ghi qua save() (updatable = false) nên không bị ghi đè.
     * Không còn dòng -> IllegalStateException, rollback cả việc đổi mật khẩu.
     */
    private void revokeIssuedTokens(User user) {
        int newVersion = userTokenVersionRepository.increment(user.getId())
                .orElseThrow(() -> new IllegalStateException("Account row missing while revoking tokens"));
        user.setTokenVersion(newVersion);
    }

    /**
     * PR-AU (BR-AU-32, P1–P3): mọi lần thất bại ném cùng một UnauthorizedException(LOGIN_FAILED_MESSAGE).
     * Thứ tự cố định để thời gian và hành vi không lộ trạng thái tài khoản:
     * 1. luôn chạy passwordEncoder.matches đúng một lần (e-mail không có tài khoản / đã xoá -> hash giả);
     * 2. đang khoá tạm -> từ chối (kể cả mật khẩu đúng), không đếm thêm. Tài khoản có thật: giữ một lượt thử bằng UPDATE
     *    nguyên tử (BE-05), hết lượt trong cửa sổ cũng từ chối như đang khoá;
     * 3. sai mật khẩu -> đếm: tài khoản có thật lưu ở bảng users (V114, sống qua restart), e-mail không có tài khoản / đã
     *    xoá đếm theo e-mail đã chuẩn hoá trong RAM; mở đợt khoá mới với tài khoản có thật
     *    -> báo chủ tài khoản (mail) và mọi ADMIN đang hoạt động (in-app), một lần mỗi đợt;
     * 4. mật khẩu đúng -> xoá bộ đếm nếu chưa bị request khác khoá (bị khoá thì từ chối như bước 2);
     * 5. mật khẩu đúng nhưng tài khoản vô hiệu hoá -> từ chối;
     * 6. thành công.
     */
    public AuthResponse authenticateLocalUser(LoginRequest request) {
        String key = LoginAttemptLimiter.normalize(request.getEmail());
        String rawPassword = request.getPassword() != null ? request.getPassword() : "";
        log.info("Authenticating local user with email: {}", LogMasker.maskEmail(key));

        // PR-AUDIT: một truy vấn lấy cả bản đã xoá (để ghi lý do DELETED); tài khoản đã xoá vẫn đi đường hash giả như trước
        User found = key.isEmpty() ? null : firstOrNull(userRepository.findAllByEmailIncludingDeleted(key));
        User user = found != null && found.getDeletedAt() == null ? found : null;
        boolean hasRealHash = user != null && user.getPassword() != null && !user.getPassword().isBlank();
        String hash = hasRealHash ? user.getPassword().trim() : dummyPasswordHash;
        boolean passwordMatches = passwordEncoder.matches(rawPassword, hash) && hasRealHash;

        // BE-05: tài khoản có thật giữ một lượt thử bằng UPDATE nguyên tử trước khi báo kết quả mật khẩu — loạt request song
        // song chỉ có tối đa LOGIN_MAX_FAILED_ATTEMPTS request được báo đúng / sai trong cửa sổ, còn lại từ chối như đang khoá
        java.util.OptionalInt attempt = user != null ? loginAttemptLimiter.reserveAccountAttempt(user) : java.util.OptionalInt.empty();
        boolean locked = user != null ? attempt.isEmpty() : loginAttemptLimiter.isLocked(key);
        if (locked) {
            log.warn("Authentication failed: login temporarily locked for {}", who(user, key));
            auditLoginFailed(key, found, AuthAuditRecorder.METHOD_PASSWORD, AuthAuditRecorder.LOCKED);
            throw loginFailed();
        }

        if (!passwordMatches) {
            boolean newlyLocked = user != null
                    ? loginAttemptLimiter.lockAccountIfThresholdReached(user, attempt.getAsInt())
                    : loginAttemptLimiter.recordFailure(key);
            log.warn("Authentication failed: {} for {}", user == null ? "no account" : "wrong password", who(user, key));
            String reason = found == null ? AuthAuditRecorder.UNKNOWN_ACCOUNT
                    : found.getDeletedAt() != null ? AuthAuditRecorder.DELETED : AuthAuditRecorder.BAD_PASSWORD;
            auditLoginFailed(key, found, AuthAuditRecorder.METHOD_PASSWORD, reason);
            if (newlyLocked) {
                // Ghi cho cả e-mail không có tài khoản (khoá áp dụng như nhau), để thời gian phản hồi không lộ tài khoản
                auditAccountLocked(key, user);
            }
            if (newlyLocked && user != null) {
                notifyAccountLockedAfterCommit(user);
            }
            throw loginFailed();
        }

        // BE-05: đúng mật khẩu -> xoá bộ đếm CHỈ khi tài khoản chưa bị request khác khoá (trước đây xoá vô điều kiện, nên
        // request đúng mật khẩu chạy cùng lúc lần sai cuối vẫn đăng nhập được và xoá luôn dấu khoá vừa đặt)
        if (!loginAttemptLimiter.resetAccountIfNotLocked(user)) {
            log.warn("Authentication failed: login locked concurrently for {}", who(user, key));
            auditLoginFailed(key, found, AuthAuditRecorder.METHOD_PASSWORD, AuthAuditRecorder.LOCKED);
            throw loginFailed();
        }

        if (!isActiveAccount(user)) {
            log.warn("Authentication failed: account is inactive for {}", who(user, key));
            auditLoginFailed(key, found, AuthAuditRecorder.METHOD_PASSWORD, AuthAuditRecorder.DEACTIVATED);
            throw loginFailed();
        }

        if (authAudit != null) {
            authAudit.loginSuccess(key, user, AuthAuditRecorder.METHOD_PASSWORD);
        }
        return buildAuthResponse(user);
    }

    /**
     * PR-AU (BR-AU-32): Google chưa đăng ký, token sai, lỗi xác minh, e-mail chưa được Google xác minh
     * (email_verified khác true), tài khoản vô hiệu hoá / đã xoá hoặc đang khoá tạm
     * -> cùng câu LOGIN_FAILED_MESSAGE; không nối thông điệp lỗi kỹ thuật ra ngoài.
     */
    public AuthResponse authenticateGoogleUser(GoogleLoginRequest request) {
        String email;
        User user;
        try {
            GoogleIdToken.Payload payload = googleTokenVerifier.verify(request.getIdToken());
            if (payload == null) {
                log.warn("Google token verification failed (invalid token)");
                auditLoginFailed(null, null, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.GOOGLE_TOKEN_INVALID);
                throw loginFailed();
            }
            // E-mail chưa xác minh thì không chứng minh được quyền sở hữu: không tra / gắn audit vào tài khoản trùng e-mail
            if (!Boolean.TRUE.equals(payload.getEmailVerified())) {
                log.warn("Google login failed: email_verified is not true for email: {}", LogMasker.maskEmail(payload.getEmail()));
                auditLoginFailed(LoginAttemptLimiter.normalize(payload.getEmail()), null, AuthAuditRecorder.METHOD_GOOGLE,
                        AuthAuditRecorder.GOOGLE_EMAIL_NOT_VERIFIED);
                throw loginFailed();
            }
            email = payload.getEmail();
            log.info("Google token verified successfully for email: {}", LogMasker.maskEmail(email));
            user = email == null ? null : firstOrNull(userRepository.findAllByEmailIncludingDeleted(email));
        } catch (UnauthorizedException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error during Google authentication process", e);
            auditLoginFailed(null, null, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.GOOGLE_TOKEN_INVALID);
            throw loginFailed();
        }

        String key = LoginAttemptLimiter.normalize(email);
        if (user == null) {
            log.warn("Google login failed: no account for email: {}", LogMasker.maskEmail(key));
            auditLoginFailed(key, null, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.GOOGLE_NOT_REGISTERED);
            throw loginFailed();
        }
        if (user.getDeletedAt() != null) {
            log.warn("Google login failed: account is deleted for {}", who(user, key));
            auditLoginFailed(key, user, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.DELETED);
            throw loginFailed();
        }
        if (!isActiveAccount(user)) {
            log.warn("Google login failed: account is inactive for {}", who(user, key));
            auditLoginFailed(key, user, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.DEACTIVATED);
            throw loginFailed();
        }
        if (loginAttemptLimiter.isAccountLocked(user)) {
            log.warn("Google login failed: login temporarily locked for {}", who(user, key));
            auditLoginFailed(key, user, AuthAuditRecorder.METHOD_GOOGLE, AuthAuditRecorder.LOCKED);
            throw loginFailed();
        }

        loginAttemptLimiter.resetAccount(user);
        if (authAudit != null) {
            authAudit.loginSuccess(key, user, AuthAuditRecorder.METHOD_GOOGLE);
        }
        return buildAuthResponse(user);
    }

    /**
     * PR-AUDIT (B3): LOGIN_FAILED ghi trong transaction riêng; lỗi ghi audit chỉ ghi log — phản hồi 401 (câu chung
     * BR-AU-32) không được đổi theo kết quả ghi audit.
     */
    private void auditLoginFailed(String email, User account, String method, String reason) {
        if (authAudit == null) {
            return;
        }
        try {
            authAudit.loginFailed(email, account, method, reason);
        } catch (RuntimeException e) {
            log.error("Could not write LOGIN_FAILED audit ({}): {}", reason, e.getClass().getSimpleName());
        }
    }

    private void auditAccountLocked(String email, User account) {
        if (authAudit == null) {
            return;
        }
        try {
            authAudit.accountLocked(email, account, systemConfigService.getInt(ConfigKey.LOGIN_LOCK_MINUTES));
        } catch (RuntimeException e) {
            log.error("Could not write ACCOUNT_LOCKED audit: {}", e.getClass().getSimpleName());
        }
    }

    private static User firstOrNull(List<User> users) {
        return users == null || users.isEmpty() ? null : users.get(0);
    }

    private static UnauthorizedException loginFailed() {
        return new UnauthorizedException(LOGIN_FAILED_MESSAGE);
    }

    /** PR-AU2 (R2): đối tượng ghi log — userId nếu đã có tài khoản, ngược lại e-mail đã che. */
    private static String who(User user, String email) {
        return user != null && user.getId() != null ? "userId=" + user.getId() : "email=" + LogMasker.maskEmail(email);
    }

    private static boolean isActiveAccount(User user) {
        return user != null && user.getDeletedAt() == null && Boolean.TRUE.equals(user.getIsActive());
    }

    private AuthResponse buildAuthResponse(User user) {
        String jwt = jwtTokenProvider.generateToken(user);

        UserInfo userInfo = UserInfo.builder()
                .id(user.getId())
                .fullName(user.getFullName())
                .email(user.getEmail())
                .role(user.getRole().name())
                .userCode(user.getUserCode())
                .accessLevel(user.getAccessLevel())
                .build();

        return AuthResponse.builder()
                .accessToken(jwt)
                .tokenType("Bearer")
                .expiresIn(jwtExpirationMs / 1000)
                .user(userInfo)
                .build();
    }

    /**
     * PR-AU (P3) + PR-AU2 (R1): tài khoản có thật vừa bị khoá tạm -> mail cảnh báo cho chủ tài khoản và thông báo in-app
     * ACCOUNT_LOCKED cho mọi ADMIN đang hoạt động. TOÀN BỘ việc này chạy trên pool nền AsyncConfig.MAIL_EXECUTOR, kể cả khi
     * không có transaction: luồng request chỉ xếp task rồi trả 401 ngay. Đang trong transaction thì xếp task sau commit.
     * Lỗi trong task (hoặc pool từ chối nhận task) chỉ ghi log, không làm đổi phản hồi đăng nhập.
     */
    private void notifyAccountLockedAfterCommit(User user) {
        int attempts = systemConfigService.getInt(ConfigKey.LOGIN_MAX_FAILED_ATTEMPTS);
        int lockMinutes = systemConfigService.getInt(ConfigKey.LOGIN_LOCK_MINUTES);
        Runnable task = () -> {
            try {
                notificationService.sendAccountLockedEmail(user.getEmail(), user.getFullName(), attempts, lockMinutes);
            } catch (Exception e) {
                log.warn("Could not queue account locked email for userId={}: {}", user.getId(), e.getClass().getSimpleName());
            }
            try {
                List<User> admins = userRepository.findActiveUsersByRole(Role.ADMIN);
                String message = "Tài khoản " + user.getUserCode() + " (" + user.getEmail() + ") bị khoá đăng nhập "
                        + lockMinutes + " phút sau " + attempts + " lần nhập sai mật khẩu.";
                inAppNotificationService.createForUsers(admins, NotificationType.ACCOUNT_LOCKED,
                        "Tài khoản bị khoá đăng nhập tạm thời", message, user.getId(), REF_TYPE_USER);
            } catch (Exception e) {
                log.warn("Could not create ACCOUNT_LOCKED notification for userId={}: {}", user.getId(), e.getClass().getSimpleName());
            }
        };
        Runnable submit = () -> {
            try {
                lockNotificationExecutor.execute(task);
            } catch (Exception e) {
                log.warn("Could not schedule account locked notifications for userId={}: {}", user.getId(), e.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit.run();
                }
            });
        } else {
            submit.run();
        }
    }

    public UserInfo fetchCurrentUser(String email) {
        log.info("Fetching current user info for email: {}", LogMasker.maskEmail(email));
        User user = userRepository.findByEmailAndIsActiveTrue(email)
                .orElseThrow(() -> new UnauthorizedException("User session is invalid or account is deactivated"));
                
        return UserInfo.builder()
                .id(user.getId())
                .fullName(user.getFullName())
                .email(user.getEmail())
                .role(user.getRole().name())
                .userCode(user.getUserCode())
                .accessLevel(user.getAccessLevel())
                .createdAt(user.getCreatedAt())
                .build();
    }
}

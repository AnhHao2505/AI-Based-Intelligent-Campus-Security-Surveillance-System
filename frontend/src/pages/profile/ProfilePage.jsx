import { useEffect, useRef, useState } from "react";
import { KeyRound, Lock } from "lucide-react";
import { toast } from "sonner";
import { useAuth } from "../../context/AuthContext";
import { changePassword, getCurrentUser, getPasswordPolicy } from "../../services/authService";
import { ROLE_LABELS } from "../../constants/roles";
import { passwordPolicyError, passwordPolicyHint } from "../../utils/passwordPolicy";
import { formatProfileCreatedDate } from "../../utils/profileHelpers";
import { Button, Card, Input } from "../../components/ui";
import PageHeader from "../../components/ui/PageHeader";
import "../../styles/ProfilePage.css";

const EMPTY_FORM = { currentPassword: "", newPassword: "", confirmPassword: "" };

/** Chữ cái đầu của họ tên (viết hoa); chưa có tên thì "?". */
const firstInitial = (fullName) => {
	const first = Array.from((fullName || "").trim())[0];
	return first ? first.toLocaleUpperCase("vi") : "?";
};

/**
 * Hồ sơ cá nhân của người đang đăng nhập (mọi role): họ tên, e-mail, vai trò, ngày thêm vào, avatar chữ cái đầu
 * (chỉ đọc) và đổi mật khẩu (thẻ thu gọn: bấm nút mới mở form). Chính sách mật khẩu lấy từ backend, không viết cứng.
 */
export default function ProfilePage() {
	const { user: storedUser, updateAccessToken } = useAuth();
	const [profile, setProfile] = useState(storedUser);
	const [policy, setPolicy] = useState(null);
	const [form, setForm] = useState(EMPTY_FORM);
	const [errors, setErrors] = useState({});
	const [formError, setFormError] = useState("");
	const [submitting, setSubmitting] = useState(false);
	const [showPasswordForm, setShowPasswordForm] = useState(false);
	const currentPasswordRef = useRef(null);
	const toggleButtonRef = useRef(null);
	const restoreToggleFocusRef = useRef(false);

	// Mở form: đưa focus vào ô đầu tiên. Thu gọn (Huỷ / đổi thành công): trả focus về nút mở
	useEffect(() => {
		if (showPasswordForm) {
			currentPasswordRef.current?.focus();
		} else if (restoreToggleFocusRef.current) {
			restoreToggleFocusRef.current = false;
			toggleButtonRef.current?.focus();
		}
	}, [showPasswordForm]);

	useEffect(() => {
		let cancelled = false;
		getCurrentUser()
			.then((me) => {
				if (!cancelled && me) setProfile(me);
			})
			.catch(() => {
				// Giữ thông tin đã lưu lúc đăng nhập; 401 do apiClient xử lý
			});
		getPasswordPolicy()
			.then((p) => {
				if (!cancelled && Number.isInteger(p?.minLength)) setPolicy(p);
			})
			.catch(() => {
				if (!cancelled) setPolicy(null);
			});
		return () => {
			cancelled = true;
		};
	}, []);

	const updateField = (field) => (e) => {
		const value = e.target.value;
		setForm((prev) => ({ ...prev, [field]: value }));
		setErrors((prev) => ({ ...prev, [field]: undefined }));
		setFormError("");
	};

	const validate = () => {
		const next = {};
		if (!form.currentPassword) next.currentPassword = "Vui lòng nhập mật khẩu hiện tại";
		if (!form.newPassword) {
			next.newPassword = "Vui lòng nhập mật khẩu mới";
		} else {
			const policyError = passwordPolicyError(form.newPassword, policy);
			if (policyError) next.newPassword = policyError;
			else if (form.newPassword === form.currentPassword)
				next.newPassword = "Mật khẩu mới phải khác mật khẩu hiện tại.";
		}
		if (!form.confirmPassword) next.confirmPassword = "Vui lòng nhập lại mật khẩu mới";
		else if (form.confirmPassword !== form.newPassword) next.confirmPassword = "Mật khẩu nhập lại không khớp.";
		return next;
	};

	/** Thu gọn thẻ đổi mật khẩu và xoá nội dung đã nhập cùng mọi thông báo lỗi. */
	const collapsePasswordForm = () => {
		restoreToggleFocusRef.current = true;
		setShowPasswordForm(false);
		setForm(EMPTY_FORM);
		setErrors({});
		setFormError("");
	};

	const handleSubmit = async (e) => {
		e.preventDefault();
		const clientErrors = validate();
		setErrors(clientErrors);
		setFormError("");
		if (Object.keys(clientErrors).length > 0) return;

		setSubmitting(true);
		try {
			const result = await changePassword(form.currentPassword, form.newPassword);
			// Token cũ đã bị thu hồi: lưu ngay token mới để tab này không bị đăng xuất
			updateAccessToken(result?.accessToken);
			collapsePasswordForm();
			toast.success("Đổi mật khẩu thành công");
		} catch (err) {
			const body = err?.data;
			if (body?.errorCode === "VALIDATION_ERROR" && body?.data && typeof body.data === "object") {
				setErrors({ currentPassword: body.data.currentPassword, newPassword: body.data.newPassword });
			} else if (body?.errorCode === "NO_LOCAL_PASSWORD") {
				// Tài khoản chỉ đăng nhập Google, chưa có mật khẩu: không phải nhập sai mật khẩu hiện tại
				setErrors({});
				setFormError(body.message || err.message);
			} else {
				setFormError(err?.message || "Đổi mật khẩu thất bại");
			}
		} finally {
			setSubmitting(false);
		}
	};

	const roleLabel = ROLE_LABELS[profile?.role] || "Người dùng";

	return (
		<div className="prf-container">
			<PageHeader title="Hồ sơ cá nhân" description="Thông tin tài khoản và đổi mật khẩu đăng nhập." />

			<div className="prf-grid">
				<Card className="prf-card">
					<div className="prf-identity">
						<div className="prf-avatar" aria-hidden="true">
							{firstInitial(profile?.fullName)}
						</div>
						<div className="prf-identity__text">
							<h2 className="prf-identity__name">{profile?.fullName || "—"}</h2>
							<span className="prf-identity__role">{roleLabel}</span>
						</div>
					</div>
					<dl className="prf-info">
						<div className="prf-info__row">
							<dt>Họ tên</dt>
							<dd>{profile?.fullName || "—"}</dd>
						</div>
						<div className="prf-info__row">
							<dt>E-mail</dt>
							<dd>{profile?.email || "—"}</dd>
						</div>
						<div className="prf-info__row">
							<dt>Vai trò</dt>
							<dd>{roleLabel}</dd>
						</div>
						<div className="prf-info__row">
							<dt>Ngày thêm vào</dt>
							<dd>{formatProfileCreatedDate(profile?.createdAt)}</dd>
						</div>
					</dl>
				</Card>

				<Card className="prf-card">
					<h2 className="prf-section-title">
						<KeyRound size={16} />
						<span>Đổi mật khẩu</span>
					</h2>
					<p className="prf-section-desc">Đổi mật khẩu dùng để đăng nhập vào hệ thống.</p>
					{!showPasswordForm && (
						<Button
							ref={toggleButtonRef}
							icon={KeyRound}
							aria-expanded={false}
							aria-controls="prf-password-form"
							onClick={() => setShowPasswordForm(true)}
						>
							Đổi mật khẩu
						</Button>
					)}
					{/* Giữ nguyên thụt lề của form bên dưới để diff không bị nhiễu */}
					{showPasswordForm && (
					<form id="prf-password-form" className="prf-form" onSubmit={handleSubmit} noValidate>
						{formError && (
							<div className="prf-form__error" role="alert">
								{formError}
							</div>
						)}
						<Input
							label="Mật khẩu hiện tại"
							type="password"
							name="currentPassword"
							ref={currentPasswordRef}
							autoComplete="current-password"
							icon={Lock}
							value={form.currentPassword}
							onChange={updateField("currentPassword")}
							error={errors.currentPassword}
							required
						/>
						<Input
							label="Mật khẩu mới"
							type="password"
							name="newPassword"
							autoComplete="new-password"
							icon={Lock}
							hint={policy ? passwordPolicyHint(policy) : undefined}
							value={form.newPassword}
							onChange={updateField("newPassword")}
							error={errors.newPassword}
							required
						/>
						<Input
							label="Nhập lại mật khẩu mới"
							type="password"
							name="confirmPassword"
							autoComplete="new-password"
							icon={Lock}
							value={form.confirmPassword}
							onChange={updateField("confirmPassword")}
							error={errors.confirmPassword}
							required
						/>
						<div className="prf-form__actions">
							<Button variant="secondary" onClick={collapsePasswordForm} disabled={submitting}>
								Huỷ
							</Button>
							<Button type="submit" loading={submitting}>
								Đổi mật khẩu
							</Button>
						</div>
					</form>
					)}
				</Card>
			</div>
		</div>
	);
}

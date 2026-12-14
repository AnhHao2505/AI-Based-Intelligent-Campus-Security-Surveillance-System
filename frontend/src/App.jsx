import { useState, useEffect } from "react";
import {
	Routes,
	Route,
	Navigate,
	useLocation,
	useParams,
	useSearchParams,
} from "react-router-dom";
import { GoogleOAuthProvider } from "@react-oauth/google";
import { ThemeProvider } from "./context/ThemeContext";
import { AuthProvider, useAuth } from "./context/AuthContext";
import { ROLES } from "./constants/roles";
import ProtectedRoute from "./components/ProtectedRoute";
import AppLayout from "./components/layout/AppLayout";
import LoginPage from "./pages/LoginPage";
import DashboardPage from "./pages/DashboardPage";
import UnauthorizedPage from "./pages/UnauthorizedPage";
import AreaListPage from "./pages/areas/AreaListPage";
import GuardSurveillancePage from "./pages/guard/GuardSurveillancePage";
import SuspicionHistoryPage from "./pages/suspicions/SuspicionHistoryPage";
import AccessRequestPage from "./pages/accessRequest/AccessRequestPage";
import ApprovalPage from "./pages/approvals/ApprovalPage";
import GuestVisitPage from "./pages/guestVisit/GuestVisitPage";
import AccessHistoryPage from "./pages/accessHistory/AccessHistoryPage";
import AccessAndIncidentHistoryPage from "./pages/accessHistory/AccessAndIncidentHistoryPage";
import EventManagementPage from "./pages/events/EventManagementPage";
import NotificationsPage from "./pages/notifications/NotificationsPage";
import ManageAccountPage from "./pages/accounts/ManageAccountPage";
import AiModelManagementPage from "./pages/system/AiModelManagementPage";
import SystemConfigPage from "./pages/system/SystemConfigPage";
import ReasonCatalogPage from "./pages/system/ReasonCatalogPage";
import GuardTeamManagementPage from "./pages/guardTeams/GuardTeamManagementPage";
import IncidentPolicyPage from "./pages/system/IncidentPolicyPage";
import UserAccessLevelPage from "./pages/accessControl/UserAccessLevelPage";
import AuditLogPage from "./pages/accessControl/AuditLogPage";
import AccessLevelsRedirect from "./pages/accessControl/AccessLevelsRedirect";
import RecordingPage from "./pages/cameras/RecordingPage";
import SecurityReportPage from "./pages/reports/SecurityReportPage";
import ProfilePage from "./pages/profile/ProfilePage";
import DemoModeBanner from "./components/common/DemoModeBanner";

const GOOGLE_CLIENT_ID = import.meta.env.VITE_GOOGLE_CLIENT_ID || "";

const ROUTE_TITLES = {
	"/": "FPTU SecureVision",
	"/dashboard": "Tổng quan",
	"/recordings": "Kho Lưu Trữ Ghi Hình",
	"/admin/areas": "Quản lý khuôn viên",
	"/admin/areas/map": "Quản lý khuôn viên",
	"/admin/events": "Quản lý sự kiện",
	"/cameras": "Quản lý khuôn viên & Camera",
	"/admin/cameras": "Quản lý khuôn viên & Camera",
	"/admin/accounts": "Quản lý tài khoản",
	"/admin/guard-teams": "Quản lý Đội bảo vệ",
	"/admin/guard-schedules": "Quản lý Đội bảo vệ",
	"/guard": "Trung tâm Giám sát",
	"/suspicions": "Lịch sử nghi ngờ",
	"/access-requests": "Yêu cầu truy cập",
	"/access-history": "Lịch sử vào khu vực của tôi",
	"/admin/access-history": "Lịch sử vào khu vực và sự cố",
	"/incidents": "Lịch sử vào khu vực và sự cố",
	"/notifications": "Thông báo",
	"/profile": "Hồ sơ cá nhân",
	"/admin/access-requests": "Phê duyệt yêu cầu",
	"/guest-visits": "Khách của tôi",
	"/fm/access-levels": "Cấp truy cập người dùng",
	"/admin/access-levels": "Cấp truy cập người dùng",
	"/admin/audit-logs": "Nhật ký Kiểm toán",
	"/admin/ai-models": "Quản lý model AI",
	"/admin/system-configurations": "Cấu hình Hệ thống",
	"/admin/reason-catalogs": "Danh mục lý do",
	"/login": "Đăng nhập",
	"/admin/incident-policies": "Chính sách sự cố",
	"/admin/reports": "Báo cáo an ninh",
	"/unauthorized": "Không có quyền truy cập",
};

function getPageTitle(pathname) {
	if (ROUTE_TITLES[pathname]) {
		return ROUTE_TITLES[pathname];
	}
	if (pathname.startsWith("/cameras/") || pathname.startsWith("/admin/cameras/")) {
		return "Quản lý khuôn viên & Camera";
	}
	return null;
}

function CameraWorkspaceRedirect() {
	const { id } = useParams();
	const [searchParams] = useSearchParams();
	const nextParams = new URLSearchParams();
	nextParams.set("tab", "cameras");
	if (id) {
		nextParams.set("cameraId", id);
		const camTab = searchParams.get("tab");
		if (camTab) {
			nextParams.set("cameraTab", camTab);
		}
	}
	return (
		<Navigate
			to={`/admin/areas?${nextParams.toString()}`}
			replace
		/>
	);
}

function RootRoute() {
	const { user } = useAuth();
	if (user?.role === ROLES.NORMAL_USER) {
		return (
			<Navigate
				to="/access-requests"
				replace
			/>
		);
	}
	return (
		<Navigate
			to="/dashboard"
			replace
		/>
	);
}

function DashboardRoute() {
	const { user } = useAuth();
	if (user?.role === ROLES.NORMAL_USER) {
		return (
			<Navigate
				to="/access-requests"
				replace
			/>
		);
	}
	return <DashboardPage />;
}

// Màn "Duyệt lượt khách" đã gộp thành tab của "Phê duyệt yêu cầu": link cũ chuyển sang tab Lượt khách, giữ ?visitId
function GuestVisitReviewRedirect() {
	const location = useLocation();
	const next = new URLSearchParams({ tab: "guests" });
	const visitId = new URLSearchParams(location.search).get("visitId");
	if (visitId) {
		next.set("visitId", visitId);
	}
	return (
		<Navigate
			to={`/admin/access-requests?${next}`}
			replace
		/>
	);
}

function App() {
	const location = useLocation();

	useEffect(() => {
		const title = getPageTitle(location.pathname);
		if (title) {
			document.title = `${title} — AI Campus Security`;
		} else {
			document.title = "AI Campus Security";
		}
	}, [location.pathname]);

	const [resetToken, setResetToken] = useState(() => {
		const urlParams = new URLSearchParams(window.location.search);
		const token = urlParams.get("token");
		if (token) {
			window.history.replaceState({}, document.title, window.location.pathname);
		}
		return token;
	});

	return (
		<GoogleOAuthProvider clientId={GOOGLE_CLIENT_ID}>
			<ThemeProvider>
				<AuthProvider>
					<DemoModeBanner />
					<Routes>
						{/* Public Routes */}
						<Route
							path="/login"
							element={
								<LoginPage
									initialResetToken={resetToken}
									onResetComplete={() => setResetToken(null)}
								/>
							}
						/>
						<Route
							path="/unauthorized"
							element={<UnauthorizedPage />}
						/>

						{/* Authenticated Management Routes using shared AppLayout */}
						<Route
							element={
								<ProtectedRoute>
									<AppLayout />
								</ProtectedRoute>
							}
						>
							<Route
								path="/"
								element={
									resetToken ? (
										<Navigate to="/login" replace />
									) : (
										<RootRoute />
									)
								}
							/>
							<Route
								path="/dashboard"
								element={<DashboardRoute />}
							/>

							<Route
								path="/admin/map"
								element={
									<Navigate
										to="/admin/areas?view=map"
										replace
									/>
								}
							/>

							<Route
								path="/admin/areas"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<AreaListPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/areas/map"
								element={
									<Navigate
										to="/admin/areas?view=map"
										replace
									/>
								}
							/>

							<Route
								path="/cameras"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<CameraWorkspaceRedirect />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/cameras/:id"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<CameraWorkspaceRedirect />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/cameras"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<CameraWorkspaceRedirect />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/cameras/:id"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<CameraWorkspaceRedirect />
									</ProtectedRoute>
								}
							/>

							{/* Video Recordings - Admin and Guard */}
							<Route
								path="/recordings"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN, ROLES.GUARD]}>
										<RecordingPage />
									</ProtectedRoute>
								}
							/>
							<Route
								path="/recording"
								element={<Navigate to="/recordings" replace />}
							/>
							<Route
								path="/admin/recordings"
								element={<Navigate to="/recordings" replace />}
							/>

							{/* Account management - Admin only */}
							<Route
								path="/admin/accounts"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN]}>
										<ManageAccountPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/guard-teams"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER]}>
										<GuardTeamManagementPage />
									</ProtectedRoute>
								}
							/>
							<Route
								path="/admin/guard-schedules"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER]}>
										<GuardTeamManagementPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/guard"
								element={
									<ProtectedRoute allowedRoles={[ROLES.GUARD]}>
										<GuardSurveillancePage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/suspicions"
								element={
									<ProtectedRoute allowedRoles={[ROLES.GUARD]}>
										<SuspicionHistoryPage />
									</ProtectedRoute>
								}
							/>

							{/* Access Request Flow */}
							<Route
								path="/access-requests"
								element={
									<ProtectedRoute allowedRoles={[ROLES.NORMAL_USER]}>
										<AccessRequestPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/guest-visits"
								element={
									<ProtectedRoute
										allowedRoles={[
											// B-04: ADMIN không làm host khách (BE GuestVisitController create/my/cancel)
											ROLES.NORMAL_USER,
											ROLES.FACILITY_MANAGER
										]}
									>
										<GuestVisitPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/access-history"
								element={
									<ProtectedRoute allowedRoles={[ROLES.NORMAL_USER]}>
										<AccessHistoryPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/access-history"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER, ROLES.ADMIN]}>
										<AccessAndIncidentHistoryPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/incidents"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}>
										<Navigate to="/admin/access-history?tab=incidents" replace />
									</ProtectedRoute>
								}
							/>

							{/* Quản lý sự kiện: chỉ FACILITY_MANAGER */}
							<Route
								path="/admin/events"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER]}>
										<EventManagementPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/notifications"
								element={
									<ProtectedRoute
										allowedRoles={[
											ROLES.NORMAL_USER,
											ROLES.FACILITY_MANAGER,
											ROLES.GUARD,
											ROLES.ADMIN,
										]}
									>
										<NotificationsPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/profile"
								element={
									<ProtectedRoute
										allowedRoles={[
											ROLES.NORMAL_USER,
											ROLES.FACILITY_MANAGER,
											ROLES.GUARD,
											ROLES.ADMIN,
										]}
									>
										<ProfilePage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/access-requests"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER]}>
										<ApprovalPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/guest-visits"
								element={
									<ProtectedRoute allowedRoles={[ROLES.FACILITY_MANAGER]}>
										<GuestVisitReviewRedirect />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/fm/access-levels"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.FACILITY_MANAGER]}
									>
										<UserAccessLevelPage />
									</ProtectedRoute>
								}
							/>

							<Route
								path="/admin/access-levels"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<AccessLevelsRedirect />
									</ProtectedRoute>
								}
							/>

							{/* V83 (D2): cấp cố định theo loại, bỏ trang sửa preset; link cũ về danh sách khu vực */}
							<Route
								path="/admin/level-presets"
								element={<Navigate to="/admin/areas" replace />}
							/>

							<Route
								path="/admin/audit-logs"
								element={
									<ProtectedRoute
										allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}
									>
										<AuditLogPage />
									</ProtectedRoute>
								}
							/>


							<Route
								path="/admin/ai-models"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER]}>
										<AiModelManagementPage />
									</ProtectedRoute>
								}
							/>
							<Route
								path="/admin/system-configurations"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN]}>
										<SystemConfigPage />
									</ProtectedRoute>
								}
							/>
							{/* Danh mục lý do cho thao tác lịch sự kiện (chỉ ADMIN) */}
							<Route
								path="/admin/reason-catalogs"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN]}>
										<ReasonCatalogPage />
									</ProtectedRoute>
								}
							/>
							<Route
								path="/admin/incident-policies"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN]}>
										<IncidentPolicyPage />
									</ProtectedRoute>
								}
							/>
							<Route
								path="/admin/reports"
								element={
									<ProtectedRoute allowedRoles={[ROLES.ADMIN, ROLES.FACILITY_MANAGER, ROLES.GUARD]}>
										<SecurityReportPage />
									</ProtectedRoute>
								}
							/>
						</Route>

						{/* Fallback */}
						<Route
							path="*"
							element={<RootRoute />}
						/>
					</Routes>
				</AuthProvider>
			</ThemeProvider>
		</GoogleOAuthProvider>
	);
}

export default App;

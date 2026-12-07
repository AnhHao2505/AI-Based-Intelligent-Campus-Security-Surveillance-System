import { AlertTriangle, Loader2 } from "lucide-react";
import { useAuthorizedImage } from "../../hooks/useAuthorizedImage";
import { formatEvidenceImageUrl } from "../../utils/evidenceHelpers";

/**
 * Hiển thị ảnh bằng chứng an ninh qua endpoint /api/media/ có xác thực JWT.
 */
export default function EvidenceImage({
	src,
	alt = "Ảnh bằng chứng vi phạm",
	className = "",
	errorText = "Không tải được ảnh bằng chứng sự cố",
	loadingText = "Đang tải ảnh bằng chứng...",
}) {
	const formatted = formatEvidenceImageUrl(src);
	const { url, loading, error } = useAuthorizedImage(formatted);

	if (error) {
		return (
			<div className="soc-evidence-error">
				<AlertTriangle size={24} />
				<span>{errorText}</span>
			</div>
		);
	}
	if (loading || !url) {
		return (
			<div className="soc-evidence-loading">
				<Loader2 size={24} className="animate-spin" />
				<span>{loadingText}</span>
			</div>
		);
	}
	return <img src={url} alt={alt} className={className} />;
}

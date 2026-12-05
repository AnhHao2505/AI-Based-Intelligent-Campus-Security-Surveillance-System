import { useId } from "react";
import { CircleHelp } from "lucide-react";
import "./InfoHint.css";

/**
 * Dấu "?" nhỏ giải thích một số liệu / khung. Hiện tooltip khi rê chuột HOẶC focus bàn phím (Tab).
 * Chỉ dùng CSS (:hover / :focus-within) nên không giữ state; Escape không cần vì rời focus là ẩn.
 *
 * @param {Object} props
 * @param {string} props.text - Câu giải thích (tiếng Việt, 1-2 câu)
 * @param {string} [props.label="Giải thích số liệu"] - aria-label của nút "?"
 * @param {string} [props.className=""]
 */
export default function InfoHint({ text, label = "Giải thích số liệu", className = "" }) {
	const tooltipId = useId();
	if (!text) return null;
	return (
		<span className={`info-hint ${className}`.trim()}>
			<button type="button" className="info-hint__btn" aria-label={label} aria-describedby={tooltipId}>
				<CircleHelp size={14} aria-hidden="true" />
			</button>
			<span role="tooltip" id={tooltipId} className="info-hint__tip">
				{text}
			</span>
		</span>
	);
}

import React, { useEffect, useRef, useState } from "react";
import { Lock, Search } from "lucide-react";
import { Badge, Button, Input } from "../ui";
import {
	classActionLabel, classActionOptions, confidenceNumber, formatClassConfidence, isClassChanged,
} from "../../utils/aiModelHelpers";
import { classPickerView, sensitivityRangeLabels } from "../../utils/aiModelUiHelpers";

export function ClassSensitivity({ row, spec, onChange, error, inline = false }) {
	if (!spec) return <p className="aip-field__error">Thiếu thông số độ nhạy động vật.</p>;
	const { min, max, value } = spec;
	const hints = sensitivityRangeLabels(row.isAnimal ? "animal_detection_confidence" : "detection_confidence");
	const label = `Độ nhạy lớp ${row.label}`;
	const change = (event) => onChange(row.className, event.target.value);
	const numeric = confidenceNumber(row.minConf);
	return (
		<div className={inline ? "aimp-class-slider" : "aimp-slider-box"}>
			<div className="aimp-slider-box__top">
				<div>
					<strong className="aimp-slider-box__label">{inline ? "Độ nhạy" : row.label}</strong>
					<div className="aim-muted">Mặc định {formatClassConfidence(value)} · khoảng {min} – {max}</div>
				</div>
				<input type="number" aria-label={label} className="aimp-slider-box__number"
					min={min} max={max} step="any" value={row.minConf ?? ""} onChange={change} aria-invalid={Boolean(error)} />
			</div>
			<input type="range" aria-label={`Thanh kéo ${label}`} className="aimp-range"
				min={min} max={max} step="0.01" value={Math.min(max, Math.max(min, numeric ?? value))} onChange={change} />
			<div className="aimp-slider-box__scale"><span>{hints.left}</span><span>{hints.right}</span></div>
			{error && <p className="aip-field__error">{error}</p>}
		</div>
	);
}

export default function AiClassPicker({ rows, spec, classErrors = {}, modal = false, onChangeAction, onChangeMinConf }) {
	const [query, setQuery] = useState("");
	const [filter, setFilter] = useState("all");
	const scroll = useRef(null);
	const { person, others, detected, animals, visible } = classPickerView(rows, query, filter);
	const filters = [
		["all", "Tất cả", others.length],
		["detected", "Đang phát hiện", detected.length],
		["animals", "Động vật", animals.length],
	];
	const firstError = rows.find((row) => Object.hasOwn(classErrors, row.className))?.className;
	useEffect(() => {
		if (firstError) {
			setFilter("all");
			setQuery("");
		}
	}, [firstError]);
	useEffect(() => {
		const list = scroll.current;
		if (!list) return;
		if (!query && filter === "all" && firstError) {
			list.querySelector('[data-error="true"]')?.scrollIntoView({ block: "nearest" });
		}
	}, [query, filter, firstError]);

	return (
		<div className="aimp-picker" data-testid="aimp-class-policies">
			<div className="aimp-picker__summary">
				Đang phát hiện: {person && "Người + "}<strong>{detected.length} / {others.length}</strong> lớp khác
			</div>
			<Input type="search" icon={Search} aria-label="Tìm lớp theo tên" placeholder="Tìm lớp theo tên"
				value={query} onChange={(event) => {
					setQuery(event.target.value);
					scroll.current.scrollTop = 0;
				}} />
			<div className="aimp-picker__filters" role="group" aria-label="Lọc lớp">
				{filters.map(([id, title, count]) => (
					<button key={id} type="button" aria-pressed={filter === id} onClick={() => {
						setFilter(id);
						scroll.current.scrollTop = 0;
					}}>
						{title} ({count})
					</button>
				))}
			</div>
			{modal && (
				<div className="aimp-picker__quick">
					<Button size="sm" variant="outline" disabled={!animals.length}
						onClick={() => onChangeAction(animals.map((row) => row.className), "ALERT")}>
						Phát hiện tất cả động vật
					</Button>
					<Button size="sm" variant="ghost" disabled={!others.length}
						onClick={() => onChangeAction(others.map((row) => row.className), "IGNORE")}>
						Bỏ qua tất cả lớp
					</Button>
				</div>
			)}
			<div className="aimp-picker__table">
				<div className="aimp-picker__grid aimp-picker__head">
					<span>Lớp</span><span>{modal ? "Hiện tại" : "Độ nhạy"}</span><span>Hành động</span>
				</div>
				{person && (
					<div className="aimp-picker__person" data-class="person" data-testid="aim-person-locked">
						<strong>Người (person)</strong>
						<span><Lock size={14} aria-hidden="true" /> Xét quyền ra vào (cố định)</span>
						{classErrors.person && <p className="aip-field__error">{classErrors.person}</p>}
					</div>
				)}
				<div ref={scroll} className="aimp-picker__scroll" role="region" aria-label="Danh sách lớp" tabIndex={0}>
					{visible.map((row) => {
						const name = row.className;
						const error = Object.hasOwn(classErrors, name) ? classErrors[name] : null;
						const active = row.action === "ALERT";
						return (
							<div key={name} className="aimp-picker__row" data-class={name} data-error={Boolean(error)}>
								<div className="aimp-picker__grid">
									<div className="aimp-picker__name">
										<strong>{row.label}</strong>
										{isClassChanged(row) && <Badge variant="warning">{modal ? "Đã đổi" : "Chưa lưu"}</Badge>}
									</div>
									<span className="aimp-picker__current">
										{modal ? (row.isNew ? "Lớp mới" : classActionLabel(row.previousAction))
											: active ? formatClassConfidence(row.minConf) : "—"}
										{modal && row.previousAction === "ALERT" && <small>{formatClassConfidence(row.previousMinConf)}</small>}
									</span>
									<div className="aimp-picker__actions" role="group" aria-label={`Hành động lớp ${name}`}>
										{classActionOptions(row).map((option) => (
											<button key={option.value} type="button" disabled={option.disabled}
												aria-pressed={row.action === option.value}
												onClick={() => onChangeAction(name, option.value)}>
												{option.label}
											</button>
										))}
									</div>
								</div>
								{modal && active && <ClassSensitivity inline row={row} spec={spec} onChange={onChangeMinConf} />}
								{error && <p role="alert" className="aip-field__error">{error}</p>}
							</div>
						);
					})}
					{!visible.length && <p className="aim-muted" role="status">
						{query.trim() ? `Không có lớp nào khớp “${query.trim()}”` : "Không có lớp nào khớp bộ lọc."}
					</p>}
				</div>
			</div>
		</div>
	);
}

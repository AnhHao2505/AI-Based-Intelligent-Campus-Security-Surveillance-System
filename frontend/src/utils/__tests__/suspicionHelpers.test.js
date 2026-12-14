import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { applyPendingUpdate, SUSPICION_TRIGGER_LABELS } from "../suspicionHelpers.js";

describe("SUSPICION_TRIGGER_LABELS", () => {
	it("hỗ trợ đủ 3 nhãn Co-Moving Wake mới và giữ nhãn lịch sử", () => {
		assert.equal(SUSPICION_TRIGGER_LABELS.TRAILING, "Đi bám sát sau người có quyền");
		assert.equal(SUSPICION_TRIGGER_LABELS.SWALLOWED, "Nấp kín sau lưng người có quyền");
		assert.equal(SUSPICION_TRIGGER_LABELS.PEEL_OFF, "Tách ra từ sau người có quyền");
		assert.equal(SUSPICION_TRIGGER_LABELS.OCCLUSION, "Đứng khuất sau người có quyền");
		assert.equal(SUSPICION_TRIGGER_LABELS.SUDDEN_APPEARANCE, "Xuất hiện đột ngột giữa vùng giám sát");
	});
});

describe("applyPendingUpdate", () => {
	it("gỡ ngay thẻ khỏi danh sách PENDING khi nhận DELETED do AI thu hồi", () => {
		const initial = [
			{ id: "s1", status: "PENDING", detectedAt: "2026-12-14T10:00:00Z" },
			{ id: "s2", status: "PENDING", detectedAt: "2026-12-14T10:01:00Z" },
		];
		const afterDelete = applyPendingUpdate(initial, {
			id: "s1",
			status: "DELETED",
			deleted: true,
		});
		assert.deepEqual(
			afterDelete.map((x) => x.id),
			["s2"],
		);
	});

	it("cập nhật lại thẻ PENDING đang gộp nếu vẫn còn nghi phạm chưa giải toả", () => {
		const initial = [
			{ id: "s1", status: "PENDING", trigger: "SWALLOWED", detectedAt: "2026-12-14T10:00:00Z" },
		];
		const updated = applyPendingUpdate(initial, {
			id: "s1",
			status: "PENDING",
			trigger: "PEEL_OFF",
			detectedAt: "2026-12-14T10:00:00Z",
		});
		assert.equal(updated.length, 1);
		assert.equal(updated[0].trigger, "PEEL_OFF");
	});
});

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";

// AiProfileSection tải dữ liệu khi mount (useEffect) nên render tĩnh chỉ ra màn "đang tải"; frontend chưa có jsdom.
// Phần truyền props xuống hộp thoại được kiểm ở aiProfileRender.test.js (AiProfileReasonDialogs). File này kiểm tĩnh
// phần còn lại: Section có nối đủ props và payload của cả ba luồng không còn mật khẩu hay không.
const DIR = path.dirname(fileURLToPath(import.meta.url));
const source = readFileSync(path.join(DIR, "..", "AiProfileSection.jsx"), "utf8");

/** Khối JSX `<AiProfileReasonDialogs ... />` (một thẻ tự đóng). */
function dialogsElement() {
	const start = source.indexOf("<AiProfileReasonDialogs");
	assert.ok(start >= 0, "AiProfileSection không còn render AiProfileReasonDialogs");
	return source.slice(start, source.indexOf("/>", start) + 2);
}

describe("AiProfileSection: nối hộp thoại xác nhận bằng lý do (ba luồng)", () => {
	it("đổi model mở hộp ghép tham số trước hộp lý do và nối lựa chọn từng lớp tới payload lưu", () => {
		const start = source.indexOf("<AiModelSwitchDialog");
		assert.ok(start >= 0);
		const element = source.slice(start, source.indexOf("/>", start) + 2);
		for (const prop of ["draft={classDraft}", "onChangeAction={handleChangeClassAction}", "onChangeMinConf={handleChangeClassMinConf}", "onContinue={handleContinueSwitch}"]) {
			assert.ok(element.includes(prop), `thiếu ${prop}`);
		}
		assert.match(source, /if \(modelChanged\) \{\s*openSwitchDialog\(/);
		assert.match(source, /previousDraft: classDraftState/);
		assert.match(source, /classPolicies: classPoliciesForSave\(\{ modelChanged, draft: classDraft \}\)/);
		assert.match(source, /validateClassInputs\(classDraft.rows, classSpec\)/);
		assert.match(source, /setClassErrors\(mapped.classPolicyErrors\);\s*if \(modelChanged && !rollbackTarget\) openSwitchDialog\(\)/);
		assert.equal(source.match(/onChangeMinConf=\{handleChangeClassMinConf\}/g).length, 2);
	});

	it("render AiProfileReasonDialogs và truyền đủ props: trạng thái hộp thoại, giới hạn lý do, ba handler", () => {
		const element = dialogsElement();
		for (const prop of [
			"saveDialog={saveDialog}",
			"rollbackTarget={rollbackTarget}",
			"modelChanged={modelChanged}",
			"dialog={dialog}",
			"reasonLimits={reasonLimits}",
			"onSubmitSave={handleSubmitSave}",
			"onSubmitRollback={handleSubmitRollback}",
			"onClose={closeDialogs}",
		]) {
			assert.ok(element.includes(prop), `thiếu ${prop}`);
		}
		assert.match(element, /onChangeReason=\{/);
		assert.match(source, /const reasonLimits = useReasonLimits\(\);/);
	});

	it("không còn dùng AiProfileConfirmDialog trực tiếp (tránh vòng qua luật lý do)", () => {
		assert.doesNotMatch(source, /<AiProfileConfirmDialog/);
		assert.doesNotMatch(source, /import AiProfileConfirmDialog/);
	});

	it("không còn trạng thái, payload, props hay lỗi mật khẩu", () => {
		assert.doesNotMatch(source, /password/i);
		assert.doesNotMatch(source, /onChangePassword|requirePassword|passwordError/);
	});

	it("rollback và lưu version dựng body bằng helper không có mật khẩu", () => {
		assert.match(source, /rollbackAiProfileVersion\(\s*rollbackTarget\.versionNo,\s*buildRollbackPayload\(\{ baseVersionNo: active\.versionNo, reason: dialog\.reason\.trim\(\) \}\)/);
		assert.match(source, /buildCreatePayload\(\{[^}]*reason: dialog\.reason\.trim\(\)/s);
	});
});

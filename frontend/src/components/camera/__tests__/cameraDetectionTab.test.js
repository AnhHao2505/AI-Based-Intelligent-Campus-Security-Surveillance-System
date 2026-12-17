import { setImmediate } from "node:timers/promises";
import assert from "node:assert/strict";
import { after, before, it } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { MemoryRouter } from "react-router-dom";
import { createServer } from "vite";

let server, Tab, api, hooks;
before(async () => {
	server = await createServer({
		configFile: false, envFile: false, appType: "custom", logLevel: "silent",
		server: { middlewareMode: true, hmr: false, watch: null },
		optimizeDeps: { noDiscovery: true, include: [] },
		plugins: [{
			name: "camera-test-services",
			transform(code, id) {
				if (id.endsWith("/CameraDetectionTab.jsx")) return code.replace('from "react"', 'from "camera-hooks"');
			},
			resolveId(id) {
				if (id === "camera-hooks") return "\0camera-hooks";
			},
			load(id) {
				if (id === "\0camera-hooks") return `
					export { default } from "react";
					export const hooks = {};
					export const useState = value => hooks.state(value);
					export const useEffect = fn => hooks.effect(fn);
					export const useMemo = fn => fn();
					export const useCallback = fn => fn;
				`;
				if (id.endsWith("/services/cameraService.js")) return `
					export const api = {};
					export const fetchDetectionSettings = async () => api.settings;
					export const updateDetectionSettings = async (_, data) => api.saved = data;
				`;
				if (id.endsWith("/services/aiProfileService.js")) return `
					import { api } from "./cameraService";
					export const getActiveAiProfile = async () => api.profile();
				`;
			},
		}],
	});
	hooks = (await server.ssrLoadModule("\0camera-hooks")).hooks;
	api = (await server.ssrLoadModule("/src/services/cameraService.js")).api;
	Tab = (await server.ssrLoadModule("/src/components/camera/CameraDetectionTab.jsx")).default;
});
after(() => server?.close());

// SSR không chạy effect. Giữ state giữa các lần gọi tab để chạy load và thử nút Lưu.
async function mount(profile, enabled = true) {
	api.settings = {
		aiEnabled: true, dayEnabled: true, nightEnabled: true, livenessMode: "OFF",
		animalAlertEnabled: enabled, disguisedAlertEnabled: !enabled,
	};
	api.profile = profile;
	api.saved = null;
	let index, effect;
	const states = [];
	hooks.state = (initial) => {
		const i = index++;
		if (!(i in states)) states[i] = initial;
		return [states[i], (next) => { states[i] = typeof next === "function" ? next(states[i]) : next; }];
	};
	hooks.effect = (fn) => { effect = fn; };
	const render = () => {
		index = 0;
		return Tab({ camera: { id: "cam" }, isAdmin: true });
	};
	render();
	effect();
	await setImmediate();
	const tree = render();
	const save = async () => {
		find(tree, (props) => props.role === "radio" && props.children === "Bật").onClick();
		await find(render(), (props) => props.className === "btn-save").onClick();
	};
	return {
		save,
		html() {
			return renderToStaticMarkup(createElement(MemoryRouter, null, tree));
		},
	};
}

function find(node, match) {
	if (Array.isArray(node)) return node.map((child) => find(child, match)).find(Boolean);
	if (!node?.props) return;
	return match(node.props) ? node.props : find(node.props.children, match);
}

const model = { classNames: ["person", "dog", "cat"] };
function alertRow(html, label) {
	return html.match(/<li\b[^>]*>[\s\S]*?<\/li>/g).find((row) => row.includes(`aria-label="${label}"`));
}

function checkSwitch(html, label, checked, disabled) {
	const button = html.match(new RegExp(`<button[^>]*aria-label="${label}"[^>]*>`))?.[0];
	assert.ok(button, label);
	assert.ok(button.includes(`aria-checked="${checked}"`));
	assert.equal(button.includes("disabled"), disabled);
}

for (const [name, profile, partial] of [
	["ALERT", () => ({ model }), false],
	["một phần", () => ({ model, classPolicies: [{ class_name: "cat", action: "IGNORE" }] }), true],
	["lỗi đọc ACTIVE", () => { throw new Error("403"); }, false],
	["chưa có version", () => null, false],
]) {
	it(`giữ công tắc camera khi ${name}`, async () => {
		const html = (await mount(profile)).html();
		checkSwitch(html, "Động vật", true, false);
		checkSwitch(html, "Người hóa trang động vật", false, false);
		assert.equal(alertRow(html, "Động vật").includes("Chỉ một số loài động vật được cảnh báo"), partial);
		assert.doesNotMatch(alertRow(html, "Người hóa trang động vật"), /Chỉ một số loài/);
		assert.doesNotMatch(html, /Không hiệu lực/);
	});
}

for (const enabled of [true, false]) {
	it(`chỉ khóa Động vật, giữ công tắc hóa trang khả dụng với giá trị đã lưu ${!enabled}`, async () => {
		const tab = await mount(() => ({
			model, classPolicies: ["dog", "cat"].map((class_name) => ({ class_name, action: "LOG_ONLY" })),
		}), enabled);
		await tab.save();
		const html = tab.html();
		checkSwitch(html, "Động vật", false, true);
		checkSwitch(html, "Người hóa trang động vật", !enabled, false);
		checkSwitch(html, "Chạy AI", true, false);
		assert.match(html, /Không hiệu lực/);
		assert.match(html, /Động vật: Chỉ ghi nhật ký/);
		assert.match(html, /href="\/admin\/ai-models"/);
		assert.doesNotMatch(alertRow(html, "Người hóa trang động vật"), /Không hiệu lực|Quản lý model AI|Chỉ phần hóa trang/);
		assert.equal(api.saved.animalAlertEnabled, enabled);
		assert.equal(api.saved.disguisedAlertEnabled, !enabled);
		assert.equal(api.saved.livenessMode, "ENFORCE");
	});
}

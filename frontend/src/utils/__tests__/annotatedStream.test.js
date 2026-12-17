import assert from "node:assert/strict";
import { test } from "node:test";
import { openAnnotatedStream } from "../annotatedStream.js";

class ImageStub extends EventTarget {
	src = null;

	removeAttribute(name) {
		assert.equal(name, "src");
		this.src = null;
	}
}

const cameraA = "https://edge.example/api/v1/stream/live-annotated?camera_code=CAM-001";
const cameraB = "https://edge.example/api/v1/stream/live-annotated?camera_code=CAM-002";

test("stops the current image request before reopening AI View or switching camera", async () => {
	const image = new ImageStub();
	for (const url of [cameraA, cameraA, cameraB]) {
		const close = openAnnotatedStream(image, async () => url, () => {});
		await Promise.resolve();
		assert.equal(image.src, url);
		close();
		assert.equal(image.src, null);
	}
});

test("cancels the token request and ignores a late response after cleanup", async () => {
	const image = new ImageStub();
	// Node 20 (CI) chưa có Promise.withResolvers
	const firstUrl = {};
	firstUrl.promise = new Promise((resolve, reject) => {
		firstUrl.resolve = resolve;
		firstUrl.reject = reject;
	});
	const statuses = [];
	let signal;
	const closeFirst = openAnnotatedStream(image, (requestSignal) => {
		signal = requestSignal;
		return firstUrl.promise;
	}, (status) => statuses.push(status));

	closeFirst();
	assert.equal(signal.aborted, true);
	const closeSecond = openAnnotatedStream(image, async () => cameraB, (status) => statuses.push(status));
	await Promise.resolve();
	firstUrl.resolve(cameraA);
	await Promise.resolve();

	assert.equal(image.src, cameraB);
	assert.deepEqual(statuses, ["streaming"]);
	closeSecond();
});

test("clears the MJPEG source on image error and discards events after cleanup", async () => {
	const image = new ImageStub();
	const statuses = [];
	const close = openAnnotatedStream(image, async () => cameraA, (status) => statuses.push(status));
	await Promise.resolve();

	image.dispatchEvent(new Event("error"));
	assert.equal(image.src, null);
	assert.deepEqual(statuses, ["streaming", "error"]);
	close();
	image.dispatchEvent(new Event("error"));
	assert.deepEqual(statuses, ["streaming", "error"]);
});

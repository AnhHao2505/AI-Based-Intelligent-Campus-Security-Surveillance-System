import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { markNotificationReadOnce } from "../notificationReadHelper.js";

describe("markNotificationReadOnce", () => {
	it("marks unread item as read optimistically, calls API once, and dispatches notification-updated", async () => {
		let items = [
			{ id: "n1", isRead: false },
			{ id: "n2", isRead: false },
		];
		const setNotifications = (updater) => {
			items = typeof updater === "function" ? updater(items) : updater;
		};
		const inFlightIdsRef = { current: new Set() };
		const calls = [];
		const events = [];
		const service = {
			markAsRead: async (id) => {
				calls.push(id);
			},
		};
		const eventTarget = {
			dispatchEvent: (ev) => events.push(ev.type),
		};

		const ok = await markNotificationReadOnce(items[0], {
			setNotifications,
			inFlightIdsRef,
			service,
			eventTarget,
		});

		assert.equal(ok, true);
		assert.equal(items[0].isRead, true);
		assert.equal(items[1].isRead, false);
		assert.deepEqual(calls, ["n1"]);
		assert.deepEqual(events, ["notification-updated"]);

		// Re-hovering an already-read item does not call API again
		const second = await markNotificationReadOnce(items[0], {
			setNotifications,
			inFlightIdsRef,
			service,
			eventTarget,
		});
		assert.equal(second, false);
		assert.deepEqual(calls, ["n1"]);
	});

	it("deduplicates concurrent calls while in flight and rolls back on failure", async () => {
		let items = [{ id: "n1", isRead: false }];
		const setNotifications = (updater) => {
			items = typeof updater === "function" ? updater(items) : updater;
		};
		const inFlightIdsRef = { current: new Set() };
		let calls = 0;
		let rejectReq;
		const service = {
			markAsRead: () => {
				calls += 1;
				return new Promise((_, reject) => {
					rejectReq = reject;
				});
			},
		};

		const firstPromise = markNotificationReadOnce(items[0], {
			setNotifications,
			inFlightIdsRef,
			service,
			eventTarget: null,
		});
		assert.equal(items[0].isRead, true);

		// Concurrent click while hover PATCH is still pending skips duplicate request
		const dupResult = await markNotificationReadOnce(
			{ id: "n1", isRead: false },
			{
				setNotifications,
				inFlightIdsRef,
				service,
				eventTarget: null,
			},
		);
		assert.equal(dupResult, false);
		assert.equal(calls, 1);

		rejectReq(new Error("network"));
		const firstResult = await firstPromise;
		assert.equal(firstResult, false);
		assert.equal(items[0].isRead, false);
		assert.equal(inFlightIdsRef.current.size, 0);
	});
});

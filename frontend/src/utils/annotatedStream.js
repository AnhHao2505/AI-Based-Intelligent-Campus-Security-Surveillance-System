/**
 * Owns the token request and the native MJPEG image request for one AI View.
 * Clearing src explicitly stops the stream even when React removes the image.
 */
export function openAnnotatedStream(image, loadUrl, onStatusChange) {
	const controller = new AbortController();

	const close = () => {
		if (controller.signal.aborted) return;
		controller.abort();
		image.removeEventListener("error", handleError);
		image.removeAttribute("src");
	};

	function handleError() {
		if (controller.signal.aborted) return;
		close();
		onStatusChange("error");
	}

	image.addEventListener("error", handleError);
	loadUrl(controller.signal)
		.then((url) => {
			if (controller.signal.aborted) return;
			image.src = url;
			onStatusChange("streaming");
		})
		.catch(handleError);

	return close;
}

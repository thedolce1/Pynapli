@file:OptIn(ExperimentalWasmJsInterop::class)

package com.pynapli.web.platform

import kotlin.js.ExperimentalWasmJsInterop

// Kotlin/Wasm JS interop requires js() to be the whole body of a top-level function.

private fun localStorageGetItem(key: String): String? = js("window.localStorage.getItem(key)")

private fun localStorageSetItem(
    key: String,
    value: String,
): Unit = js("window.localStorage.setItem(key, value)")

private fun localStorageRemoveItem(key: String): Unit = js("window.localStorage.removeItem(key)")

private fun sessionStorageGetItem(key: String): String? = js("window.sessionStorage.getItem(key)")

private fun sessionStorageSetItem(
    key: String,
    value: String,
): Unit = js("window.sessionStorage.setItem(key, value)")

private fun sessionStorageRemoveItem(key: String): Unit = js("window.sessionStorage.removeItem(key)")

internal fun windowLocationHostname(): String = js("window.location.hostname")

// Optional prod API origin injected by index.html at deploy time (no Wasm rebuild). Empty/unset -> null.
internal fun apiBaseOverride(): String? = js("window.__PYNAPLI_API_BASE__ || null")

internal fun windowLocationPathname(): String = js("window.location.pathname")

internal fun historyPushState(path: String): Unit = js("window.history.pushState(null, '', path)")

internal fun historyReplaceState(path: String): Unit = js("window.history.replaceState(null, '', path)")

internal fun historyGo(delta: Int): Unit = js("window.history.go(delta)")

internal fun onWindowPopState(handler: () -> Unit): Unit = js("window.addEventListener('popstate', handler)")

internal fun onWindowEvent(
    name: String,
    handler: () -> Unit,
): Unit = js("window.addEventListener(name, handler)")

internal fun installPromptAvailable(): Boolean = js("window.__pynapliInstallPrompt != null")

internal fun geolocationAvailable(): Boolean = js("'geolocation' in navigator")

internal fun onDocumentVisible(handler: () -> Unit): Unit =
    js(
        """{
        document.addEventListener('visibilitychange', function () {
            if (document.visibilityState === 'visible') { handler(); }
        });
    }""",
    )

/** Calls [handler] with true when the tab becomes visible and false when it is hidden. */
internal fun onDocumentVisibilityChange(handler: (Boolean) -> Unit): Unit =
    js(
        """{
        document.addEventListener('visibilitychange', function () {
            handler(document.visibilityState === 'visible');
        });
    }""",
    )

internal fun documentVisible(): Boolean = js("document.visibilityState === 'visible'")

internal fun setDocumentTitle(title: String): Unit = js("document.title = title")

/**
 * MC-6: the installed PWA's icon badge (Badging API). Feature-detected, since most browsers and every uninstalled tab
 * lack it; zero clears it. A refused promise is ignored: the badge is a nicety, the tab title carries the count.
 */
internal fun setAppBadge(count: Int): Unit =
    js(
        """{
        if (!('setAppBadge' in navigator)) { return; }
        var pending = count > 0 ? navigator.setAppBadge(count) : navigator.clearAppBadge();
        if (pending && pending.catch) { pending.catch(function () {}); }
    }""",
    )

/** Calls [handler] whenever the browser window loses focus (`blur` on `window`). */
internal fun onWindowBlur(handler: () -> Unit): Unit =
    js(
        """{
        window.addEventListener('blur', function () { handler(); });
    }""",
    )

/**
 * Opens the browser image picker and reads the chosen file. Bytes cross the JS
 * boundary as one base64 string (single interop call; a per-byte copy would take
 * millions). Cancelling the OS dialog fires no callback — nothing is pending UI-side.
 */
internal fun openBrowserImagePicker(onPicked: (String, String) -> Unit): Unit =
    js(
        """{
        var input = document.createElement('input');
        input.type = 'file';
        input.accept = 'image/*';
        input.onchange = function () {
            var file = input.files && input.files[0];
            if (!file) { return; }
            var reader = new FileReader();
            reader.onload = function () {
                var bytes = new Uint8Array(reader.result);
                var binary = '';
                var chunk = 0x8000;
                for (var i = 0; i < bytes.length; i += chunk) {
                    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
                }
                onPicked(btoa(binary), file.type || 'image/jpeg');
            };
            reader.readAsArrayBuffer(file);
        };
        input.click();
    }""",
    )

internal fun requestBrowserGeolocation(
    onSuccess: (Double, Double, Double) -> Unit,
    onPermissionDenied: () -> Unit,
    onUnavailable: () -> Unit,
): Unit =
    js(
        """{
        navigator.geolocation.getCurrentPosition(
            function (position) {
                onSuccess(position.coords.latitude, position.coords.longitude, position.coords.accuracy);
            },
            function (error) {
                if (error.code === 1) { onPermissionDenied(); } else { onUnavailable(); }
            },
            { enableHighAccuracy: false, timeout: 15000, maximumAge: 60000 }
        );
    }""",
    )

/**
 * Starts the foreground location watch (G3-E): `watchPosition` at low accuracy, accepting a fix up to
 * 30 s old. The watch id lives on the JS side (`window.__pynapliGeoWatch`), so a second start is a
 * no-op. A refusal (error code 1: the permission was revoked) clears the watch and calls
 * [onPermissionDenied]; any other error is ignored, since the watch keeps trying on its own.
 */
internal fun startBrowserGeolocationWatch(
    onFix: (Double, Double, Double) -> Unit,
    onPermissionDenied: () -> Unit,
): Unit =
    js(
        """{
        if (window.__pynapliGeoWatch != null) { return; }
        window.__pynapliGeoWatch = navigator.geolocation.watchPosition(
            function (position) {
                onFix(position.coords.latitude, position.coords.longitude, position.coords.accuracy);
            },
            function (error) {
                if (error.code === 1) {
                    if (window.__pynapliGeoWatch != null) { navigator.geolocation.clearWatch(window.__pynapliGeoWatch); }
                    window.__pynapliGeoWatch = null;
                    onPermissionDenied();
                }
            },
            { enableHighAccuracy: false, maximumAge: 30000, timeout: 60000 }
        );
    }""",
    )

/** Stops the foreground location watch; a no-op when none runs. */
internal fun stopBrowserGeolocationWatch(): Unit =
    js(
        """{
        if (window.__pynapliGeoWatch != null) {
            navigator.geolocation.clearWatch(window.__pynapliGeoWatch);
            window.__pynapliGeoWatch = null;
        }
    }""",
    )

/**
 * Calls [handler] when ANOTHER tab of this origin changes localStorage [key] (the `storage` event
 * never fires in the tab that wrote). A null event key means that tab cleared all of storage.
 */
internal fun onOtherTabStorageChange(
    key: String,
    handler: () -> Unit,
): Unit =
    js(
        """{
        window.addEventListener('storage', function (event) {
            if (event.key === key || event.key === null) { handler(); }
        });
    }""",
    )

/**
 * Calls [onGranted] only when the site already holds the geolocation permission, so a caller can
 * refresh a fix without ever showing the browser's prompt (the resume path). Browsers without the
 * Permissions API, or that reject the query, simply never call back.
 */
internal fun whenGeolocationAlreadyGranted(onGranted: () -> Unit): Unit =
    js(
        """{
        if (!navigator.permissions || !navigator.permissions.query) { return; }
        navigator.permissions.query({ name: 'geolocation' }).then(function (status) {
            if (status.state === 'granted') { onGranted(); }
        }).catch(function () {});
    }""",
    )

internal fun showInstallPrompt(): Unit =
    js(
        """{
        if (window.__pynapliInstallPrompt) {
            window.__pynapliInstallPrompt.prompt();
            window.__pynapliInstallPrompt = null;
        }
    }""",
    )

/**
 * Browser `localStorage` behind a tiny seam so stores stay testable and every browser
 * touchpoint is greppable in one place. Values are strings only; callers own encoding.
 */
internal object BrowserLocalStorage {
    fun get(key: String): String? = runCatching { localStorageGetItem(key) }.getOrNull()

    fun set(
        key: String,
        value: String,
    ) {
        // Quota errors (private-browsing modes) degrade to session-only behavior.
        runCatching { localStorageSetItem(key, value) }
    }

    fun remove(key: String) {
        runCatching { localStorageRemoveItem(key) }
    }
}

/**
 * Browser `sessionStorage`: like [BrowserLocalStorage] but scoped to the tab and gone when it
 * closes. For what must not outlive the visit (a sign-up waiting for its emailed code).
 */
internal object BrowserSessionStorage {
    fun get(key: String): String? = runCatching { sessionStorageGetItem(key) }.getOrNull()

    fun set(
        key: String,
        value: String,
    ) {
        runCatching { sessionStorageSetItem(key, value) }
    }

    fun remove(key: String) {
        runCatching { sessionStorageRemoveItem(key) }
    }
}

/**
 * The browser's default font size in CSS px: 16 unless the user changed it in the browser's
 * settings (Chrome: Appearance > Font size; Large is 20, Very large is 24). Read through a probe
 * element sized `medium`, the CSS keyword for exactly that preference.
 */
internal fun browserDefaultFontSizePx(): Double =
    js(
        "(() => { const p = document.createElement('div'); p.style.cssText = 'position:absolute;visibility:hidden;font-size:medium'; document.body.appendChild(p); const px = parseFloat(getComputedStyle(p).fontSize) || 16; p.remove(); return px; })()",
    )

/**
 * Tells index.html's boot supervisor that the app has painted in its brand font, so it can lift
 * the boot splash (UI-2). Until then the splash covers the canvas, which hides the fallback-font
 * frames while Manrope downloads.
 */
internal fun signalAppPainted(): Unit = js("window.dispatchEvent(new Event('pynapli-painted'))")

/**
 * Tells index.html this bundle sends 'pynapli-painted' (UI-2), so its boot supervisor may hold the
 * splash over the canvas until then. Without the flag (a returning visitor whose service worker
 * still serves an older bundle under the new index.html) the supervisor lifts the splash as soon as
 * the app mounts, instead of covering a running app until its backstop. Set before ComposeViewport.
 */
internal fun markBundleHoldsSplash(): Unit = js("window.__pynapliHoldsSplash = true")

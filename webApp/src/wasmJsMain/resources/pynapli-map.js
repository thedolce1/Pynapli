/*
 * G3-F destination map for the web companion: MapLibre GL JS reading the Protomaps basemap archive
 * through the pmtiles protocol (docs.protomaps.com/pmtiles/maplibre). Loaded by
 * WebDestinationMapRenderer only when the destination sheet shows a map AND index.html carries
 * window.__PYNAPLI_MAP_TILES_URL__; with the feature off nothing here, and nothing third-party, loads.
 *
 * Everything is first-party and same-origin: the libraries are vendored under /vendor/maplibre/
 *   maplibre-gl 5.24.1 (npm, BSD-3-Clause), CSP build: dist/maplibre-gl-csp.js + -csp-worker.js,
 *     which needs no 'unsafe-eval' and no blob: workers;
 *   pmtiles 4.5.0 (npm, BSD-3-Clause), dist/pmtiles.js.
 * Both were taken from the npm tarballs after checking the registry's sha512 integrity. The only
 * other origin is the tile host (the archive and its fonts/), which the CSP must allow in connect-src.
 *
 * Why a DOM layer: the Compose canvas can't host a WebGL map, so the map is a fixed-position element
 * kept over a Compose placeholder (Kotlin sends its bounds on every layout). The pin and the ~1 km
 * circle are drawn here too, because Compose can't paint over this element.
 *
 * Privacy: no geolocation control, no device position, nothing logged; the camera is reported only to
 * the Kotlin callback.
 *
 * Contract with Kotlin (webApp/.../location/WebDestinationMapRenderer.kt):
 *   open(styleJson, lat, lon, onIdle(lat, lon, zoom), onFailed()) -> id (string, "" if unavailable)
 *   place(id, leftCss, topCss, widthCss, heightCss)   recentre(id, lat, lon)   close(id)
 */
(function () {
    'use strict';

    var BASE = '/vendor/maplibre/';
    var INITIAL_ZOOM = 12; // a few km across: the ~1 km circle and its neighbourhood in view
    var PIN_RADIUS_METERS = 1000;
    var ready = null;
    var maps = {};
    var nextId = 1;

    function loadScript(src) {
        return new Promise(function (resolve, reject) {
            var script = document.createElement('script');
            script.src = src;
            script.async = false;
            script.onload = function () { resolve(); };
            script.onerror = function () { script.remove(); reject(new Error('load failed')); };
            document.head.appendChild(script);
        });
    }

    function loadStyle(href) {
        if (document.querySelector('link[data-pynapli-map]')) return;
        var link = document.createElement('link');
        link.rel = 'stylesheet';
        link.href = href;
        link.setAttribute('data-pynapli-map', '');
        document.head.appendChild(link);
    }

    function libraries() {
        if (ready) return ready;
        loadStyle(BASE + 'maplibre-gl.css');
        ready = loadScript(BASE + 'maplibre-gl-csp.js')
            .then(function () { return loadScript(BASE + 'pmtiles.js'); })
            .then(function () {
                window.maplibregl.setWorkerUrl(BASE + 'maplibre-gl-csp-worker.js');
                // Once per page, as the pmtiles docs advise.
                var protocol = new window.pmtiles.Protocol();
                window.maplibregl.addProtocol('pmtiles', protocol.tile);
            })
            .catch(function (error) {
                ready = null;
                throw error;
            });
        return ready;
    }

    function metersPerPixel(lat, zoom) {
        return 40075016.686 * Math.cos(lat * Math.PI / 180) / (512 * Math.pow(2, zoom));
    }

    function overlayElements(host) {
        var circle = document.createElement('div');
        circle.style.cssText =
            'position:absolute;left:50%;top:50%;border-radius:50%;pointer-events:none;' +
            'transform:translate(-50%,-50%);background:rgba(255,201,40,0.14);' +
            'border:1.5px solid rgba(255,201,40,0.55);box-sizing:border-box;';
        var pin = document.createElement('div');
        pin.setAttribute('aria-hidden', 'true');
        pin.style.cssText =
            'position:absolute;left:50%;top:50%;width:18px;height:18px;margin:-26px 0 0 -9px;' +
            'border-radius:50% 50% 50% 0;transform:rotate(-45deg);background:#FFC928;' +
            'box-shadow:0 0 0 2px #0B0B0E;pointer-events:none;';
        host.appendChild(circle);
        host.appendChild(pin);
        return circle;
    }

    function updateCircle(entry) {
        var center = entry.map.getCenter();
        var diameter = 2 * PIN_RADIUS_METERS / metersPerPixel(center.lat, entry.map.getZoom());
        var visible = diameter >= 12 && diameter <= 800;
        entry.circle.style.display = visible ? 'block' : 'none';
        entry.circle.style.width = diameter + 'px';
        entry.circle.style.height = diameter + 'px';
    }

    function open(styleJson, lat, lon, onIdle, onFailed) {
        var id = String(nextId++);
        var host = document.createElement('div');
        host.setAttribute('role', 'application');
        host.setAttribute('aria-label', 'Map. Drag the map or click a spot to move the pin.');
        host.style.cssText = 'position:fixed;left:0;top:0;width:0;height:0;overflow:hidden;' +
            'border-radius:12px;z-index:10;visibility:hidden;';
        document.body.appendChild(host);
        maps[id] = { host: host, map: null, circle: null, rect: null };

        libraries().then(function () {
            var entry = maps[id];
            if (!entry) return; // closed while loading
            var style;
            try { style = JSON.parse(styleJson); } catch (e) { onFailed(); return; }
            var map = new window.maplibregl.Map({
                container: host,
                style: style,
                center: [lon, lat],
                zoom: INITIAL_ZOOM,
                dragRotate: false,
                pitchWithRotate: false,
                touchPitch: false,
                attributionControl: { compact: true }
            });
            map.touchZoomRotate.disableRotation();
            entry.map = map;
            entry.circle = overlayElements(host);
            map.on('move', function () { updateCircle(entry); });
            map.on('moveend', function () {
                var c = map.getCenter();
                onIdle(c.lat, c.lng, map.getZoom());
            });
            map.on('click', function (e) { map.easeTo({ center: e.lngLat }); });
            map.once('load', function () { updateCircle(entry); });
            if (entry.rect) apply(entry);
        }).catch(function () { onFailed(); });
        return id;
    }

    function apply(entry) {
        var r = entry.rect;
        var visible = r.width > 0 && r.height > 0;
        entry.host.style.left = r.left + 'px';
        entry.host.style.top = r.top + 'px';
        entry.host.style.width = r.width + 'px';
        entry.host.style.height = r.height + 'px';
        entry.host.style.visibility = visible ? 'visible' : 'hidden';
        if (entry.map) entry.map.resize();
    }

    function place(id, left, top, width, height) {
        var entry = maps[id];
        if (!entry) return;
        entry.rect = { left: left, top: top, width: width, height: height };
        apply(entry);
    }

    function recentre(id, lat, lon) {
        var entry = maps[id];
        if (!entry || !entry.map) return;
        entry.map.easeTo({ center: [lon, lat] });
    }

    function close(id) {
        var entry = maps[id];
        if (!entry) return;
        delete maps[id];
        if (entry.map) entry.map.remove();
        if (entry.host.parentNode) entry.host.parentNode.removeChild(entry.host);
    }

    window.__pynapliMap = { open: open, place: place, recentre: recentre, close: close };
})();

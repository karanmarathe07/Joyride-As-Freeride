/*
 * Trusted Rough.js rendering harness. Loaded once into an AndroidX JavaScriptEngine
 * isolate after the pinned rough.js bundle (4.6.6). Model output is never evaluated as
 * JavaScript: the only entry point accepts a JSON string of validated primitive
 * descriptions and returns JSON path data. All geometry is generated on-device.
 */
(function () {
  "use strict";
  if (typeof rough === "undefined" || !rough || typeof rough.generator !== "function") {
    throw new Error("rough.js is not loaded");
  }
  var MAX_SHAPES = 64;
  var ALLOWED_KINDS = {
    rectangle: 1, ellipse: 1, line: 1, polygon: 1, linearPath: 1, curve: 1, path: 1
  };
  var ALLOWED_FILLS = {
    hachure: 1, "cross-hatch": 1, solid: 1, zigzag: 1, dots: 1, none: 1
  };
  var PATH_RE = /^[MmLlHhVvCcSsQqTtZz0-9eE.,\s+-]+$/;

  function num(v, fallback, min, max) {
    var n = typeof v === "number" ? v : Number(v);
    if (!isFinite(n)) return fallback;
    if (typeof min === "number" && n < min) n = min;
    if (typeof max === "number" && n > max) n = max;
    return n;
  }

  function sanitizePoint(p) {
    if (!p || typeof p !== "object") return null;
    var x = Number(p.x), y = Number(p.y);
    if (!isFinite(x) || !isFinite(y) || x < -100 || x > 1100 || y < -100 || y > 1100) return null;
    return [x, y];
  }

  function buildOptions(shape, defaults) {
    var fill = shape.fill === true && ALLOWED_FILLS[shape.fillStyle || "hachure"] &&
      (shape.fillStyle || "hachure") !== "none";
    return {
      roughness: num(shape.roughness, defaults.roughness, 0, 3.5),
      bowing: num(shape.bowing, defaults.bowing, 0, 3),
      stroke: "#000",
      strokeWidth: 1,
      fill: fill ? "#000" : undefined,
      fillStyle: fill ? (shape.fillStyle || "hachure") : undefined,
      fillWeight: num(shape.fillWeight, 0.75, 0.1, 3) === 1 ? 0.8 : num(shape.fillWeight, 0.75, 0.1, 3),
      hachureGap: num(shape.hachureGap, 6, 1, 80),
      hachureAngle: num(shape.hachureAngle, -41, -180, 180),
      seed: Math.abs(Math.floor(num(shape.seed, 1, 1, 2147483000))) || 1,
      disableMultiStroke: shape.disableMultiStroke === true,
      disableMultiStrokeFill: shape.disableMultiStroke === true,
      preserveVertices: false,
      curveStepCount: num(shape.curveStepCount, 9, 3, 24),
      maxRandomnessOffset: num(shape.maxRandomnessOffset, 2, 0, 6)
    };
  }

  function drawableFor(generator, shape, options) {
    switch (shape.kind) {
      case "rectangle":
        return generator.rectangle(
          num(shape.x, 0, -100, 1100), num(shape.y, 0, -100, 1100),
          num(shape.w, 1, 1, 1200), num(shape.h, 1, 1, 1200), options
        );
      case "ellipse":
        return generator.ellipse(
          num(shape.x, 0, -100, 1100), num(shape.y, 0, -100, 1100),
          num(shape.w, 1, 1, 1200), num(shape.h, 1, 1, 1200), options
        );
      case "line":
        return generator.line(
          num(shape.x1, 0, -100, 1100), num(shape.y1, 0, -100, 1100),
          num(shape.x2, 0, -100, 1100), num(shape.y2, 0, -100, 1100), options
        );
      case "polygon":
      case "linearPath": {
        var raw = Array.isArray(shape.points) ? shape.points : [];
        if (raw.length < 2 || raw.length > 120) return null;
        var pts = [];
        for (var i = 0; i < raw.length; i++) {
          var p = sanitizePoint(raw[i]);
          if (!p) return null;
          pts.push(p);
        }
        return shape.kind === "polygon"
          ? generator.polygon(pts, options)
          : generator.linearPath(pts, shape.closed === true, options);
      }
      case "curve": {
        var rawCurve = Array.isArray(shape.points) ? shape.points : [];
        if (rawCurve.length < 2 || rawCurve.length > 120) return null;
        var cpts = [];
        for (var j = 0; j < rawCurve.length; j++) {
          var cp = sanitizePoint(rawCurve[j]);
          if (!cp) return null;
          cpts.push(cp);
        }
        return generator.curve(cpts, options);
      }
      case "path": {
        var d = typeof shape.d === "string" ? shape.d.trim() : "";
        if (!d || d.length > 4000 || !PATH_RE.test(d)) return null;
        return generator.path(d, options);
      }
      default:
        return null;
    }
  }

  function normalizePaths(paths) {
    var out = [];
    if (!Array.isArray(paths)) return out;
    for (var i = 0; i < paths.length; i++) {
      var p = paths[i];
      if (!p || typeof p.d !== "string" || !p.d || p.d.length > 120000) continue;
      var hasFill = typeof p.fill === "string" && p.fill !== "none";
      var role;
      if (hasFill) role = "fill";
      else if (i === paths.length - 1) role = "outline";
      else role = "sketch_fill";
      out.push({
        d: p.d,
        role: role,
        width: num(p.strokeWidth, 1, 0, 10)
      });
    }
    return out;
  }

  globalThis.__roughRender = function (inputJson) {
    try {
      var request = JSON.parse(String(inputJson));
      if (!request || !Array.isArray(request.shapes) || request.shapes.length === 0 ||
          request.shapes.length > MAX_SHAPES) {
        return JSON.stringify({ ok: false, error: "invalid_request" });
      }
      var defaults = request.defaults && typeof request.defaults === "object" ? request.defaults : {};
      var generator = rough.generator();
      var result = [];
      for (var i = 0; i < request.shapes.length; i++) {
        var shape = request.shapes[i];
        if (!shape || typeof shape !== "object" || !ALLOWED_KINDS[shape.kind]) {
          return JSON.stringify({ ok: false, error: "unsupported_shape" });
        }
        var options = buildOptions(shape, defaults);
        var drawable = drawableFor(generator, shape, options);
        if (!drawable) {
          return JSON.stringify({ ok: false, error: "invalid_shape_args" });
        }
        var paths = normalizePaths(generator.toPaths(drawable));
        result.push({ kind: shape.kind, paths: paths });
      }
      return JSON.stringify({ ok: true, result: result });
    } catch (e) {
      return JSON.stringify({ ok: false, error: "render_failed" });
    }
  };

  "ready";
})();

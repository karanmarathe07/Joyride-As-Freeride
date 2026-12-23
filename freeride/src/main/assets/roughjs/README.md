# Bundled Rough.js

- Package: `roughjs@4.6.6`
- Source: `https://registry.npmjs.org/roughjs/-/roughjs-4.6.6.tgz`
- Bundled file: `rough.js` (27,762 bytes), SHA-256 `6853AF8619532F3939B156CD16824D2E14F31E71D3DF306AD5558EEAFACAB194`
- License: MIT (see `LICENSE.txt`), Copyright (c) 2019 Preet Shihn.

`rough.js` is the unmodified browser bundle from the npm package. It is loaded once into a
local AndroidX JavaScriptEngine isolate. `harness.js` is Freeride's own trusted adapter that
accepts only validated JSON drawing primitives and returns path geometry. Model output is
never executed as JavaScript. No CDN or remote script is used at runtime.

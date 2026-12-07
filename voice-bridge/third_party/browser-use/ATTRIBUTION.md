# Third-Party Attribution — Browser Use

- **Upstream Repository**: https://github.com/browser-use/browser-use
- **Pinned Branch**: `main`
- **Pinned Commit SHA**: `456ff150afb8fd09fc32db1a0d4d64bd85c505cd`
- **License**: MIT License, Copyright (c) 2024 Gregor Zunic (see [LICENSE](./LICENSE))
- **Selectively Adapted Component**:
  - `browser_use/ax.py` (`PROBE_JS`, lines 109–166: style-noise-filtered DOM `MutationObserver` + same-origin iframe delta tracking for action outcome verification) → adapted into `voice-bridge/browser-extension/background.js` (keeping AIForge's existing native-messaging Chrome extension and real Chrome user profile completely intact without CDP/Playwright/Cloud).

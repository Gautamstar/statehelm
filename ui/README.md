# Statehelm Studio

Vite + React 19 + TypeScript + @xyflow/react. Build output `dist/` is static with a relative base.

- `npm ci && npm run build && npm test`
- Dev with mock API: `npm run mock` (port 8080) and `npm run dev` (proxies POST `/` and `/api` to `STATEHELM_URL`, default http://localhost:8080).
- Mock start input accepts `_stepMs` (event pacing) and `failAt` (task name to fail).
- Screenshots: `docs/choice-mid-run.png`, `docs/choice-finished.png`.

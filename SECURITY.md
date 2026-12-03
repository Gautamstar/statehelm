# Security Policy

## Reporting a vulnerability

Please report security problems privately through GitHub: open the repository's **Security** tab and choose **Report a vulnerability** (private vulnerability reporting). Do not open a public issue for something exploitable.

Include what you found, the version or commit, steps to reproduce, and the impact you see. You should get an acknowledgement within a few days. This is a small project, so fix timelines depend on severity and on how many people are working on it.

## Supported versions

Statehelm is pre-1.0. Only the latest commit on `main` receives security fixes.

## What is in scope

- The AWS-compatible API (`POST /`), including SigV4 verification and request limits.
- The SSRF guard and the task invokers in `statehelm-targets`.
- Demo mode (`statehelm.demo.enabled=true`) and its guards.
- The Studio UI and the SSE endpoint.

## Things to know before deploying

- `STATEHELM_AUTH_MODE=DEV_BYPASS` skips signature checks. Use it only on a machine you control, never on an internet-facing instance.
- Never set `statehelm.targets.allow-private-addresses=true` outside tests. It turns off the SSRF guard.
- The public demo runs anonymously by design and relies on its guards (target allowlist, rate limits, caps, TTL purge). Follow the checklist in `docs/deploy.md` before exposing one.

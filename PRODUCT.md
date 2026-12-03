# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Stack
Plain static HTML, CSS and JavaScript, no build step, deployed to GitHub Pages from `site/` in this repository (user choice).

## Users
Two audiences of equal weight on the landing page:
- Backend and platform engineers who run workflow orchestration today (often AWS Step Functions) and are weighing a self-hosted alternative. Job: decide in a few minutes whether Statehelm fits and how to try it.
- Hiring managers and engineers reviewing the author's work. Job: judge the quality of the engineering from the design, the tests and the evidence.

## Product Purpose
Statehelm runs Amazon States Language state machines on infrastructure the user controls, backed only by PostgreSQL 16, and speaks the AWS Step Functions JSON 1.0 API so boto3 and other AWS SDKs work with a changed endpoint (Terraform works only through a test shim today). Success for the landing page: a visitor understands that in about ten seconds and reaches a running example in one click.

## Positioning
Step Functions-compatible API and ASL engine with one moving part (Postgres, no queue, cache or coordinator), a live graph debugger built in, and a repeatable crash-recovery test. It is an independent clean-room implementation, not affiliated with Amazon Web Services.

## Operating Context
Visitors arrive from GitHub, a resume or a link shared by the author. The repository is public at https://github.com/Gautamstar/statehelm (Apache-2.0). The page is hosted on GitHub Pages. The live demo is the Studio UI in demo mode behind a Cloudflare Tunnel on an OVHcloud VPS; it is not live yet and needs a domain. Until then the primary button plays a recorded replay of the example machines in the browser.

## Capabilities and Constraints
- 14 Step Functions RPC actions, eight ASL state types (Map inline with MaxConcurrency), JSONPath data flow, six States.* intrinsics, Retry, Catch, timeouts, heartbeats and `.waitForTaskToken`.
- HTTP and HTTPS task targets with an SSRF guard that validates inside the HTTP client's DNS lookup; SQS through an optional adapter (tested against ElasticMQ, not against AWS SQS itself).
- At-least-once step execution: task targets must tolerate a repeated call.
- Not supported: distributed S3 Map, JSONata, activity polling, the 200+ native AWS integrations. Terraform works only through a test shim today (five RPCs missing).
- Young project (0.1), not run under production load.
- Terms: "state machine", "execution", "transition", "state". Use "Statehelm" for the product; "AWS Step Functions" only to describe compatibility, never as a logo or brand treatment.
- Undecided: the domain name, the live demo URL, the author's name on the page.

## Brand Commitments
Name: Statehelm. License: Apache-2.0. Must carry the non-affiliation note (see NOTICE). No Amazon or AWS logos, colors or trade dress.

## Evidence on Hand
- Crash-recovery test, repeatable with `tests/chaos/run.sh`: 200 executions across 3 replicas, 8 SIGKILLs, 200 succeeded, 0 lost transitions, 0 duplicate events.
- 29 boto3 conformance tests, about 280 JUnit tests, 17 UI tests, CI green on every push.
- Benchmark (`bench/results/RESULTS.md`), one run per row on an M4 Pro laptop with everything co-located, high run-to-run variance: Pass-only 374 transitions/s on 1 replica and 851 on 3; Task 234 and 394; p99 between 544 and 1082 ms. No other engine was measured, so no comparison numbers may appear.
- Real screenshots of Studio in `ui/docs/` (Choice machine mid-run and finished).
- Design documents in `docs/` (architecture, design decisions, testing).
- Absent, must not be fabricated: customers, testimonials, press, GitHub stars, production users, pricing, cost-saving claims beyond AWS's published list price arithmetic.

## Product Principles
1. Say what it is and what it is not, in the same breath. Limits are stated plainly.
2. Show the running thing before explaining it.
3. Every number on the page is a measured one with its caveat, or it is not on the page.
4. One click from first screen to something running.
5. The page is evidence of the author's judgment: restraint, accuracy and craft over decoration.

## Accessibility & Inclusion
Meet WCAG 2.2 AA: keyboard operable, visible focus, reduced-motion respected (the replay must not require motion to be understood), text alternatives for the graph, no information carried by color alone (the Studio already pairs color with icons and labels).

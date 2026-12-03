---
name: Statehelm Landing Page
description: A transit-map world for the Statehelm landing page; workflows are colored lines, sections are stops on one vertical line.
colors:
  paper: "#fbfbf9"
  ink: "#111111"
  muted-ink: "#4b4b47"
  hairline: "#d6d6d0"
  surface-white: "#ffffff"
  code-chip: "#efefea"
  main-line-blue: "#0057e7"
  branch-violet: "#7a3fb0"
  branch-amber: "#b86f00"
  ok-green: "#0a7a3d"
  fault-red: "#c4321f"
typography:
  display:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "clamp(2.3rem, 5.4vw, 4.1rem)"
    fontWeight: 800
    lineHeight: 1.02
    letterSpacing: "-0.028em"
  headline:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "clamp(1.7rem, 3.4vw, 2.5rem)"
    fontWeight: 800
    lineHeight: 1.1
    letterSpacing: "-0.02em"
  title:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "1.2rem"
    fontWeight: 800
    lineHeight: 1.6
    letterSpacing: "-0.01em"
  body:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "1.0625rem"
    fontWeight: 400
    lineHeight: 1.6
  small:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "0.95rem"
    fontWeight: 400
    lineHeight: 1.6
  label:
    fontFamily: "Archivo, Helvetica Neue, Arial, sans-serif"
    fontSize: "0.82rem"
    fontWeight: 700
    lineHeight: 1.6
    letterSpacing: "0.04em"
  code:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, Menlo, monospace"
    fontSize: "0.9rem"
    fontWeight: 400
    lineHeight: 1.6
rounded:
  sharp: "2px"
  pill: "999px"
  station: "50%"
spacing:
  gutter: "clamp(1.25rem, 4vw, 3.5rem)"
  rail: "clamp(3.25rem, 7vw, 6rem)"
  line: "14px"
  stop-gap: "clamp(4rem, 8vw, 6.5rem)"
components:
  button-primary:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
    rounded: "{rounded.sharp}"
    padding: "1.1rem 1.75rem"
  button-primary-hover:
    backgroundColor: "{colors.main-line-blue}"
    textColor: "{colors.paper}"
  button-primary-busy:
    backgroundColor: "{colors.muted-ink}"
    textColor: "{colors.paper}"
  link-exit:
    backgroundColor: "{colors.paper}"
    textColor: "{colors.ink}"
    rounded: "0"
    padding: "1rem 1.6rem"
  link-exit-hover:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
  status-chip:
    backgroundColor: "{colors.paper}"
    textColor: "{colors.ink}"
    rounded: "{rounded.pill}"
    padding: "0.2rem 0.75rem 0.2rem 0.5rem"
  ticket:
    backgroundColor: "{colors.surface-white}"
    textColor: "{colors.ink}"
    rounded: "0"
  ticket-head:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.paper}"
    typography: "{typography.label}"
    padding: "0.4rem 1rem"
  status-board:
    backgroundColor: "{colors.surface-white}"
    textColor: "{colors.ink}"
    rounded: "0"
    padding: "1rem 1.1rem"
---

# Design System: Statehelm Landing Page

Scope: this file describes the static landing page in `site/` only. The Studio app in `ui/` has its own look and is out of scope.

## Overview

**Creative North Star: "The Line Map"**

The page is a transit map you ride. A workflow is a heavy colored line with round caps, a state is a white station with a thick ink rim, and the page itself is one vertical line down the left edge with each section as a stop. The ground is near-white paper, the ink is near-black, and the only saturated color comes from the lines. The page reads as signage: bold, flat, legible at a glance, with nothing glowing and nothing floating.

Density is moderate and information-first. Evidence lives on a status board (a ruled table), code lives on tickets (a ruled box with an ink title bar), limits live on a notice list. These ruled, 2px-bordered boxes replace cards. Everything is drawn with one stroke weight vocabulary: 2px rules around boxes, 14px lines for routes, 5 to 6px rims for stations.

State is always shown by icon and fill together (a check on green, a cross on red, a filled ink station when active), never by hue alone.

**Key Characteristics:**
- Near-white paper with ink text; color appears only as route lines and state fills.
- Heavy 14px round-capped lines; white stations with ink rims.
- One vertical line down the page, sections as interchange stops.
- Archivo for everything people read, JetBrains Mono only for code and data.
- Flat. No shadows, no gradients, no blur. Depth comes from ink borders and fill inversion.
- Square-ish controls (2px radius) beside circular stations and pill status chips.

## Colors

A paper-and-ink base with three unrelated route hues and two state colors. The route hues are labels for lines, not a brand gradient.

### Primary
- **Main Line Blue** (#0057e7): the trunk route in the map, the first section line (Run it), the focus ring, link hover, button hover, and the running chip state.

### Secondary
- **Branch Violet** (#7a3fb0): the second branch in the map, the Evidence section line, and the rail beside the design stations list.
- **Branch Amber** (#b86f00): the first branch in the map, the Design section line, and the in-flight branch marker.

### Tertiary
- **Service Green** (#0a7a3d): finished state only (station fill with check, done chip).
- **Fault Red** (#c4321f): failed state only (station fill with cross, failed log row).

### Neutral
- **Paper** (#fbfbf9): page ground, light text on ink, selection text.
- **Ink** (#111111): text, rules, station rims, the filled button, the dashed Catch line.
- **Muted Ink** (#4b4b47): captions, secondary table detail, kind labels on the map, busy button.
- **Hairline** (#d6d6d0): row dividers inside the event log only.
- **Surface White** (#ffffff): station interiors, tickets, status board, log, notices.
- **Code Chip** (#efefea): inline code background.

### Named Rules
**The Line Hue Rule.** Blue, violet and amber name routes. They are never used as button fills, backgrounds or decoration. Only green and red carry state, and always with an icon.

**The One Filled Control Rule.** The primary action is the only solid ink-filled button on the page. The exit link is outlined and inverts on hover.

## Typography

**Display Font:** Archivo (Helvetica Neue, Arial, sans-serif), variable weight, self-hosted woff2.
**Body Font:** Archivo, same file.
**Label/Mono Font:** JetBrains Mono (ui-monospace, Menlo), self-hosted, used only for code, event logs, machine names and station kind labels.

**Character:** A bold, tight grotesque at weight 800 for station-sign headings, calm 400 for reading text. The mono face is functional, never decorative.

### Hierarchy
- **Display** (800, clamp(2.5rem, 5.4vw, 4.1rem), 1.02, -0.028em): the hero headline only. Drops to 2.3rem under 560px.
- **Headline** (800, clamp(1.7rem, 3.4vw, 2.5rem), 1.1, -0.02em): section titles, each sitting on its station circle.
- **Title** (800, 1.2rem, -0.01em): step names in the design stations list; station names on the map are 800 at 19px.
- **Body** (400, 1.0625rem, 1.6): paragraphs, capped at 38rem. Lede is 1.1 to 1.3rem at 1.5, capped at 28rem.
- **Label** (700, 0.82rem, +0.04em, uppercase): title bars of tickets and the status board header row only. It names a container; it is not placed above headings.
- **Code** (400, 0.9rem, 1.6, JetBrains Mono): terminal and Python tickets; inline code at 0.9em on Code Chip.

### Named Rules
**The Sign Weight Rule.** Anything that names a place (headline, station, step title, wordmark) is Archivo 800. Reading text is 400. There is no middle weight for headings.

## Layout

A single column of stops sits right of a rail. The hero is a two-column grid (about 0.8fr copy to 1.45fr map, gap clamp(1.5rem, 4vw, 4rem)), vertically centred, minimum height min(46rem, 100svh minus 5rem). Below it, `.stops` pads the left by gutter plus rail (clamp(3.25rem, 7vw, 6rem)) and the vertical line runs in that gutter, centred on the rail. Each stop is capped at 64rem, text at 38rem, tickets at 46rem; stops are separated by clamp(4rem, 8vw, 6.5rem). Side gutter is clamp(1.25rem, 4vw, 3.5rem).

Responsive: at 1000px and below the hero stacks (copy, then a map capped at 34rem). At 860px the evidence table collapses to stacked rows with the header visually hidden. At 560px the header stacks, the headline falls to 2.3rem and station circles shrink to 24px. Reduced motion removes the marker pulse, button transform and smooth scroll.

### Named Rules
**The One Line Rule.** Section structure is carried by one vertical line and its stations. Do not add side-by-side feature grids.

## Elevation & Depth

Flat by construction. There are no box-shadows, gradients or blurs anywhere. Hierarchy comes from 2px ink borders, ink title bars, and fill inversion (white to ink on hover or on an active station). The only layering is a station circle sitting over its line.

### Named Rules
**The Flat Signage Rule.** Surfaces never lift. If something needs emphasis, give it an ink rim or invert its fill.

## Shapes

Two families. Route geometry: 14px lines, round caps and joins, circular stations (rim 5px, hub 6px, section circles 30px with a 6px rim, terminus 40px with an ink core). Interface geometry: square boxes with 2px ink borders and 0 radius, the primary button at 2px radius, and the status chip as a pill (999px, 2px border). The Catch route is a dotted ink line (round dots, 22 unit spacing) and the Limits section line is a dotted 14px ink border, so "off the main service" always reads as dotted.

## Components

### Buttons
- **Shape:** slightly squared (2px radius).
- **Primary (Ride the demo):** Ink fill, Paper text, Archivo 700 at 1.05rem, padding 1.1rem 1.75rem.
- **Hover / Focus:** fill shifts to Main Line Blue over 0.2s on an expo-out curve (cubic-bezier(0.16, 1, 0.3, 1)); active nudges 1px down. Focus is a 3px Main Line Blue outline with 3px offset. While the replay plays the button turns Muted Ink with a progress cursor and `aria-disabled`.
- **Quiet link:** 700 weight inline link beside the button, underline 2px at 0.22em offset.
- **Exit link:** outlined 2px ink box, 1rem 1.6rem padding, inverts to ink fill on hover.

### Status Chip
Pill with a 2px border and a leading circle icon. Ready is ink, running is Main Line Blue, done is Service Green; label text always changes with the state.

### Tickets (code)
White box, 2px ink border, ink title bar in the Label style, mono code at 0.9rem with horizontal scroll, never wrapped.

### Status Board (evidence)
White table, 2px ink border and 2px ink row rules, ink header row in the Label style, row names at 800 with a line-colored dot (ink-rimmed circle), tabular numerals, figures bold, detail in Muted Ink. Collapses to stacked rows under 860px.

### Notices
A white ruled list, 2px ink border, 2px ink dividers, a bold lead phrase per row.

### Navigation
Header row: wordmark (an inline two-station line glyph plus Archivo 800 at 1.2rem) left, nav right at 600 weight. Links are unadorned; hover draws a 3px Main Line Blue bottom border. Wraps and stacks on mobile.

### Signature: The Line Map
An SVG route diagram at full hero scale. Stations are white circles with ink rims; labels are Archivo 800 at 19px with a mono kind line at 14.5px beneath. States: ready is white, active is ink fill with white core, done is green with a white check, failed is red with a white cross. A circular marker travels the route (ink on trunk, amber on a branch) with a pulse ring. The caption states it is a recorded run, and a collapsed event log lists the same recorded events as a mono table.

### Signature: Stops
Each section heading carries a 30px white circle with a 6px ink rim on the vertical line, which is colored per section (blue, violet, amber, then dotted ink for Limits). The final stop ends the line with a 40px circle with an ink core and no line below.

## Do's and Don'ts

### Do:
- **Do** keep the ground at Paper (#fbfbf9) and text at Ink (#111111); keep Muted Ink (#4b4b47) for secondary text.
- **Do** pair every state color with an icon or label (check on green, cross on red).
- **Do** use 2px ink borders for boxes and 14px round-capped lines for routes.
- **Do** keep Archivo 800 for place-naming text and JetBrains Mono for code and data only.
- **Do** put new sections on the vertical line as a stop with a station circle.
- **Do** keep focus visible as the 3px Main Line Blue outline.

### Don't:
- **Don't** add shadows, gradients, glass or glow; the page is flat signage.
- **Don't** use route hues (blue, violet, amber) as button fills or decorative backgrounds.
- **Don't** build rows of feature cards or grids of rounded tiles.
- **Don't** add a second filled button; only the replay action is ink-filled.
- **Don't** show status by hue alone.
- **Don't** extend the uppercase Label style into a small caption above headings; it belongs to container title bars.

## Not canonized

The inline `style="--c:..."` dot colors in the evidence table and the hard-coded `#fff` and `#fbfbf9` in the wordmark SVG repeat token values instead of referencing them; treat the tokens above as the source, not those literals.

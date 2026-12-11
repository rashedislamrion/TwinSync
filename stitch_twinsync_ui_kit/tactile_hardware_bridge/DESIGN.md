---
name: Tactile Hardware Bridge
colors:
  surface: '#fbf8ff'
  surface-dim: '#dad9e3'
  surface-bright: '#fbf8ff'
  surface-container-lowest: '#ffffff'
  surface-container-low: '#f4f2fd'
  surface-container: '#eeedf7'
  surface-container-high: '#e8e7f1'
  surface-container-highest: '#e3e1ec'
  on-surface: '#1a1b22'
  on-surface-variant: '#47464b'
  inverse-surface: '#2f3038'
  inverse-on-surface: '#f1effa'
  outline: '#77767b'
  outline-variant: '#c8c5cb'
  surface-tint: '#5f5e61'
  primary: '#000000'
  on-primary: '#ffffff'
  primary-container: '#1b1b1e'
  on-primary-container: '#858387'
  inverse-primary: '#c8c5ca'
  secondary: '#b02f00'
  on-secondary: '#ffffff'
  secondary-container: '#ff5722'
  on-secondary-container: '#541100'
  tertiary: '#000000'
  on-tertiary: '#ffffff'
  tertiary-container: '#002109'
  on-tertiary-container: '#009842'
  error: '#ba1a1a'
  on-error: '#ffffff'
  error-container: '#ffdad6'
  on-error-container: '#93000a'
  primary-fixed: '#e4e1e6'
  primary-fixed-dim: '#c8c5ca'
  on-primary-fixed: '#1b1b1e'
  on-primary-fixed-variant: '#47464a'
  secondary-fixed: '#ffdbd1'
  secondary-fixed-dim: '#ffb5a0'
  on-secondary-fixed: '#3b0900'
  on-secondary-fixed-variant: '#862200'
  tertiary-fixed: '#7ffc97'
  tertiary-fixed-dim: '#62df7d'
  on-tertiary-fixed: '#002109'
  on-tertiary-fixed-variant: '#005320'
  background: '#fbf8ff'
  on-background: '#1a1b22'
  surface-variant: '#e3e1ec'
typography:
  headline-lg:
    fontFamily: Inter
    fontSize: 30px
    fontWeight: '600'
    lineHeight: 36px
    letterSpacing: -0.02em
  headline-md:
    fontFamily: Inter
    fontSize: 22px
    fontWeight: '600'
    lineHeight: 28px
    letterSpacing: -0.02em
  headline-sm:
    fontFamily: Inter
    fontSize: 18px
    fontWeight: '600'
    lineHeight: 24px
    letterSpacing: -0.015em
  body-lg:
    fontFamily: Inter
    fontSize: 15px
    fontWeight: '400'
    lineHeight: 22px
    letterSpacing: -0.01em
  body-md:
    fontFamily: Inter
    fontSize: 13px
    fontWeight: '400'
    lineHeight: 18px
    letterSpacing: 0em
  label-mono-lg:
    fontFamily: JetBrains Mono
    fontSize: 12px
    fontWeight: '500'
    lineHeight: 16px
    letterSpacing: 0.04em
  label-mono-md:
    fontFamily: JetBrains Mono
    fontSize: 11px
    fontWeight: '500'
    lineHeight: 14px
    letterSpacing: 0.05em
  label-mono-sm:
    fontFamily: JetBrains Mono
    fontSize: 10px
    fontWeight: '600'
    lineHeight: 12px
    letterSpacing: 0.06em
  button-text:
    fontFamily: Inter
    fontSize: 14px
    fontWeight: '500'
    lineHeight: 18px
    letterSpacing: -0.01em
rounded:
  sm: 0.25rem
  DEFAULT: 0.5rem
  md: 0.75rem
  lg: 1rem
  xl: 1.5rem
  full: 9999px
spacing:
  gutter: 1rem
  margin: 1rem
  space-xs: 0.25rem
  space-sm: 0.5rem
  space-md: 0.75rem
  space-lg: 1rem
  space-xl: 1.5rem
---

## Brand & Style
The design system establishes an unslopped, tactile industrial minimalist interface designed for pocket-to-hand companion synchronization. Drawing direct philosophical cues from industrial product design (Teenage Engineering), precision dot-matrix telemetry (Nothing OS), and disciplined operating system ergonomics (Apple HIG), the visual tone communicates mechanical honesty, high-bandwidth utility, and surgical clarity.

The target user expects a zero-latency hardware bridge: no decorative gradient wash, no artificial drop shadows, no glassmorphic blurs, and no frivolous ornamentation. Every element communicates active state, transmission rates, encryption validation, or direct physical control.

### Design Movement & Core Principles
- **Tactile Industrial Minimalism:** The UI mimics anodized aluminum plates, precision stamped chassis components, and calibrated optical readouts. Interaction states invoke precise mechanical switches and tactile detents.
- **Instrument-Grade Information Hierarchy:** Telemetry metrics and cryptographic statuses utilize high-density monospaced micro-labels, providing immediate physical telemetry legibility against crisp structural cards.
- **Signal Sparsity:** Vibrant color is banished from background flourishes and strictly conserved as optical indicators—communicating critical live telemetry, hardware link integrity, and signal capture.

## Colors
The color architecture strictly enforces a light, high-visibility hardware palette. Contrast is structural rather than decorative.

### Palette Assignment & Rules
- **Canvas Base (`#F4F4F6`):** The primary physical substrate. Represents the cast frame of the hardware bridge.
- **Surface / Card Background (`#FFFFFF`):** High-purity white used for planar modules and interactive islands.
- **Border Subtle (`#E4E4E7`):** Hairline precision divider (1px) applied systematically to all cards, chips, and segment dividers.
- **Segmented Track (`#EBEBEF`):** Recessed mechanical track color for segmented controls, toggle tracks, and sunken telemetry wells.
- **Text Primary (`#18181B`):** Near-black high-carbon ink for definitive legibility on primary data points, headlines, and control labels.
- **Text Secondary (`#71717A`):** Neutral zinc tone reserved for unit indicators, peripheral IDs, and inactive hardware meta.
- **Accent Signal (`#FF5722`):** Hyper-focused international orange. Strictly reserved for active states: active wireless handshake dots, live capture feeds, audio transmission waveforms, and critical intervention prompts. Never use this for decorative fills.
- **Status Secure (`#16A34A`):** Industrial status emerald. Dedicated solely to verified hardware links, end-to-end cryptographic handshake badges, and battery charge thresholds.

## Typography
Typography is split into two operational functional tiers:
1. **Geometric System Interface (`Inter`):** Handles headings, core reading text, and primary button labels. Rendered with tight negative tracking (`-0.02em` to `-0.01em`) to maintain an engineered, compact aesthetic reminiscent of Swiss industrial signage.
2. **Machine Telemetry (`JetBrains Mono`):** Applied to telemetry values, transfer protocols, MAC addresses, status codes, encrypted tags, and technical specs. Always set in uppercase with positive letter-spacing (`0.04em` to `0.06em`) at 10px–12px sizing to mimic LCD micro-displays and printed PCB silkscreens.

## Layout & Spacing
The layout model employs a strict, uniform mobile Bento Grid built on a 16px (`1rem`) foundation.

### Grid & Density Rules
- **Canvas Edge Margins:** Exactly 16px (`1rem`) on portable hand-held devices, ensuring flush alignment with physical device bezels.
- **Grid Gutters:** Exactly 16px (`1rem`) uniform horizontal and vertical spacing across all modular modules. Cards align seamlessly on 1-column or 2-column bento modules.
- **Component Padding:** Standard interior padding within cards is 16px (`space-lg`), reducing to 12px (`space-md`) for compact telemetry tiles.
- **Zero Drift:** Nested elements follow an exact 4px sub-grid rhythm (4px, 8px, 12px, 16px, 24px) for micro-alignments, maintaining rigorous visual discipline.

## Elevation & Depth
This design system strictly forbids drop shadows, ambient blur layers, and translucent glassmorphism. Visual depth is articulated purely through mechanical planar stacking and hairline borders.

### Depth Rules
- **Flat 2D Architecture:** No element casts a diffuse shadow. Elevation is binary: either an element sits flush on the canvas, or it is a distinct structural card.
- **Hairline Boundary:** Every surface panel (`#FFFFFF`) is delimited by an un-blurred 1px hairline border (`#E4E4E7`).
- **Recessed Depressions:** Toggles, track fields, and slider grooves utilize a sunken flat background (`#EBEBEF`) with no inner shadow, mirroring machined recesses on an equipment housing.
- **High-Contrast Layering:** Modal overlays or floating action controls are distinguished by full-bleed structural boundaries and solid high-contrast dark fills rather than blurred scrims.

## Shapes
The design system balances structural industrial containment with high-ergonomic tactile controls:
- **Cards & Enclosures:** Precision fixed 18px corner radius. This custom geometric curve creates an engineered pebble envelope that matches modern handheld hardware screens.
- **Buttons, Badges, and Chips:** Full pill radius (`9999px`). All actionable touch targets feel naturally cast, offering a soft mechanical counterpoint to the structured rectangular bento grid.
- **Sub-Component Insets:** Internal wells (such as status track indicators or segmented switches) use a scaled-down 10px or 12px radius to preserve concentric visual harmony with the outer 18px chassis.

## Components

### Buttons
- **Primary Button:** Full pill shape (`rounded-full`), `#18181B` fill with solid `#FFFFFF` typography (`button-text`). Minimum height 48px, horizontal padding 24px. Active state: `#27272A` mechanical depress without layout shift.
- **Secondary / Utility Button:** Full pill shape, `#FFFFFF` surface with 1px `#E4E4E7` border and `#18181B` text. Active state: `#EBEBEF`.
- **Signal Action Button:** Full pill shape, `#FF5722` fill with `#FFFFFF` text. Restricted exclusively to critical hardware actions (e.g., "PAIR DEVICE", "KILL STREAM").

### Status Chips & Badges
- **Telemetry Micro-Badge:** Pill container, height 20px–22px, padding 2px 8px. Background `#EBEBEF` with 1px `#E4E4E7` border. Typography set to `label-mono-sm` in `#18181B` or `#71717A`.
- **Encrypted / Secure Badge:** Pill container, `#16A34A` background at 10% tint, solid `#16A34A` text (`label-mono-sm`), paired with a 6px solid `#16A34A` static dot indicator. Text reads uppercase: `AES-256 / GRANTED`.
- **Live Optical Indicator:** 6px circular dot filled with `#FF5722`, pulsing via clean opacity animation (100% to 30%) with no blur halo.

### Segmented Controls
- Machined recessed track (`#EBEBEF`) with 12px radius, 4px internal padding.
- Active segment: crisp white card pill (`#FFFFFF`) with 1px hairline border (`#E4E4E7`) and `#18181B` weight-medium text. Zero shadows.
- Inactive segment: transparent background, `#71717A` label.

### Cards & Bento Modules
- Structural container with an exact 18px corner radius, `#FFFFFF` fill, and a crisp 1px border in `#E4E4E7`.
- Padding: strictly 16px. Internal layout arranges technical uppercase metadata (`label-mono-sm`) at the top, primary status readouts in the center, and action switches flush at the bottom.

### Inputs & Sliders
- **Text Inputs:** Recessed `#FFFFFF` surface, 1px `#E4E4E7` border, 12px radius, height 44px, padding 12px. Focus state: crisp 1px `#18181B` border.
- **Tactile Sliders:** Flat track height 6px, `#EBEBEF` background, filled region in `#18181B` (or `#FF5722` for live gain/volume). Draggable thumb is a crisp 20px circular pill `#18181B` with an inset 1px `#FFFFFF` ring.

### List Items & Dividers
- Separated by 1px solid hairline borders (`#E4E4E7`).
- Key-value pairs utilize `body-md` for labels on the left and `label-mono-md` in `#18181B` for numerical readouts on the right.
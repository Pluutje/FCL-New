# FCLvNext stage map (draft for review)

Goal: when a case in the CSV must be fixed, the fix stays inside ONE stage, and the effect is easy to see and predict.
`top_cut_layer` in the CSV must point straight to the stage that owns the layer.

This is a map only. No code is moved yet. Order matters: the stages run in this order and the order is part of the
behavior. Every move is checked by the golden test (`FclSimGoldenTest`, 0 differences).

Words:

- **Proposer**: a rule that can RAISE the dose (or sets it first).
- **Limiter**: a rule that can only LOWER the dose (brake, cap, hold, gate).
- Layer: a name used in `doseCutTrace.mark(...)`. The CSV shows only limiter layers. Proposers are not logged yet.

## Stages, in running order

| # | Stage | What it does | Layers it owns | Kind |
|---|-------|--------------|----------------|------|
| 0 | Signals | config, context, meal signal, episode tracking, peak estimate, trend, down-trend gate update | none | reads only (trackMealEpisode is already a function) |
| 1 | Base dose and IOB brake | energy to insulin, decision, IOB brake, access level | IOB_STEP_BRAKE, RISING_IOB_CAP, ACCESS_LEVEL | proposer then limiters |
| 2 | Early corrections | micro-correction hold, sensor blip, micro ramp, pre-meal floor, trajectory damping, early floor | HOLD_CORRECTIONS, SENSOR_BLIP, MICRO_RAMP, PRE_MEAL_FLOOR, TRAJECTORY_HARD_BLOCK, TRAJECTORY_DAMPING, EARLY_FLOOR | mixed (floors raise, the rest lower) |
| 3 | Persist and early confirm | persistent correction loop, early confirm impulse, max SMB cap | PERSIST, EARLY_CONFIRM, MAX_SMB_CAP | mixed |
| 4 | Meal commit | commit size, watching frontload, anti-drip, peak suppression, commit caps (decay anchor, peak cap, cover brake) | WATCHING_FRONTLOAD, SMALL_CORRECTION_COOLDOWN, PEAK_SUPPRESSION, COMMIT_DECAY_ANCHOR_CAPS, COMMIT_PEAK_CAP, COMMIT_COVER_BRAKE, COMMIT_* | mixed, the biggest stage (about 1700 lines) |
| 5 | Overrides and presets (request) | temp override, temp target to dose, preset portion request | TEMP_OVERRIDE, TEMP_TARGET_DOSE | proposer |
| 6 | Hypo, reserve, peak lockout | hypo protection (first check), reserve stash, pre-reserve split, final hypo check, postpeak lockout, top guard | HYPO_PROTECTION, RESERVE_STASH, PRE_RESERVE_SPLIT, POSTPEAK_LOCKOUT, TOP_GUARD | limiters |
| 7 | Payback and extras | new-meal payback, flat-slow extra | NEWMEAL_PAYBACK, FLAT_SLOW_EXTRA | payback lowers, extra raises |
| 8 | Post-hypo rebound brakes | post-hypo brake, rebound brake, auto-disarm | POST_HYPO_BRAKE, REBOUND_BRAKE | limiters |
| 9 | Late and peak guards | late bolus block, burst cap, taper clamp, night plateau, post-commit ceiling | LATE_BOLUS_BLOCK, BURST_CAP, TAPER_CLAMP, NIGHT_PLATEAU, POST_COMMIT_CEILING | limiters |
| 10 | Early frontload and rebound buffer | early dose at confirmed rise, recovery buffer after near-hypo | EARLY_FRONTLOAD, REBOUND_BUFFER | raiser and limiter |
| 11 | IOB caps and afterload | IOB hard cap, peak approach taper, afterload guard (function), sustained-rise and shortfall top-ups (function) | IOB_HARD_CAP, PEAK_APPROACH_TAPER, AFTERLOAD_GUARD | limiters, then raisers |
| 12 | Final safety gates | down-trend final gate, absolute safety cap, frozen BG guard, restart block | DOWNTREND_GATE, DOWNTREND_SOFT_HOLD, DOWNTREND_PASS_END, ABSOLUTE_SAFETY_CAP, FROZEN_BG, RESTART_BLOCK | limiters (the last line of defence) |
| 13 | Preset settlement, delivery, logging | settle the preset portion (function), execute delivery, CSV and status | none | no dose change |

## Status of the move

Moved into their own functions, each checked by the golden test (7961 cycles, 0 differences): stage 0 (episode tracking
only), 1 (`computeBaseDose`), 2 (`applyEarlyCorrections`), 3 (`applyPersistAndMaxSmbCap`), 4a (`applyWatchingFrontloadAndCommitGates`), 4 (`applyMealCommit`, the commit engine, one
function for now, not yet split in 4b/4c), 5 (`applyTempOverride`), 6 (`applyHypoAndReserve`,
`applyHypoLockoutAndTopGuard`), 7 (`applyPaybackAndFlatHighExtra`), 8 (`applyPostHypoRebound`), 9
(`applyLateAndPeakGuards`), 10 (`applyEarlyFrontloadAndReboundBuffer`), 11 (`applyIobHardCap`,
`applyAfterloadGuard`, `applySustainedRiseAndShortfall`), 12 (`applyFinalSafetyGates`), 13
(`settleTempOverridePortion`, `logCycleDiagnostics`).

Also moved: the CSV logging at the end (`writeCycleLog`).

Still inside `getAdvice`: the rest of stage 0 (signals, peak, trend, down-trend gate) and the long-slope safety block.
That block has an early `return`, so it needs a nullable result before it can move. `applyMealCommit` is still one big
function (4b/4c not split).

## Things to decide before code moves

1. **The peak brake is split over three places.** PEAK_SUPPRESSION (stage 4), POSTPEAK_LOCKOUT (stage 6) and
   PEAK_APPROACH_TAPER (stage 11) all come from one calculation (`computePeakBrake`). The order must stay, so the
   proposal is one `PeakBrake` module with three entry functions called from those three places. A peak problem
   in the CSV then always leads to one module.
2. **HYPO_PROTECTION runs twice** (first check, final check in stage 6, with RESERVE_STASH in between). Proposal:
   keep both runs but in one hypo module with two entry functions. Do not merge the runs: the reserve logic between
   them depends on the first result.
3. **Raisers sit between limiters.** PRE_MEAL_FLOOR, EARLY_FLOOR, FLAT_SLOW_EXTRA, EARLY_FRONTLOAD and the late
   top-ups raise the dose after earlier brakes. Some of that is deliberate ("so the extra dose still meets later
   guards"). Proposal: do not reorder. Only mark them in the trace.
4. **Log raises too.** `doseCutTrace` only counts cuts. Proposal: a second, log-only trace for raises
   (`top_raise_layer`, `total_raise_u`). Then every dose change in the CSV has a name. No dosing change.
5. **Stage 4 is too big for one stage.** Proposal: sub-stages 4a (commit size), 4b (commit caps), 4c (anti-drip and
   peak suppression). To be split after stages 5 to 13 are moved.
6. **Weak coupling found by the audit** (TRAJECTORY_DAMPING makes a dose small, then SMALL_CORRECTION_COOLDOWN
   zeroes it). It stays as it is. It is a candidate for a simulator experiment after the split, not part of it.

## Rules for every stage function

- Reads the signals, does not change them.
- Changes only the dose and its own state (and the portion request values, until they have a holder).
- A limiter must never return more than it got. This will be tested on all logged cycles.
- Every trace layer belongs to exactly one stage.
- Moved without any change in behavior. Proof: golden test, 0 differences.

package app.aaps.plugins.aps.openAPSFCL.vnext.analyzer.advisor

// ══════════════════════════════════════════════════════════════════════════
// S/T/V model
//
// Drie continue parameters in percentages:
//   S — Sterkte      (80–125%, stap ±5%)
//   T — Timing       (80–120%, stap ±5%)
//   V — Volhoudendheid (70–130%, stap ±5%)
//
// N (nacht-factor) hoort hier niet bij — dat is een persoonlijke kalibratie.
// ══════════════════════════════════════════════════════════════════════════

// Huidige S/T/V waarden (percentages, rechtstreeks uit CSV)
data class StvState(
    val sterkte: Int = 100,         // 80–125
    val timing: Int = 100,          // 80–120
    val volhoudendheid: Int = 100   // 70–130
)

typealias FclAxisState = StvState

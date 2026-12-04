package org.tucsoncommunity.kokoho.sim

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Permanent Compile/Test-Time Architecture Guardrail: Dumb-UI Presentation Boundary.
 *
 * Hard-fails `:app:testFossDebugUnitTest` if `RfMap.kt` ever re-introduces synchronous SQLite
 * ledger lookups, direct DB/witness store access, policy re-evaluation, `@Synchronized` catalog
 * loads, or unbounded Chaikin 4x vertex inflation on the Android main UI thread.
 *
 * All track filtering, ledger joins, witness confirmation checks, caution policy gates, and
 * Douglas-Peucker vertex decimation MUST live off-main in `MapTrackProjector` (`Dispatchers.Default`).
 */
class UiDumbPresentationGuardrailTest {

    private fun locateSourceFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app/$relativePath"),
            File("../app/$relativePath")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate source file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun rfMapContainsZeroDirectSqliteLedgerWitnessPolicyOrChaikinCalls() {
        val rfMapFile = locateSourceFile("src/main/java/org/tucsoncommunity/kokoho/ui/RfMap.kt")
        val lines = rfMapFile.readLines(Charsets.UTF_8)

        val forbiddenTokens = listOf(
            "KokohoEntityLedger",
            "KokohoDatabaseV2",
            "SQLiteDatabase",
            "KokohoWitnessStore",
            "ensureLoaded(",
            "hasApprovedWitnessReport",
            "isThreatConfirmedForMap",
            "isRemoteTrackAllowedOnMapByCautionPolicy",
            "findThreatByUuid(",
            "chaikinSmooth("
        )

        val violations = ArrayList<String>()
        for ((idx, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
            for (token in forbiddenTokens) {
                if (rawLine.contains(token)) {
                    violations += "RfMap.kt:${idx + 1} references forbidden non-dumb token '$token': $trimmed"
                }
            }
        }

        assertTrue(
            "Dumb-UI guardrail violation(s) in RfMap.kt (move all I/O, policy & decimation to MapTrackProjector on Dispatchers.Default):\n" +
                violations.joinToString("\n"),
            violations.isEmpty()
        )
    }
}

package io.github.inryeokoffice.configcontract.deployment.compose

import io.github.inryeokoffice.configcontract.deployment.DeploymentInputException
import io.github.inryeokoffice.configcontract.deployment.DeploymentSource
import io.github.inryeokoffice.configcontract.deployment.dotenv.DotenvExampleAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Executable observations for issue #72. This is not a production env_file parser. */
class ComposeEnvFileSemanticsSpikeTest {
    @Test
    fun `ordered assignments retain the effective source without ambient lookup`() {
        val first = declarations("first.env.txt", fixture("first.env.txt"), allowBare = true)
        val second = declarations("second.env.txt", fixture("second.env.txt"), allowBare = true)
        assertEquals(Declaration("CC_SPIKE_DUP", Presence.PRESENT, "first.env.txt", 2), first.first())
        val inline =
            listOf(
                Declaration("CC_SPIKE_INLINE", Presence.PRESENT, "compose.yml", 8),
                Declaration("CC_SPIKE_EMPTY_INLINE", Presence.PRESENT, "compose.yml", 9),
                Declaration("CC_SPIKE_UNSET", Presence.UNSET, "compose.yml", 10),
            )

        // Compose v2.40.2 config resolves later assignments and inline environment in this order.
        // Without ambient values, a bare env-file entry does not erase an earlier assignment.
        val effective = linkedMapOf<String, Declaration>()
        for (entry in first + second) {
            if (entry.presence == Presence.PRESENT) effective[entry.key] = entry
        }
        for (entry in inline) effective[entry.key] = entry

        assertEquals(Declaration("CC_SPIKE_DUP", Presence.PRESENT, "second.env.txt", 1), effective["CC_SPIKE_DUP"])
        assertEquals(Declaration("CC_SPIKE_EMPTY", Presence.PRESENT, "first.env.txt", 3), effective["CC_SPIKE_EMPTY"])
        assertEquals(Declaration("CC_SPIKE_REMOVED", Presence.PRESENT, "first.env.txt", 8), effective["CC_SPIKE_REMOVED"])
        assertEquals(inline[0], effective["CC_SPIKE_INLINE"])
        assertEquals(inline[1], effective["CC_SPIKE_EMPTY_INLINE"])
        assertEquals(inline[2], effective["CC_SPIKE_UNSET"])
        assertFalse(effective.containsKey("CC_SPIKE_BARE"))
        assertFalse(effective.filterValues { it.presence == Presence.PRESENT }.containsKey("CC_SPIKE_UNSET"))
    }

    @Test
    fun `Compose env-file grammar must not reuse the dotenv example adapter`() {
        val source = DeploymentSource("first.env.txt", fixture("first.env.txt"))
        val dotenvFailure =
            assertThrows(DeploymentInputException::class.java) { DotenvExampleAdapter.read(source) }
        assertTrue(dotenvFailure.problems.any { it.message.startsWith("Duplicate key") })
        assertTrue(dotenvFailure.problems.any { it.message == "Missing '=' between key and value" })

        val composeFailure =
            assertThrows(DeploymentInputException::class.java) {
                ComposeAdapter.read(DeploymentSource("compose.yml", fixture("compose.yml")))
            }
        assertTrue(composeFailure.problems.any { it.message == "Docker Compose construct 'env_file' is not supported" })
    }

    @Test
    fun `the candidate assignment subset rejects ambiguous Compose forms explicitly`() {
        val rejected =
            listOf(
                "CC_SPIKE_BARE",
                "CC_SPIKE_COLON: value",
                "CC_SPIKE_QUOTED='value'",
                "CC_SPIKE_INTERPOLATED=\${HOST}",
                "CC_SPIKE_ESCAPE=back\\slash",
                "export CC_SPIKE_KEY=value",
            )
        for (line in rejected) {
            val failure =
                assertThrows(SpikeInputException::class.java, { declarations("input.txt", "$line\n", allowBare = false) }, line)
            assertEquals("input.txt: line 1: Unsupported env-file declaration", failure.message)
        }
        assertEquals(
            listOf(Declaration("CC_SPIKE_EMPTY", Presence.PRESENT, "input.txt", 1)),
            declarations("input.txt", "CC_SPIKE_EMPTY=\n", allowBare = false),
        )
    }

    @Test
    fun `synthetic values and source lines stay out of results and failure stacktraces`() {
        val sentinel = "SYNTHETIC_SENTINEL_VALUE_DO_NOT_REPORT_72"
        val syntheticAbsolutePath = "C:\\synthetic-device\\private\\$sentinel"
        val success = declarations("deploy/input.txt", "CC_SPIKE_SAFE=$sentinel\n", allowBare = false)
        assertFalse(success.toString().contains(sentinel))

        val malformedLine = "CC_SPIKE_BAD=\"$syntheticAbsolutePath"
        val failure =
            assertThrows(SpikeInputException::class.java) {
                declarations("deploy/input.txt", "$malformedLine\n", allowBare = false)
            }
        val diagnostic = failure.stackTraceToString()
        assertTrue(diagnostic.contains("deploy/input.txt: line 1: Unsupported env-file declaration"))
        assertFalse(diagnostic.contains(sentinel))
        assertFalse(diagnostic.contains(malformedLine))
        assertFalse(diagnostic.contains(syntheticAbsolutePath))
    }

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/compose/env-file-spike/$name")) {
            "Missing synthetic fixture $name"
        }.use { it.readBytes().toString(Charsets.UTF_8) }

    /** Tiny test-only subset probe: values are checked for shape, then discarded immediately. */
    private fun declarations(
        sourceName: String,
        content: String,
        allowBare: Boolean,
    ): List<Declaration> {
        val byKey = linkedMapOf<String, Declaration>()
        content.lineSequence().forEachIndexed { index, raw ->
            val line = raw.removeSuffix("\r")
            if (line.isBlank() || line.trimStart().startsWith('#')) return@forEachIndexed
            val separator = line.indexOf('=')
            val key = if (separator < 0) line else line.substring(0, separator)
            val value = if (separator < 0) null else line.substring(separator + 1)
            if (!KEY.matches(key) || (value == null && !allowBare) || (value != null && !VALUE.matches(value))) {
                throw SpikeInputException(sourceName, index + 1)
            }
            byKey[key] = Declaration(key, if (value == null) Presence.UNSET else Presence.PRESENT, sourceName, index + 1)
        }
        return byKey.values.toList()
    }

    private data class Declaration(
        val key: String,
        val presence: Presence,
        val source: String,
        val line: Int,
    )

    private enum class Presence { PRESENT, UNSET }

    private class SpikeInputException(
        source: String,
        line: Int,
    ) : RuntimeException("$source: line $line: Unsupported env-file declaration")

    private companion object {
        val KEY = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val VALUE = Regex("[A-Za-z0-9_./:-]*")
    }
}

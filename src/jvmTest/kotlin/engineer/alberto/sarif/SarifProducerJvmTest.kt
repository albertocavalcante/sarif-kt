package engineer.alberto.sarif

import io.github.detekt.sarif4k.*
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SarifProducerJvmTest {
    private val root = URI("file:///checkout/")
    private val tool = ToolComponent(name = "test-linter")
    private val finding = Finding("unused", "src/space #%.kt", "Unused value", Region(startLine = 1, startColumn = 4))

    @Test
    fun `jvm URI overload matches string source root and writes conformance fixtures`() {
        val fromUri = SarifProducer.build(tool, root, listOf(finding))
        val fromString = SarifProducer.build(tool, "file:///checkout/", listOf(finding))
        assertEquals(fromString, fromUri)

        val json = SarifSerializer.toJson(fromUri)
        assertEquals(fromUri, SarifSerializer.fromJson(json))
        Files.createDirectories(Path.of("build/conformance"))
        Files.writeString(Path.of("build/conformance/kotlin.sarif"), json)

        val failed = SarifProducer.build(tool, root, emptyList(), listOf("cannot read input"))
        assertEquals(SarifProducer.build(tool, "file:///checkout/", emptyList(), listOf("cannot read input")), failed)
        Files.writeString(Path.of("build/conformance/kotlin-failed.sarif"), SarifSerializer.toJson(failed))
    }

    @Test
    fun `jvm URI overload rejects non-file relative or query URIs`() {
        val invalid = listOf(
            URI("https://example.com/checkout/"),
            URI("file:relative/"),
            URI("file:///checkout"),
            URI("file:///checkout/?query=1"),
            URI("file:///checkout/#frag"),
        )
        for (uri in invalid) {
            assertFailsWith<IllegalArgumentException>("Expected $uri to be rejected") {
                SarifProducer.build(tool, uri, emptyList())
            }
        }
    }

    @Test
    fun `pure kotlin path escaping matches java net URI across ASCII and Unicode`() {
        for (code in 0x20..0x7E) {
            val ch = code.toChar()
            if (ch == ':' || ch == '/' || ch == '\\') continue
            val input = "src/a${ch}b.kt"
            val expected = URI(null, null, Path.of(input).normalize().toString().replace('\\', '/'), null).toASCIIString()
            val report = SarifProducer.build(tool, root, listOf(finding.copy(path = input)))
            val actual = report.runs.single().results!!.single().locations!!.single().physicalLocation!!.artifactLocation!!.uri
            assertEquals(expected, actual, "Mismatch for char U+${code.toString(16)}")
        }
    }
}

package engineer.alberto.sarif

import io.github.detekt.sarif4k.*
import kotlinx.serialization.json.Json

/** Neutral input; lines and UTF-16 columns are one-based, with exclusive ends. */
data class Finding(
    val ruleId: String,
    val path: String,
    val message: String,
    val region: Region,
    val level: Level = Level.Warning,
)

/**
 * Pure SARIF producer. Rule execution, LSP diagnostics, CodeNarc metadata, file
 * reads and upload policy belong to callers. Full format models come from sarif4k.
 */
object SarifProducer {
    private const val HEX_DIGITS = "0123456789ABCDEF"

    fun build(
        tool: ToolComponent,
        sourceRoot: String,
        findings: List<Finding>,
        failures: List<String> = emptyList(),
    ): SarifSchema210 {
        require(tool.name.isNotBlank()) { "Tool name is required" }
        val normalizedRoot = normalizeSourceRoot(sourceRoot)
        val descriptors = tool.rules.orEmpty()
        require(descriptors.all { it.id.isNotBlank() } && descriptors.map { it.id }.distinct().size == descriptors.size) {
            "Rule IDs must be nonempty and unique"
        }
        val rules = descriptors.associateBy { it.id }.toMutableMap()
        val normalized = findings.map { finding ->
            require(finding.ruleId.isNotBlank() && finding.message.isNotBlank()) { "Finding requires rule ID and message" }
            validate(finding.region)
            if (finding.ruleId !in rules) {
                rules[finding.ruleId] = ReportingDescriptor(id = finding.ruleId)
            }
            finding.copy(path = relativeUri(finding.path))
        }.sortedWith(
            compareBy(
                { it.path },
                { it.region.startLine },
                { it.region.startColumn },
                { it.ruleId },
                { it.message },
                { it.level.value },
                { it.region.endLine },
                { it.region.endColumn },
                { Json.encodeToString(Region.serializer(), it.region) },
            ),
        )
        // Full descriptors can reference one another by index. Keep the caller's
        // catalog order intact and append newly observed IDs deterministically.
        val existingIds = descriptors.map { it.id }.toSet()
        val sortedRules = descriptors + rules.keys.filter { it !in existingIds }.sorted().map { rules.getValue(it) }
        val indexes = sortedRules.mapIndexed { index, rule -> rule.id to index.toLong() }.toMap()
        return SarifSchema210(
            schema = "https://docs.oasis-open.org/sarif/sarif/v2.1.0/errata01/os/schemas/sarif-schema-2.1.0.json",
            version = Version.The210,
            runs = listOf(
                Run(
                    tool = Tool(driver = tool.copy(rules = sortedRules)),
                    columnKind = ColumnKind.Utf16CodeUnits,
                    originalURIBaseIDS = mapOf("%SRCROOT%" to ArtifactLocation(uri = normalizedRoot)),
                    invocations = listOf(
                        Invocation(
                            executionSuccessful = failures.isEmpty(),
                            toolExecutionNotifications = failures.sorted().map {
                                Notification(message = Message(text = it), level = Level.Error)
                            },
                        ),
                    ),
                    results = normalized.map { finding ->
                        Result(
                            ruleID = finding.ruleId,
                            ruleIndex = indexes.getValue(finding.ruleId),
                            level = finding.level,
                            message = Message(text = finding.message),
                            locations = listOf(
                                Location(
                                    physicalLocation = PhysicalLocation(
                                        artifactLocation = ArtifactLocation(uri = finding.path, uriBaseID = "%SRCROOT%"),
                                        region = finding.region,
                                    ),
                                ),
                            ),
                        )
                    },
                ),
            ),
        )
    }

    private fun normalizeSourceRoot(sourceRoot: String): String {
        require(sourceRoot.startsWith("file:")) {
            "Source root must be an absolute file URI ending in /"
        }
        val schemeSpecific = sourceRoot.removePrefix("file:")
        val authority: String?
        val path: String
        if (schemeSpecific.startsWith("//")) {
            val afterSlashes = schemeSpecific.removePrefix("//")
            val slashIndex = afterSlashes.indexOf('/')
            require(slashIndex >= 0) {
                "Source root must be an absolute file URI ending in /"
            }
            authority = afterSlashes.substring(0, slashIndex)
            path = afterSlashes.substring(slashIndex)
        } else {
            authority = null
            path = schemeSpecific
        }
        require(path.startsWith('/') && path.endsWith('/')) {
            "Source root must be an absolute file URI ending in /"
        }
        val encoded = StringBuilder(sourceRoot.length)
        encoded.append("file:")
        if (authority != null) {
            encoded.append("//")
            appendValidatedUriComponent(encoded, authority, allowBrackets = true)
        }
        appendValidatedUriComponent(encoded, path, allowBrackets = false)
        return encoded.toString()
    }

    private fun appendValidatedUriComponent(
        target: StringBuilder,
        component: String,
        allowBrackets: Boolean,
    ) {
        var i = 0
        while (i < component.length) {
            val ch = component[i]
            when {
                ch == '%' -> {
                    require(
                        i + 2 < component.length &&
                            isHexDigit(component[i + 1]) &&
                            isHexDigit(component[i + 2]),
                    ) {
                        "Source root must be an absolute file URI ending in /"
                    }
                    target.append(ch)
                    target.append(component[i + 1])
                    target.append(component[i + 2])
                    i += 3
                }

                ch.code <= 0x7F -> {
                    val allowed = isUnescapedPathByte(ch.code) || (allowBrackets && (ch == '[' || ch == ']'))
                    require(allowed) {
                        "Source root must be an absolute file URI ending in /"
                    }
                    target.append(ch)
                    i += 1
                }

                ch.isHighSurrogate() -> {
                    require(i + 1 < component.length && component[i + 1].isLowSurrogate()) {
                        "Source root must be an absolute file URI ending in /"
                    }
                    appendPercentEncoded(target, component.substring(i, i + 2).encodeToByteArray())
                    i += 2
                }

                ch.isLowSurrogate() -> {
                    throw IllegalArgumentException("Source root must be an absolute file URI ending in /")
                }

                else -> {
                    require(!ch.isWhitespace() && !ch.isISOControl()) {
                        "Source root must be an absolute file URI ending in /"
                    }
                    appendPercentEncoded(target, ch.toString().encodeToByteArray())
                    i += 1
                }
            }
        }
    }

    private fun relativeUri(file: String): String {
        val portable = file.replace('\\', '/')
        require(portable.isNotBlank() && !portable.startsWith('/') && ':' !in portable && '\u0000' !in portable) {
            "Source path must be repository-relative"
        }
        val normalized = normalizeRelativePath(portable)
        return percentEncodePath(normalized)
    }

    private fun normalizeRelativePath(portable: String): String {
        val segments = ArrayList<String>()
        for (segment in portable.split('/')) {
            when (segment) {
                "", "." -> continue
                ".." -> {
                    if (segments.isEmpty()) {
                        throw IllegalArgumentException("Source path escapes the checkout")
                    }
                    segments.removeAt(segments.lastIndex)
                }

                else -> segments.add(segment)
            }
        }
        require(segments.isNotEmpty()) { "Source path escapes the checkout" }
        return segments.joinToString("/")
    }

    private fun percentEncodePath(path: String): String {
        val bytes = path.encodeToByteArray()
        val result = StringBuilder(bytes.size)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            if (isUnescapedPathByte(b)) {
                result.append(b.toChar())
            } else {
                appendPercentByte(result, b)
            }
        }
        return result.toString()
    }

    private fun appendPercentEncoded(target: StringBuilder, bytes: ByteArray) {
        for (raw in bytes) {
            appendPercentByte(target, raw.toInt() and 0xFF)
        }
    }

    private fun appendPercentByte(target: StringBuilder, byte: Int) {
        target.append('%')
        target.append(HEX_DIGITS[byte ushr 4])
        target.append(HEX_DIGITS[byte and 0x0F])
    }

    private fun isHexDigit(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'A'..'F' || ch in 'a'..'f'

    private fun isUnescapedPathByte(byte: Int): Boolean =
        (byte in 'A'.code..'Z'.code) ||
            (byte in 'a'.code..'z'.code) ||
            (byte in '0'.code..'9'.code) ||
            byte == '/'.code ||
            byte == '-'.code ||
            byte == '.'.code ||
            byte == '_'.code ||
            byte == '~'.code ||
            byte == '!'.code ||
            byte == '$'.code ||
            byte == '&'.code ||
            byte == '\''.code ||
            byte == '('.code ||
            byte == ')'.code ||
            byte == '*'.code ||
            byte == '+'.code ||
            byte == ','.code ||
            byte == ';'.code ||
            byte == '='.code ||
            byte == ':'.code ||
            byte == '@'.code

    private fun validate(region: Region) {
        val start = requireNotNull(region.startLine) { "Start line is required" }
        val column = region.startColumn
        val endLine = region.endLine
        val endColumn = region.endColumn
        require(start >= 1 && (column == null || column >= 1)) { "Invalid start position" }
        require(endLine == null || endLine >= start) { "End line precedes start" }
        require(endColumn == null || (endColumn >= 1 && endLine != null && column != null)) {
            "End column requires complete start and end positions"
        }
        require(endLine != start || endColumn == null || column == null || endColumn >= column) {
            "End column precedes start"
        }
    }
}

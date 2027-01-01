package engineer.alberto.sarif

import io.github.detekt.sarif4k.SarifSchema210
import io.github.detekt.sarif4k.ToolComponent
import java.net.URI

/** JVM convenience overload accepting a [java.net.URI] source root. */
fun SarifProducer.build(
    tool: ToolComponent,
    sourceRoot: URI,
    findings: List<Finding>,
    failures: List<String> = emptyList(),
): SarifSchema210 {
    require(
        sourceRoot.scheme == "file" &&
            sourceRoot.isAbsolute &&
            sourceRoot.path != null &&
            sourceRoot.path.startsWith('/') &&
            sourceRoot.path.endsWith('/') &&
            sourceRoot.query == null &&
            sourceRoot.fragment == null,
    ) {
        "Source root must be an absolute file URI ending in /"
    }
    return build(
        tool = tool,
        sourceRoot = sourceRoot.toASCIIString(),
        findings = findings,
        failures = failures,
    )
}

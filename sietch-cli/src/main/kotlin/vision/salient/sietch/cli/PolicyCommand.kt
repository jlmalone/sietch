package vision.salient.sietch.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.options.*
import vision.salient.sietch.core.registry.*
import java.nio.file.Path

class PolicyCommand : CliktCommand(name = "policy", help = "Show or update file policy by SHA-256 without opening the file") {
    private val db by option("--db").required()
    private val sha by option("--sha256").required()
    private val tier by option("--tier", help = "inherit, hot, warm, cold")
    private val value by option("--value", help = "unrated, replaceable, important, precious")

    override fun run() {
        val placement = tier?.let { Placement.valueOf(it.uppercase()) }
        val importance = value?.let { FileValue.valueOf(it.uppercase()) }
        val registry = ContentLocationRegistry(Path.of(db))
        try {
            if (placement != null || importance != null) registry.policies.update(sha, placement, importance)
            echo("${sha.lowercase()}\t${registry.policies.get(sha).columns()}")
        } finally { registry.close() }
    }
}

// Stream a snapshot without reading its source volume or replacing the original.
class PolicyExportCommand : CliktCommand(name = "policy-export", help = "Annotate a Sietch catalog into a new file") {
    private val db by option("--db").required()
    private val catalog by option("--catalog").required()
    private val output by option("--output").required()

    override fun run() {
        val path = Path.of(db)
        require(java.nio.file.Files.isRegularFile(path))
        val registry = ContentLocationRegistry(path)
        try {
            java.nio.file.Files.newBufferedReader(Path.of(catalog)).use { input ->
                val first = requireNotNull(input.readLine())
                val cid = first.startsWith("# Sietch CID catalog:")
                require(cid || first.startsWith("# Sietch catalog:"))
                val offset = if (cid) 4 else 3
                val hex = Regex("[0-9a-fA-F]{64}")
                java.nio.file.Files.newBufferedWriter(Path.of(output), java.nio.file.StandardOpenOption.CREATE_NEW).use { out ->
                    out.appendLine(first)
                    input.forEachLine { line ->
                        when {
                            line.startsWith("# Format:") -> out.appendLine(line.substringBefore("\\ttier") + "\\ttier\\tvalue")
                            line.startsWith("#") || line.isBlank() -> out.appendLine(line)
                            else -> {
                                val parts = line.split('\t')
                                val original = FilePolicy.parse(parts, offset)
                                val hash = parts[offset - 2]
                                val policy = if (hex.matches(hash)) registry.policies.lookup(hash) ?: original else original
                                out.appendLine(parts.take(offset).joinToString("\t") + "\t" + policy.columns())
                            }
                        }
                    }
                }
            }
        } finally { registry.close() }
    }
}

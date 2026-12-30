package vision.salient.sietch.core.registry

import java.sql.Connection

enum class Placement { INHERIT, HOT, WARM, COLD }
enum class FileValue { UNRATED, REPLACEABLE, IMPORTANT, PRECIOUS }

data class FilePolicy(val tier: Placement = Placement.INHERIT, val value: FileValue = FileValue.UNRATED) {
    fun effectiveTier(drive: Placement) = if (tier == Placement.INHERIT) drive else tier
    fun columns() = "$tier\t$value"
    companion object {
        fun parse(parts: List<String>, offset: Int): FilePolicy {
            if (parts.size == offset) return FilePolicy()
            require(parts.size == offset + 2) { "Malformed file policy columns" }
            return FilePolicy(Placement.valueOf(parts[offset]), FileValue.valueOf(parts[offset + 1]))
        }
    }
}

// Independent of location lifetimes. Re-indexing and unregistering replicas preserve owner policy.
class FilePolicies internal constructor(private val db: Connection) {
    init {
        db.createStatement().use { it.execute("""
            CREATE TABLE IF NOT EXISTS file_policy_v1 (
              sha256 TEXT PRIMARY KEY NOT NULL CHECK(length(sha256)=64),
              tier TEXT NOT NULL CHECK(tier IN ('INHERIT','HOT','WARM','COLD')),
              importance TEXT NOT NULL CHECK(importance IN ('UNRATED','REPLACEABLE','IMPORTANT','PRECIOUS')),
              updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
        """) }
    }
    private val hash = Regex("[a-f0-9]{64}")
    private fun key(id: String) = id.lowercase().also { require(hash.matches(it)) { "Expected SHA-256" } }
    fun get(id: String): FilePolicy = lookup(id) ?: FilePolicy()
    fun lookup(id: String): FilePolicy? =
        db.prepareStatement("SELECT tier, importance FROM file_policy_v1 WHERE sha256=?").use { query ->
            query.setString(1, key(id))
            query.executeQuery().use { rows ->
                if (!rows.next()) null
                else FilePolicy(Placement.valueOf(rows.getString(1)), FileValue.valueOf(rows.getString(2)))
            }
        }

    fun update(id: String, tier: Placement?, value: FileValue?) {
        require(tier != null || value != null)
        db.prepareStatement("""
            INSERT INTO file_policy_v1(sha256,tier,importance) VALUES(?,COALESCE(?,'INHERIT'),COALESCE(?,'UNRATED'))
            ON CONFLICT(sha256) DO UPDATE SET tier=COALESCE(?,tier),
                importance=COALESCE(?,importance), updated_at=CURRENT_TIMESTAMP
        """).use {
            it.setString(1, key(id))
            it.setString(2, tier?.name)
            it.setString(3, value?.name)
            it.setString(4, tier?.name)
            it.setString(5, value?.name)
            it.executeUpdate()
        }
    }
}

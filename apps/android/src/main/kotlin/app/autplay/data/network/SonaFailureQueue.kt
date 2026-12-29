package app.autplay.data.network

import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject

internal enum class SonaStage {
    discovery, login, register, complete, refresh, capabilities, devices, pairing, recovery,
    account, sync, stream, vault, search, wave, other,
}

internal enum class SonaFailure { dns, tls, offline, timeout, disconnect, unreachable }

private const val COMPONENT = "(?:0|[1-9][0-9]{0,2})"
internal val sonaVersion = Regex("$COMPONENT[.]$COMPONENT[.]$COMPONENT")

/** Local routing only. Neither this digest nor its inputs are included in the POST. */
internal fun failureOwner(vararg parts: String): String =
    MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

internal data class FailureBatch(val id: String, val json: String)

/** Owned by a single background consumer. A batch is immutable until acknowledged or expired. */
internal class SonaFailureQueue(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() / 60_000L },
) {
    private data class Event(val minute: Long, val version: String, val stage: SonaStage, val reason: SonaFailure)
    private data class Row(val owner: String, val batch: String, val event: Event, val count: Int)

    private val rows = mutableListOf<Row>()
    private val ownerPattern = Regex("[a-f0-9]{64}")

    init {
        val raw = load().orEmpty()
        if (raw.isNotEmpty()) {
            try {
                require(raw.length <= 32_768)
                for (line in raw.lines()) {
                    val fields = line.split('|')
                    require(fields.size == 7 && rows.size < MAX_ROWS && ownerPattern.matches(fields[0]))
                    val id = fields[1]
                    if (id.isNotEmpty()) {
                        val uuid = UUID.fromString(id)
                        require(uuid.toString() == id && uuid.version() == 4 && uuid.variant() == 2)
                    }
                    val event = Event(fields[2].toLong(), fields[3], SonaStage.valueOf(fields[4]), SonaFailure.valueOf(fields[5]))
                    val count = fields[6].toInt()
                    require(sonaVersion.matches(event.version) && count in 1..1000)
                    rows.add(Row(fields[0], id, event, count))
                }
            } catch (_: IllegalArgumentException) {
                rows.clear()
                save("")
            }
            expire()
        }
    }

    private fun persist() = save(rows.joinToString("\n") { row ->
        val event = row.event
        listOf(row.owner, row.batch, event.minute, event.version, event.stage, event.reason, row.count).joinToString("|")
    })

    private fun expire() {
        val minute = now()
        val expired = rows.filter { it.event.minute !in (minute - 10_080)..(minute + 5) }
        if (expired.isEmpty()) return
        // Changing even one row under a previously submitted ID would break idempotency.
        val expiredIds = expired.map { it.batch }.filter { it.isNotEmpty() }.toSet()
        rows.removeAll { it in expired || it.batch in expiredIds }
        persist()
    }

    fun record(owner: String, minute: Long, version: String, stage: SonaStage, reason: SonaFailure) {
        if (!ownerPattern.matches(owner) || !sonaVersion.matches(version)) return
        expire()
        val event = Event(minute, version, stage, reason)
        val index = rows.indexOfFirst { it.owner == owner && it.batch.isEmpty() && it.event == event }
        if (index >= 0) {
            val row = rows[index]
            if (row.count == 1000) return
            rows[index] = row.copy(count = row.count + 1)
        } else {
            if (rows.size >= MAX_ROWS) {
                val oldest = rows.indexOfFirst { it.batch.isEmpty() }
                if (oldest == -1) return
                rows.removeAt(oldest)
            }
            rows.add(Row(owner, "", event, 1))
        }
        persist()
    }

    fun batch(owner: String, beforeLogin: Set<String>): FailureBatch? {
        expire()
        // Claim the whole provisional queue on first login, even if it takes multiple uploads.
        rows.replaceAll { if (it.batch.isEmpty() && it.owner in beforeLogin) it.copy(owner = owner) else it }
        val pending = rows.firstOrNull { it.owner == owner && it.batch.isNotEmpty() }
        val id = pending?.batch ?: UUID.randomUUID().toString()
        if (pending == null) {
            val selected = rows.filter { it.batch.isEmpty() && it.owner == owner }.take(32)
            if (selected.isEmpty()) return null
            selected.forEach { rows.remove(it) }
            for ((event, group) in selected.groupBy { it.event }) {
                rows.add(Row(owner, id, event, group.sumOf { it.count }.coerceAtMost(1000)))
            }
        }
        // Persist the exact batch before I/O, including when a previous save failed.
        persist()
        val json = buildJsonObject {
            put("batch_id", id)
            putJsonArray("events") {
                for (row in rows.filter { it.owner == owner && it.batch == id }) addJsonObject {
                    put("minute", row.event.minute)
                    put("version", row.event.version)
                    put("stage", row.event.stage.name)
                    put("reason", row.event.reason.name)
                    put("count", row.count)
                }
            }
        }.toString()
        return FailureBatch(id, json)
    }

    fun finish(batch: FailureBatch, status: Int) {
        if (status == 204 || status == 400) {
            rows.removeAll { it.batch == batch.id }
            persist()
        }
    }

    val isEmpty: Boolean get() = rows.isEmpty()

    private companion object {
        const val MAX_ROWS = 128
    }
}

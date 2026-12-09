package kirizuku.log

import android.os.Build
import android.os.Process
import java.util.Locale

/** The installed kirizuku's version, which is the server's: they come from one APK. */
public class AppVersion(public val name: String, public val code: Long)

/** What this process knows about itself, read once. */
public class Environment(
    public val pid: Int,
    public val app: AppVersion?,
    public val apiLevel: Int,
    public val abi: String,
    public val device: String,
    public val buildFingerprint: String,
) {
    public companion object {
        @JvmStatic
        public fun current(app: AppVersion?): Environment =
            Environment(
                pid = Process.myPid(),
                app = app,
                apiLevel = Build.VERSION.SDK_INT,
                abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
                device = Build.MODEL.orEmpty(),
                buildFingerprint = Build.FINGERPRINT.orEmpty(),
            )
    }
}

/** A record's moment and links, as the logger saw them when it was written. */
internal class Stamp(
    val id: RecordId,
    val parent: RecordId?,
    val timeMs: Long,
    val uptimeMs: Long,
    val durationMs: Long?,
    val userUnlocked: Boolean?,
)

internal const val SCHEMA_VERSION = 1

/**
 * A record as one JSON line, in the order kirizuku's own records have: `event`, the shared fields, then the event's
 * own. Absent values leave their field out.
 */
internal fun render(environment: Environment, stamp: Stamp, record: ServerRecord): String {
    val line = JsonLine()
    line.string("event", eventOf(record))
    line.number("schema", SCHEMA_VERSION.toLong())
    line.number("id", stamp.id.value)
    line.number("parent_id", stamp.parent?.value)
    line.enum("level", record.level)
    line.number("time_ms", stamp.timeMs)
    line.number("uptime_ms", stamp.uptimeMs)
    line.number("duration_ms", stamp.durationMs)
    line.string("process", "server")
    line.number("pid", environment.pid.toLong())
    line.string("app_version_name", environment.app?.name)
    line.number("app_version_code", environment.app?.code)
    line.number("api_level", environment.apiLevel.toLong())
    line.string("abi", environment.abi)
    line.string("device", environment.device)
    line.string("build_fingerprint", environment.buildFingerprint)
    line.bool("user_unlocked", stamp.userUnlocked)
    fields(line, record)
    return line.build()
}

/** [body] as the spool keeps it: with whether logcat has it. */
internal fun spoolLine(body: String, mirror: Mirror): String =
    body.dropLast(1) + ",\"logcat\":\"" + mirror.name.lowercase(Locale.ROOT) + "\"}"

private fun eventOf(record: ServerRecord): String =
    when (record) {
        is Begun -> "begun"
        is ServerStart -> "server"
        is ServerBinder -> "server_binder"
        is ServerEvent -> "server_event"
        is ServerExit -> "server_exit"
    }

private fun fields(line: JsonLine, record: ServerRecord) =
    when (record) {
        is Begun -> line.enum("work", record.work)
        is ServerStart -> {
            line.string("manager", record.manager)
            line.number("services_wait_ms", record.servicesWaitMs)
            line.number("users", record.users?.toLong())
            line.number("packages", record.packages?.toLong())
            line.bool("listed_while_locked", record.listedWhileLocked)
            line.number("clients_handed", record.clientsHanded?.toLong())
            line.number("clients_not_handed", record.clientsNotHanded?.toLong())
            line.enum("outcome", record.outcome)
            line.string("error", record.error)
        }
        is ServerBinder -> {
            line.string("app", record.app)
            line.number("user", record.user.toLong())
            line.enum("to", record.to)
            line.enum("trigger", record.trigger)
            line.number("attempt", record.attempt.toLong())
            line.enum("result", record.result)
            line.string("error", record.error)
        }
        is ServerEvent -> {
            line.enum("what", record.what)
            line.string("app", record.app)
            line.number("uid", record.uid?.toLong())
            line.number("user", record.user?.toLong())
            line.number("count", record.count?.toLong())
            line.number("exit_code", record.exitCode?.toLong())
            line.string("error", record.error)
        }
        is ServerExit -> {
            line.enum("why", record.why)
            line.string("service", record.service)
            line.strings("frames", record.frames)
            line.string("error", record.error)
        }
    }

/** One JSON object on one line, its fields in the order they are added. */
private class JsonLine {
    private val out = StringBuilder(INITIAL_CAPACITY).append('{')

    fun string(name: String, value: String?) {
        if (value != null) name(name).quoted(value)
    }

    fun number(name: String, value: Long?) {
        if (value != null) name(name).append(value)
    }

    fun bool(name: String, value: Boolean?) {
        if (value != null) name(name).append(value)
    }

    fun enum(name: String, value: Enum<*>) = string(name, value.name.lowercase(Locale.ROOT))

    fun strings(name: String, values: List<String>?) {
        if (values == null) return
        name(name).append('[')
        values.forEachIndexed { index, value ->
            if (index > 0) out.append(',')
            out.quoted(value)
        }
        out.append(']')
    }

    fun build(): String = out.append('}').toString()

    private fun name(name: String): StringBuilder {
        if (out.length > 1) out.append(',')
        return out.quoted(name).append(':')
    }

    private fun StringBuilder.quoted(value: String): StringBuilder {
        append('"')
        value.forEach { char ->
            when {
                char == '"' -> append("\\\"")
                char == '\\' -> append("\\\\")
                char == '\n' -> append("\\n")
                char == '\r' -> append("\\r")
                char == '\t' -> append("\\t")
                char < ' ' -> append("\\u").append(String.format(Locale.ROOT, "%04x", char.code))
                else -> append(char)
            }
        }
        return append('"')
    }

    private companion object {
        const val INITIAL_CAPACITY = 512
    }
}

package cn.evolvefield.onebot.client.connection

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonSyntaxException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** 按轮计数，第一次用基础间隔。先判断上限，避免大数翻倍溢出。 */
internal fun retryDelayMillis(base: Long, max: Long, attempt: Int): Long {
    if (base <= 0 || max <= base) return base
    var wait = base
    repeat(attempt - 1) {
        if (wait >= max - wait) return max
        wait *= 2
    }
    return wait
}

internal class RetryPlan(val waitMillis: Long, val description: String) {
    private val created = System.nanoTime()
    fun remainingMillis(): Long =
        waitMillis - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - created)
}

/** 登录核验和空闲探测使用负数 echo，与 ActionHandler 的非负计数互不冲突。 */
internal class LoginCheck(val account: Long, private val echo: Long) {
    val started = System.nanoTime()
    val request = """{"action":"get_login_info","params":{},"echo":$echo}"""
    private val events = mutableListOf<String>()
    private var bufferedChars = 0

    enum class Result { WAIT, VERIFIED, REJECTED, OVERFLOW }

    fun response(json: JsonObject): Result {
        if (json.scalar("echo") != echo.toString()) return Result.WAIT
        val data = json["data"] as? JsonObject
        val ok = json.scalar("status") == "ok" && json.scalar("retcode") == "0" &&
            data?.scalar("user_id")?.toLongOrNull() == account
        return if (ok) Result.VERIFIED else Result.REJECTED
    }

    // 只从 WebSocket 读取线程访问，核验前不向原 Bot 分发新连接的事件。
    fun receive(message: String): Result {
        val json = try {
            JsonParser.parseString(message) as? JsonObject ?: return Result.WAIT
        } catch (_: JsonSyntaxException) {
            return Result.WAIT
        }
        if (json.has("echo")) return response(json)

        if (json.scalar("self_id")?.toLongOrNull() != account || json.scalar("meta_event_type") == "heartbeat") {
            return Result.WAIT
        }
        if (events.size >= 64 || message.length > 1_048_576 - bufferedChars) return Result.OVERFLOW
        events.add(message)
        bufferedChars += message.length
        return Result.WAIT
    }

    fun replay(deliver: (String) -> Unit) {
        events.forEach(deliver)
        events.clear()
        bufferedChars = 0
    }

    private fun JsonObject.scalar(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
}

internal enum class ConnectionPhase(val label: String) {
    CONNECTING("握手中"), VERIFYING("核验账号中"), ONLINE("已连接"),
    WAITING("等待重连"), RESTING("轮次休息中"), STOPPED("已停止")
}

internal data class ConnectionStatus(
    val phase: ConnectionPhase,
    val account: Long?,
    val reconnects: Long,
    val retryCount: Int,
    val retryTimes: Int,
    val remainingMillis: Long?,
    val heartbeatSeconds: Int,
    val lastSent: Long?,
    val lastReceived: Long?,
    val lastResponse: Long?,
    val lastPong: Long?,
    val lastClose: String?,
    val lastClosedAt: Long?
) {
    fun describe(): String = buildString {
        append("正向 WS · Bot ${account ?: "待登录"} · ${phase.label}")
        append("\n累计重连 $reconnects 次")
        if (remainingMillis != null) {
            append("，本轮 $retryCount/$retryTimes，约 ${remainingMillis.coerceAtLeast(0)} ms 后重试")
        }
        append("\n最近发送 ${time(lastSent)}，接收 ${time(lastReceived)}")
        append("\n最近 OneBot 回执 ${time(lastResponse)}")
        append("\n心跳 ")
        if (heartbeatSeconds <= 0) append("已禁用")
        else append("${heartbeatSeconds}s，最近 Pong ${time(lastPong)}")
        append("\n最近断开 ")
        if (lastClose == null) append("无") else append("${time(lastClosedAt)} $lastClose")
    }

    private fun time(value: Long?) = value?.let {
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
    } ?: "暂无"
}

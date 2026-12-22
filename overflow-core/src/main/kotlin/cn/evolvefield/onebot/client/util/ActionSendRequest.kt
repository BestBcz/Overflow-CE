package cn.evolvefield.onebot.client.util

import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.sdk.util.nullableString
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.java_websocket.WebSocket
import org.slf4j.Logger
import top.mrxiaom.overflow.action.ActionContext

internal class ActionSendRequest(
    private val bot: Bot,
    private val context: ActionContext,
    parent: Job?,
    private val logger: Logger,
    val channel: WebSocket,
    private val requestTimeout: Long,
    private val echo: String,
    private val requireMessageId: Boolean
) {
    private val resp = CompletableDeferred<Result<JsonObject>>(parent)
    @Volatile private var sending = false

    suspend fun send(req: JsonObject): JsonObject {
        try {
            if (!channel.isOpen) throw failure("closed", "连接未就绪，请求未发送")
            val reply = bot.sendMutex.withLock {
                // 只处理本次请求的超时。调用者的超时和取消仍向上传播。
                withTimeoutOrNull(requestTimeout) {
                    if (resp.isCompleted) return@withTimeoutOrNull resp.await()
                    if (!channel.isOpen || bot.channel !== channel) {
                        throw failure("closed", "连接已关闭，请求未发送")
                    }
                    bot.adapter.logGuard.write { logger.debug("[Send][$echo] --> ${context.action}") }
                    val payload = req.toString()
                    sending = true
                    if (!resp.isCompleted) {
                        try {
                            channel.send(payload)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            throw failure("send_error", "WebSocket 写入失败 (${e.javaClass.simpleName})")
                        }
                    }
                    resp.await()
                } ?: throw failure("timeout", "等待回执超时 (${requestTimeout}ms)，发送结果未知")
            }
            return validate(reply.getOrThrow())
        } finally {
            resp.cancel()
        }
    }

    private fun validate(reply: JsonObject): JsonObject {
        val status = reply.nullableString("status")
        val code = reply.nullableString("retcode")?.toIntOrNull()
        bot.adapter.logGuard.write { logger.debug("[Recv][$echo] <-- ${context.action} retcode=$code") }
        if (requireMessageId && status == "async") {
            throw failure("async", "协议端已异步受理，发送结果未知", reply)
        }
        if (status == "failed" || (requireMessageId && code != null && code != 0)) {
            throw failure("rejected", "OneBot 返回失败", reply)
        }
        if (status == null && !context.ignoreStatus) {
            throw failure("invalid_response", "OneBot 回执缺少状态", reply)
        }
        // 原始 action 和旧版 Lagrange 合并转发可返回其他类型的数据。
        if (!requireMessageId) return reply
        if ((status != null && status != "ok") || (reply.has("retcode") && code == null)) {
            throw failure("invalid_response", "OneBot 回执状态异常", reply)
        }
        // Gson 的 Int 转换可能截断越界值。保留合法的负数和数字字符串。
        val data = reply["data"]?.takeIf { it.isJsonObject }?.asJsonObject
        if (data?.nullableString("message_id")?.toIntOrNull() == null) {
            throw failure("invalid_message_id", "回执缺少有效的 message_id，发送结果未知", reply)
        }
        return reply
    }

    private fun failure(kind: String, reason: String, reply: JsonObject = JsonObject()): ActionFailedException {
        val result = reply.deepCopy().apply {
            addProperty("echo", echo.toLong())
            addProperty("status", "failed")
            addProperty("retcode", reply.nullableString("retcode")?.toIntOrNull() ?: -1)
            addProperty("overflow_error", kind)
            if (!has("message")) addProperty("message", reason)
            if (requireMessageId) remove("data")
        }
        return ActionFailedException(context.action, "${bot.appName} v${bot.appVersion}", reason, result)
    }

    fun onCallback(reply: JsonObject): Boolean = sending && resp.complete(Result.success(reply))

    fun disconnected() {
        val error = if (sending) {
            failure("disconnected", "等待回执时断线，发送结果未知")
        } else {
            failure("closed", "连接已关闭，请求未发送")
        }
        resp.complete(Result.failure(error))
    }
}

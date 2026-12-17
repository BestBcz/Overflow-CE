package cn.evolvefield.onebot.client.handler

import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.client.util.ActionFailedException
import cn.evolvefield.onebot.client.util.ActionSendRequest
import cn.evolvefield.onebot.sdk.util.nullableString
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import org.java_websocket.WebSocket
import org.slf4j.Logger
import top.mrxiaom.overflow.action.ActionContext
import top.mrxiaom.overflow.internal.utils.LogFailureGuard
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Description:
 * Author: cnlimiter
 * Date: 2022/9/14 15:05
 * Version: 1.0
 */
internal class ActionHandler(
    private val parent: Job?,
    private val logger: Logger
) {
    val logGuard = LogFailureGuard()
    /**
     * 请求回调数据
     */
    private val apiCallbackMap: MutableMap<String, ActionSendRequest> = ConcurrentHashMap()

    /**
     * 用于标识请求，可以是任何类型的数据，OneBot 将会在调用结果中原样返回
     */
    private val echo = AtomicLong()

    // 只唤醒此连接上的请求。锁由持有者在 withLock 退出时释放，不能从关闭线程强制解锁。
    fun onDisconnect(channel: WebSocket) {
        for ((key, request) in apiCallbackMap) {
            if (request.channel === channel && apiCallbackMap.remove(key, request)) {
                request.disconnected()
            }
        }
    }

    /**
     * 处理响应结果
     *
     * @param respJson 回调结果
     */
    fun onReceiveActionResp(respJson: JsonObject) {
        respJson.nullableString("echo", null)?.also { echo ->
            // 唤醒挂起的协程
            apiCallbackMap.remove(echo)?.onCallback(respJson) ?: run {
                logGuard.write { logger.warn("收到了未知的 action 回应: $respJson") }
            }
        }
    }

    /**
     * @param bot     Session
     * @param context 请求上下文
     * @param params  请求参数
     * @return 请求结果
     */
    suspend fun action(bot: Bot, context: ActionContext, params: JsonObject? = null): JsonObject {
        if (!bot.channel.isOpen) {
            return JsonObject().apply {
                addProperty("status", "failed")
                addProperty("retcode", -1)
                addProperty("message", "WebSocket channel is not opened")
            }
        }
        val action = context.action
        val request = ActionSendRequest(bot, context, parent, logger, bot.channel, timeout)
        val reqJson = generateReqJson(action, params)
        val key = reqJson["echo"].asString
        apiCallbackMap[key] = request
        return try {
            request.send(reqJson)
        } catch (t: Exception) {
            if (t is CancellationException && t !is TimeoutCancellationException) throw t
            val throwExceptions = context.throwExceptions
            if (throwExceptions == true) throw t

            val error = if (t is ActionFailedException) t.message else "[$action] ${t.message}"
            val message = "请求失败: $error。如果你认为这是 Overflow 的问题，请带上 logs/onebot 中的日志来反馈。"
            logGuard.write {
                if (throwExceptions == false) logger.warn(message) else logger.trace(message)
                logger.trace("Stacktrace: ", t)
            }
            if (t is ActionFailedException) t.json
            else JsonObject().apply {
                addProperty("status", "failed")
                addProperty("retcode", -1)
                addProperty("message", t.message ?: "")
            }
        } finally {
            apiCallbackMap.remove(key, request)
        }
    }

    /**
     * 构建主动请求 JSON
     * ```json5
     * // 示例
     * {
     *     "action": "send_private_msg",
     *     "params": {
     *         "user_id": 10001000,
     *         "message": "你好"
     *     },
     *     "echo": 123
     * }
     * ```
     *
     * @param action 请求路径
     * @param params 请求参数
     * @return 请求数据结构，最终结果是未格式化的
     */
    private fun generateReqJson(
        action: String,
        params: JsonObject?,
    ): JsonObject {
        val json = JsonObject()
        json.addProperty("action", action)
        if (params != null) json.add("params", params)
        val echoLong = echo.getAndUpdate { if (it == Long.MAX_VALUE - 1) 0 else it + 1 }
        json.addProperty("echo", echoLong)
        return json
    }

    companion object {
        val timeout by lazy {
            System.getProperty("overflow.timeout")?.toLongOrNull() ?: 10000L
        }
    }
}

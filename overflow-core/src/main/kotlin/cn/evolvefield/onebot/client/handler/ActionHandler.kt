package cn.evolvefield.onebot.client.handler

import cn.evolvefield.onebot.client.core.Bot
import cn.evolvefield.onebot.client.util.ActionFailedException
import cn.evolvefield.onebot.client.util.ActionSendRequest
import cn.evolvefield.onebot.sdk.util.nullableString
import com.google.gson.JsonObject
import kotlinx.coroutines.Job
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
    private val logger: Logger,
    private val requestTimeout: Long = timeout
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

    fun onReceiveActionResp(respJson: JsonObject, source: WebSocket) {
        val key = respJson.nullableString("echo")
        val request = key?.let { apiCallbackMap[it] }
        if (request == null || request.channel !== source || !request.onCallback(respJson)) {
            // 迟到、重复或其他反向连接的回执都不能完成当前请求。
            val id = key?.toLongOrNull() ?: "?"
            logGuard.write { logger.warn("忽略未匹配的 OneBot 回执 (echo=$id)") }
        }
    }

    suspend fun action(
        bot: Bot,
        context: ActionContext,
        params: JsonObject? = null,
        requireMessageId: Boolean = false
    ): JsonObject {
        val reqJson = generateReqJson(context.action, params)
        val key = reqJson["echo"].asString
        val request = ActionSendRequest(bot, context, parent, logger, bot.channel, requestTimeout, key, requireMessageId)
        apiCallbackMap[key] = request
        return try {
            request.send(reqJson)
        } catch (e: ActionFailedException) {
            if (context.throwExceptions == true) throw e
            logGuard.write {
                if (context.throwExceptions == false) logger.warn(e.message) else logger.trace(e.message)
            }
            e.json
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

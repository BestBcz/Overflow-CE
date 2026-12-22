import cn.evolvefield.onebot.client.config.BotConfig
import cn.evolvefield.onebot.client.connection.ConnectionPhase
import cn.evolvefield.onebot.client.connection.WSClient
import cn.evolvefield.onebot.client.handler.ActionHandler
import cn.evolvefield.onebot.client.util.ActionFailedException
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import net.mamoe.mirai.event.events.GroupMessageEvent
import net.mamoe.mirai.event.events.GroupMessagePostSendEvent
import net.mamoe.mirai.utils.BotConfiguration
import org.java_websocket.WebSocket
import org.java_websocket.framing.Framedata
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import top.mrxiaom.overflow.action.ActionContext
import top.mrxiaom.overflow.internal.Config
import top.mrxiaom.overflow.internal.asOnebot
import top.mrxiaom.overflow.internal.contact.BotWrapper.Companion.wrap
import top.mrxiaom.overflow.internal.utils.LoggerInFolder
import top.mrxiaom.overflow.internal.utils.SLF4JAdapterLogger
import top.mrxiaom.overflow.internal.utils.getCurrentDate
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ConnectionTest {
    @TempDir
    lateinit var dir: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clients = mutableListOf<WSClient>()
    private val opened = LinkedBlockingQueue<WebSocket>()
    private val ready = CompletableDeferred<Unit>()
    private val held = CompletableDeferred<Int>()
    private val holdCount = AtomicInteger()
    private val sendCount = AtomicInteger()
    @Volatile private var sendResponse: ((Int) -> String?)? = null
    private val logins = LinkedBlockingQueue<Int>()
    private val pings = AtomicInteger()
    @Volatile private var loginId = 42L
    @Volatile private var holdLogin = false
    @Volatile private var dropPong = false
    private val server = object : WebSocketServer(InetSocketAddress("127.0.0.1", 0), 1) {
        override fun onStart() { ready.complete(Unit) }
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) { opened.add(conn) }
        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {}
        override fun onError(conn: WebSocket?, ex: Exception) { ready.completeExceptionally(ex) }
        override fun onWebsocketPing(conn: WebSocket, frame: Framedata) {
            pings.incrementAndGet()
            if (!dropPong) super.onWebsocketPing(conn, frame)
        }
        override fun onMessage(conn: WebSocket, message: String) {
            val req = JsonParser.parseString(message).asJsonObject
            val echo = req["echo"].asInt
            if (req["action"].asString.startsWith("send_")) {
                sendCount.incrementAndGet()
                sendResponse?.let { response ->
                    response(echo)?.let { conn.send(it) }
                    return
                }
            }
            val data = when (req["action"].asString) {
                "hold" -> {
                    holdCount.incrementAndGet()
                    held.complete(echo)
                    return
                }
                "get_friend_list" -> "[]"
                "get_version_info" -> """{"protocol_version":"v11","app_name":"mock","app_version":"1"}"""
                "get_group_list" -> """[{"group_id":4,"group_name":"test"}]"""
                "get_group_member_list" -> """[{"group_id":4,"user_id":3,"nickname":"member"},
                    {"group_id":4,"user_id":42,"nickname":"bot","role":"owner"}]"""
                "get_login_info" -> {
                    logins.add(echo)
                    if (holdLogin) return
                    """{"user_id":$loginId,"nickname":"test"}"""
                }
                "send_group_msg" -> {
                    val id = req["params"].asJsonObject["message"].asString.removePrefix("reply-").toInt()
                    """{"message_id":${100 + id}}"""
                }
                else -> error("Unexpected action: ${req["action"]}")
            }
            conn.send(reply(echo, data))
        }
    }

    private fun reply(echo: Int, data: String = "{}") =
        """{"status":"ok","retcode":0,"echo":$echo,"data":$data}"""

    private suspend fun start() {
        server.start()
        withTimeout(5000) { ready.await() }
    }

    private fun client(
        logger: Logger = NOPLogger.NOP_LOGGER,
        times: Int = 2, wait: Long = 120, rest: Long = -1, parent: Job? = null,
        heartbeat: Int = 60, loginTimeout: Long = 10_000, requestTimeout: Long = ActionHandler.timeout
    ): WSClient {
        val config = BotConfig(parentJob = parent, dropEventsBeforeConnected = false,
            heartbeatCheckSeconds = heartbeat, loginTimeoutMillis = loginTimeout)
        return WSClient(scope, config, URI("ws://127.0.0.1:${server.port}"), logger,
            ActionHandler(parent, logger, requestTimeout), times, wait, rest).also { clients.add(it) }
    }

    private fun peer() = assertNotNull(opened.poll(4, TimeUnit.SECONDS))

    @AfterEach
    fun stop() {
        clients.forEach { it.close() }
        scope.cancel()
        if (ready.isCompleted) server.stop(1000)
    }

    @Test
    fun reconnectVerifiesOriginalAccountBeforeSending() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        bot.getLoginInfo()
        assertNotNull(logins.poll())
        holdLogin = true
        peer().close()
        val second = peer()
        val echo = assertNotNull(logins.poll(2, TimeUnit.SECONDS))
        assertEquals(ConnectionPhase.VERIFYING, ws.status().phase)
        second.send(reply(echo - 1, """{"user_id":42}"""))
        assertFalse(ws.isOpen)
        assertEquals("failed", bot.actionHandler.action(bot, ActionContext("hold"))["status"].asString)
        assertEquals(0, holdCount.get())
        second.send(reply(echo, """{"user_id":42}"""))
        withTimeout(2000) { while (!ws.isOpen) delay(10) }
        assertEquals(42L, bot.id)
        val status = ws.status()
        assertEquals(ConnectionPhase.ONLINE, status.phase)
        assertEquals(1L, status.reconnects)
        assertEquals(0, status.retryCount)
        assertNotNull(status.lastReceived)
        assertNotNull(status.lastResponse)
        assertNotNull(status.lastSent)
        assertTrue(status.describe().contains("Bot 42"))
    }

    @Test
    fun wrongAccountDoesNotResetRetryLimit() = runBlocking {
        start()
        val ws = client(times = 2, wait = 50)
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        bot.getLoginInfo()
        logins.clear()
        loginId = 99
        peer().close()
        repeat(2) {
            peer()
            assertNotNull(logins.poll(2, TimeUnit.SECONDS))
        }
        assertNull(opened.poll(500, TimeUnit.MILLISECONDS))
        assertFalse(ws.isOpen)
        assertEquals(42L, bot.id)
    }

    @Test
    fun silentHealthyConnectionSurvivesAndMissingPongRecovers() = runBlocking {
        start()
        val ws = client(heartbeat = 1)
        assertTrue(ws.connectSuspend())
        val original = peer()
        withTimeout(4000) { while (pings.get() < 2) delay(20) }
        assertTrue(original.isOpen)
        assertNotNull(ws.status().lastPong)
        dropPong = true
        val recovered = peer()
        dropPong = false
        assertNotSame(original, recovered)
        withTimeout(2000) { while (!ws.isOpen) delay(10) }
        assertTrue(ws.isOpen)
        assertTrue(ws.status().lastClose.orEmpty().contains("Pong 超时"))
    }

    @Test
    fun configuredBackoffReachesTheLiveConnection() = runBlocking {
        start()
        assertSame(testOverflow, net.mamoe.mirai.Mirai)
        val config = Json.decodeFromString<Config>("""{
            "retry_wait_mills": 100, "retry_max_wait_mills": 1000,
            "connections": [{"enable":true,"type":"websocket","host":"ws://127.0.0.1:${server.port}",
                             "retry_max_wait_mills": 180, "heartbeat_check_seconds": 0}]
        }""")
        val bot = assertNotNull(withTimeout(4000) {
            config.connections.single().connect(job = scope.coroutineContext.job)
        })
        try {
            val ws = bot.asOnebot.impl.channel as WSClient
            assertEquals(180L, bot.asOnebot.impl.config.retryMaxWaitMills)
            assertEquals(0, ws.status().heartbeatSeconds)
            loginId = 99
            peer().close()
            peer()
            val start = System.nanoTime()
            peer()
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 155)
            withTimeout(2000) { while (ws.status().retryCount < 3) delay(5) }
            loginId = 42
            peer()
            withTimeout(2000) { while (!ws.isOpen) delay(10) }
            assertEquals(0, ws.status().retryCount)
        } finally {
            bot.close()
        }
    }

    @Test
    fun pongAloneCannotHideStalledOneBot() = runBlocking {
        start()
        val ws = client(heartbeat = 1, loginTimeout = 250)
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        bot.getLoginInfo()
        logins.clear()
        peer()
        holdLogin = true
        assertNotNull(logins.poll(5, TimeUnit.SECONDS))
        assertNotNull(logins.poll(2, TimeUnit.SECONDS))
        assertTrue(ws.isOpen)
        holdLogin = false
        peer()
        withTimeout(2000) { while (!ws.isOpen) delay(10) }
        assertTrue(pings.get() >= 2)
        assertTrue(ws.status().lastClose.orEmpty().contains("OneBot 连续两次未响应"))
        assertEquals(42L, bot.id)
    }

    @Test
    fun healthyIdleBotAnswersProbeWithoutReconnecting() = runBlocking {
        start()
        val ws = client(heartbeat = 1, loginTimeout = 350)
        assertTrue(ws.connectSuspend())
        val original = peer()
        val bot = ws.createBot()
        bot.getLoginInfo()
        logins.clear()
        val initial = assertNotNull(ws.status().lastResponse)
        assertTrue(assertNotNull(logins.poll(5, TimeUnit.SECONDS)) < 0)
        withTimeout(1500) { while (ws.status().lastResponse == initial) delay(10) }
        assertNull(opened.poll(1200, TimeUnit.MILLISECONDS))
        assertTrue(original.isOpen)
        assertTrue(ws.isOpen)
        assertEquals(0L, ws.status().reconnects)
        assertTrue(logins.isEmpty())
    }

    @Test
    fun failedBotInitializationDoesNotLeaveAWatchdog() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        peer()
        ws.botConsumer = { error("初始化失败") }
        assertFailsWith<IllegalStateException> { ws.createBot() }
        assertTrue(WSClient.activeStatuses().isEmpty())
        assertNull(opened.poll(600, TimeUnit.MILLISECONDS))
        assertEquals(ConnectionPhase.STOPPED, ws.status().phase)
    }

    @Test
    fun stalledHttpUpgradeHasBoundedLifetime() = runBlocking {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
            val logger = NOPLogger.NOP_LOGGER
            val ws = WSClient(scope, BotConfig(handshakeTimeoutMillis = 300), URI("ws://127.0.0.1:${listener.localPort}"),
                logger, ActionHandler(null, logger), retryTimes = 0)
            clients.add(ws)
            val result = async(Dispatchers.IO) { ws.connectSuspend() }
            listener.soTimeout = 3000
            listener.accept().use {
                assertFalse(withTimeout(3000) { result.await() })
                assertTrue(ws.status().lastClose.orEmpty().contains("握手超时"))
                assertEquals(ConnectionPhase.STOPPED, ws.status().phase)
            }
        }
    }

    @Test
    fun cancelledRetryWorkerIsRecoveredOnceByWatchdog() = runBlocking {
        start()
        val waits = AtomicInteger()
        val logger = object : Logger by NOPLogger.NOP_LOGGER {
            override fun warn(msg: String) {
                if (waits.incrementAndGet() == 1) throw CancellationException("模拟等待任务中断")
            }
        }
        val ws = client(logger, times = 1, wait = 100)
        assertTrue(ws.connectSuspend())
        peer().close()
        peer()
        assertNull(opened.poll(600, TimeUnit.MILLISECONDS))
        assertEquals(2, waits.get())
        assertEquals(1L, ws.status().reconnects)
        assertTrue(ws.isOpen)
    }

    @Test
    fun manualReconnectSkipsWaitAndDoesNotExposePeerReason() = runBlocking {
        start()
        val ws = client(wait = 30_000, heartbeat = 0)
        assertTrue(ws.connectSuspend())
        peer().close(1000, "access_token=mock-secret")
        withTimeout(2000) { while (ws.status().phase != ConnectionPhase.WAITING) delay(10) }
        val text = ws.status().describe()
        assertFalse(text.contains("mock-secret"))
        assertTrue(text.contains("心跳 已禁用"))
        assertTrue(ws.requestReconnect())
        peer()
        withTimeout(2000) { while (!ws.isOpen) delay(10) }
        assertTrue(ws.requestReconnect())
        peer()
        assertNull(opened.poll(1200, TimeUnit.MILLISECONDS))
        assertEquals(0, pings.get())
        assertEquals(2, ws.status().reconnects)
        ws.close()
        assertFalse(ws.requestReconnect())
        assertTrue(WSClient.activeStatuses().isEmpty())
    }

    @Test
    fun verificationTimeoutUsesRemainingRetriesAndRespectsCancellation() = runBlocking {
        start()
        val parent = Job()
        val ws = client(times = 2, wait = 100, parent = parent, heartbeat = 0, loginTimeout = 200)
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        bot.getLoginInfo()
        logins.clear()
        holdLogin = true
        peer().close()
        repeat(2) {
            peer()
            assertNotNull(logins.poll(2, TimeUnit.SECONDS))
        }
        assertEquals(2, ws.status().retryCount)
        assertTrue(ws.status().lastClose.orEmpty().contains("登录核验超时"))
        parent.cancel()
        assertNull(opened.poll(800, TimeUnit.MILLISECONDS))
        assertEquals(ConnectionPhase.STOPPED, ws.status().phase)
    }

    @Test
    fun groupAndEchoSurviveFileFailuresAndReconnect() = runBlocking {
        start()
        val network = dir.resolve("onebot")
        val botDir = dir.resolve("bot")
        val botLog = LoggerInFolder(javaClass.kotlin, "Bot.test", botDir)
        val logger = SLF4JAdapterLogger(LoggerInFolder(javaClass.kotlin, "Onebot", network))
        assertSame(testOverflow, net.mamoe.mirai.Mirai)
        val deliveries = LinkedBlockingQueue<String>()
        val ws = client(logger)
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        var current = peer()
        val wrapped = bot.wrap(BotConfiguration {
            workingDir = dir
            botLoggerSupplier = { botLog }
            parentCoroutineContext = scope.coroutineContext
        })
        wrapped.eventChannel.parentScope(scope).subscribeAlways<GroupMessageEvent> {
            deliveries.add(message.contentToString())
        }
        suspend fun receive(id: Int) {
            current.send("""{"post_type":"message","message_type":"group","sub_type":"normal",
                "self_id":42,"time":1700000000,"user_id":3,"group_id":4,"message_id":$id,
                "sender":{"user_id":3,"nickname":"member"},"message":"group-$id"}""")
            assertEquals("group-$id", deliveries.poll(3, TimeUnit.SECONDS))
            val reply = bot.sendGroupMsg(4L, "reply-$id", false)
            assertEquals(100 + id, reply.data?.messageId)
        }
        receive(0)
        val file = "${getCurrentDate()}.log"
        val botFile = botDir.resolve(file)
        val netFile = network.resolve(file)
        assertTrue(botFile.readText().contains("group-0"))
        assertTrue(netFile.readText().contains("[Recv][0]"))
        assertTrue(botFile.delete() && botFile.mkdir())
        receive(1)
        assertTrue(botFile.delete())
        assertTrue(netFile.delete() && netFile.mkdir())
        current.closeConnection(1006, "test")
        current = peer()
        withTimeout(3000) { while (!ws.isOpen) delay(5) }
        receive(2)
        assertTrue(botFile.readText().contains("group-2"))
        assertTrue(netFile.delete())
        receive(3)
        assertTrue(netFile.readText().contains("[Recv]["))
        assertTrue(deliveries.isEmpty())
        wrapped.close()
    }

    @Test
    fun disconnectDoesNotUnlockOtherConnectionsRequest() = runBlocking {
        start()
        val a = client()
        val b = client()
        assertTrue(a.connectSuspend())
        val first = peer()
        assertTrue(b.connectSuspend())
        val second = peer()
        val bot = b.createBot()
        val response = async(Dispatchers.Default) {
            bot.actionHandler.action(bot, ActionContext("hold", true))
        }
        val echo = withTimeout(3000) { held.await() }
        first.closeConnection(1006, "test")
        peer()
        second.send(reply(echo))
        assertEquals(echo, withTimeout(3000) { response.await() }["echo"].asInt)
        assertTrue(b.isOpen)
        assertNull(opened.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun explicitCloseAndCancellationStopRetries() = runBlocking {
        start()
        suspend fun connect(ws: WSClient): WebSocket {
            assertTrue(ws.connectSuspend())
            return peer()
        }
        val active = client()
        connect(active)
        active.close(1000, "主动关闭")
        connect(client(times = 0)).close()
        connect(client(wait = -1)).close()
        val pending = client(wait = 300)
        connect(pending).close()
        val parent = Job()
        val cancelled = client(wait = 300, parent = parent)
        connect(cancelled).close()
        withTimeout(2000) { while (!pending.isClosed || !cancelled.isClosed) delay(5) }
        pending.close()
        parent.cancel()
        assertNull(opened.poll(600, TimeUnit.MILLISECONDS))
    }

    private class FailingLogger : Logger by NOPLogger.NOP_LOGGER {
        val attempts = AtomicInteger()
        val attemptTimes = LinkedBlockingQueue<Long>()
        val warnings = LinkedBlockingQueue<String>()
        override fun info(msg: String) {
            if (msg.contains("正在重连")) {
                attempts.incrementAndGet()
                attemptTimes.add(System.nanoTime())
            }
            throw IOException("log")
        }
        override fun info(format: String, arg1: Any?, arg2: Any?) { throw IOException("log") }
        override fun warn(msg: String) {
            warnings.add(msg)
            throw IOException("log")
        }
        override fun error(format: String, arg: Any?) { throw IOException("log") }
    }

    @Test
    fun closeLoggingFailureDoesNotEscape() {
        val ws = client(FailingLogger(), times = 0)
        ws.onError(IOException("test"))
        ws.onClose(1006, "", true)
    }

    @Test
    fun sendFailureIsReportedToPluginAndPostSendEvent() = runBlocking {
        start()
        assertSame(testOverflow, net.mamoe.mirai.Mirai)
        val ws = client()
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot().wrap(BotConfiguration {
            workingDir = dir
            parentCoroutineContext = scope.coroutineContext
        })
        try {
            val group = assertNotNull(bot.getGroup(4L))
            val events = LinkedBlockingQueue<GroupMessagePostSendEvent>()
            bot.eventChannel.parentScope(scope).subscribeAlways<GroupMessagePostSendEvent> { events.add(this) }
            sendResponse = { reply(it) }
            val failure = assertFailsWith<ActionFailedException> { group.sendMessage("no receipt") }
            assertEquals("invalid_message_id", failure.json["overflow_error"].asString)
            val failed = assertNotNull(events.poll(2, TimeUnit.SECONDS))
            assertNull(failed.receipt)
            assertSame(failure, failed.exception)
            sendResponse = { """{"status":"ok","retcode":0,"echo":"$it","data":{"message_id":"-42"}}""" }
            val sent = group.sendMessage("success")
            assertEquals(-42, sent.source.ids.single())
            val success = assertNotNull(events.poll(2, TimeUnit.SECONDS))
            assertSame(sent, success.receipt)
            assertNull(success.exception)
            assertEquals(2, sendCount.get())
        } finally {
            bot.close()
        }
    }

    @Test
    fun privateAndForwardMessagesRejectInvalidReceipts() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        for (id in listOf("null", "[]", "1.2", "2147483648", "\"abc\"")) {
            sendResponse = { reply(it, """{"message_id":$id}""") }
            val response = bot.sendPrivateMsg(3, null, "test", false)
            assertEquals("failed", response.status)
            assertNull(response.data)
        }
        sendResponse = { """{"echo":$it,"status":"ok","retcode":100,"data":{"message_id":1}}""" }
        val rejected = assertFailsWith<ActionFailedException> {
            bot.sendGroupForwardMsg(4, emptyList()) { throwExceptions(true) }
        }
        assertEquals(100, rejected.json["retcode"].asInt)
        assertEquals("rejected", rejected.json["overflow_error"].asString)
        sendResponse = { """{"echo":$it,"status":"failed","retcode":1404,"message":"private detail"}""" }
        val failed = bot.sendPrivateForwardMsg(3, emptyList())
        assertEquals(1404, failed.retCode)
        assertNull(failed.data)
    }

    @Test
    fun asyncReceiptIsUnconfirmedAndRawActionsKeepTheirOwnResponseFormat() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        val bot = ws.createBot()
        sendResponse = { """{"echo":$it,"status":"async","retcode":1}""" }
        val error = assertFailsWith<ActionFailedException> {
            bot.sendPrivateMsg(3, 4, "test", false) { throwExceptions(true) }
        }
        assertEquals("async", error.json["overflow_error"].asString)
        sendResponse = { reply(it, "\"res-id\"") }
        val raw = bot.actionHandler.action(bot, ActionContext("send_group_forward_msg", true))
        assertEquals("res-id", raw["data"].asString)
        assertEquals(2, sendCount.get())
    }

    @Test
    fun timeoutAndLateRepliesNeverCompleteAnotherSend() = runBlocking {
        start()
        val ws = client(requestTimeout = 800)
        assertTrue(ws.connectSuspend())
        val current = peer()
        val bot = ws.createBot()
        val ids = LinkedBlockingQueue<Int>()
        sendResponse = { ids.add(it); null }
        val failure = assertFailsWith<ActionFailedException> {
            bot.sendGroupMsg(4, "test", false) { throwExceptions(true) }
        }
        assertEquals("timeout", failure.json["overflow_error"].asString)
        val first = assertNotNull(ids.poll())
        val next = async(Dispatchers.Default) { bot.sendGroupMsg(4, "test2", false) }
        val second = assertNotNull(ids.poll(2, TimeUnit.SECONDS))
        val invalid = reply(second, """{"message_id":7}""")
        bot.actionHandler.onReceiveActionResp(JsonParser.parseString(invalid).asJsonObject, current)
        current.send(reply(first, """{"message_id":1}"""))
        current.send("""{"status":"ok","data":{"message_id":2}}""")
        current.send(reply(second, """{"message_id":3}"""))
        current.send(invalid)
        assertEquals(3, next.await().data?.messageId)
        assertEquals(2, sendCount.get())
    }

    @Test
    fun callerCancellationAndClosedConnectionAreDistinct() = runBlocking {
        start()
        val ws = client(times = 0)
        assertTrue(ws.connectSuspend())
        peer()
        val bot = ws.createBot()
        assertNull(withTimeoutOrNull(300) { bot.actionHandler.action(bot, ActionContext("hold")) })
        assertEquals(1, holdCount.get())
        assertEquals(42L, bot.getLoginInfo().data?.userId)
        ws.close()
        withTimeout(2000) { while (ws.isOpen) delay(5) }
        val failure = assertFailsWith<ActionFailedException> {
            bot.sendGroupMsg(4, "test", false) { throwExceptions(true) }
        }
        assertEquals("closed", failure.json["overflow_error"].asString)
        assertEquals(0, sendCount.get())
    }

    @Test
    fun disconnectCompletesPendingRequestWithoutResending() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        val first = peer()
        val bot = ws.createBot()
        val response = async(Dispatchers.Default) { bot.actionHandler.action(bot, ActionContext("hold")) }
        withTimeout(3000) { held.await() }
        first.closeConnection(1006, "test")
        val failure = withTimeout(2000) { response.await() }
        assertEquals("failed", failure["status"].asString)
        assertEquals("disconnected", failure["overflow_error"].asString)
        peer()
        withTimeout(3000) { while (!ws.isOpen) delay(5) }
        assertEquals(42L, bot.getLoginInfo().data?.userId)
        assertEquals(1, holdCount.get())
    }

    @Test
    fun exhaustedRetriesResolveInitialConnection() = runBlocking {
        start()
        val logger = FailingLogger()
        val ws = client(logger, times = 2, wait = 0)
        server.stop(1000)
        assertFalse(withTimeout(5000) { ws.connectSuspend() })
        assertEquals(2, logger.attempts.get())
        assertTrue(logger.warnings.last().contains("放弃重试"))
    }

    @Test
    fun restResetsRetryCounterAndCloseCancelsNextAttempt() = runBlocking {
        start()
        val logger = FailingLogger()
        val ws = client(logger, times = 1, wait = 120, rest = 300)
        server.stop(1000)
        val result = async(Dispatchers.Default) { ws.connectSuspend() }
        fun warning() = assertNotNull(logger.warnings.poll(3, TimeUnit.SECONDS))
        assertTrue(warning().contains("1/1"))
        assertTrue(warning().contains("休息"))
        assertEquals(1, logger.attempts.get())
        assertTrue(warning().contains("1/1"))
        ws.close()
        assertFalse(withTimeout(2000) { result.await() })
        delay(250)
        assertEquals(2, logger.attempts.get())
        val (first, second) = logger.attemptTimes.toList()
        assertTrue(second - first >= TimeUnit.MILLISECONDS.toNanos(290))
    }

    @Test
    fun duplicateCloseSchedulesOneRetryDespiteLoggingFailure() = runBlocking {
        start()
        val logger = FailingLogger()
        val ws = client(logger)
        assertTrue(withTimeout(3000) { ws.connectSuspend() })
        peer().close()
        assertNotNull(logger.warnings.poll(2, TimeUnit.SECONDS))
        ws.onClose(1006, "duplicate", true)
        peer()
        assertNull(opened.poll(350, TimeUnit.MILLISECONDS))
        assertEquals(1, logger.attempts.get())
    }
}

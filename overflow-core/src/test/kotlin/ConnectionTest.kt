import cn.evolvefield.onebot.client.config.BotConfig
import cn.evolvefield.onebot.client.connection.WSClient
import cn.evolvefield.onebot.client.handler.ActionHandler
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import net.mamoe.mirai.event.events.GroupMessageEvent
import net.mamoe.mirai.utils.BotConfiguration
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import top.mrxiaom.overflow.action.ActionContext
import top.mrxiaom.overflow.internal.contact.BotWrapper.Companion.wrap
import top.mrxiaom.overflow.internal.utils.LoggerInFolder
import top.mrxiaom.overflow.internal.utils.SLF4JAdapterLogger
import top.mrxiaom.overflow.internal.utils.getCurrentDate
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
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
    private val server = object : WebSocketServer(InetSocketAddress("127.0.0.1", 0), 1) {
        override fun onStart() { ready.complete(Unit) }
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) { opened.add(conn) }
        override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {}
        override fun onError(conn: WebSocket?, ex: Exception) { ready.completeExceptionally(ex) }
        override fun onMessage(conn: WebSocket, message: String) {
            val req = JsonParser.parseString(message).asJsonObject
            val echo = req["echo"].asInt
            val data = when (req["action"].asString) {
                "hold" -> {
                    holdCount.incrementAndGet()
                    held.complete(echo)
                    return
                }
                "get_friend_list" -> "[]"
                "get_group_list" -> """[{"group_id":4,"group_name":"test"}]"""
                "get_group_member_list" -> """[{"group_id":4,"user_id":3,"nickname":"member"},
                    {"group_id":4,"user_id":42,"nickname":"bot","role":"owner"}]"""
                "get_login_info" -> """{"user_id":42,"nickname":"test"}"""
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
        times: Int = 2, wait: Long = 120, rest: Long = -1, parent: Job? = null
    ): WSClient {
        val config = BotConfig(parentJob = parent, dropEventsBeforeConnected = false)
        return WSClient(scope, config, URI("ws://127.0.0.1:${server.port}"), logger,
            ActionHandler(parent, logger), times, wait, rest).also { clients.add(it) }
    }

    private fun peer() = assertNotNull(opened.poll(4, TimeUnit.SECONDS))

    @AfterEach
    fun stop() {
        clients.forEach { it.close() }
        scope.cancel()
        if (ready.isCompleted) server.stop(1000)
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
    fun disconnectCompletesPendingRequestWithoutResending() = runBlocking {
        start()
        val ws = client()
        assertTrue(ws.connectSuspend())
        val first = peer()
        val bot = ws.createBot()
        val response = async(Dispatchers.Default) { bot.actionHandler.action(bot, ActionContext("hold")) }
        withTimeout(3000) { held.await() }
        first.closeConnection(1006, "test")
        assertEquals("failed", withTimeout(2000) { response.await() }["status"].asString)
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

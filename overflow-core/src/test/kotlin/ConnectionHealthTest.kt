import cn.evolvefield.onebot.client.connection.LoginCheck
import cn.evolvefield.onebot.client.connection.retryDelayMillis
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import top.mrxiaom.overflow.internal.Config
import top.mrxiaom.overflow.internal.ConnWebSocket
import kotlin.test.assertEquals

class ConnectionHealthTest {
    @Test
    fun backoffIsOptInCappedAndSafeFromOverflow() {
        assertEquals(listOf(5000L, 10000L, 20000L, 30000L, 30000L),
            (1..5).map { retryDelayMillis(5000, 30000, it) })
        assertEquals(5000L, retryDelayMillis(5000, 0, 5))
        assertEquals(5000L, retryDelayMillis(5000, 4000, 2))
        assertEquals(0L, retryDelayMillis(0, 5000, Int.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, retryDelayMillis(1, Long.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun connectionCanDisableOrOverrideGlobalBackoff() {
        val config = Json.decodeFromString<Config>("""{
            "retry_max_wait_mills": 30000,
            "connections": [
                {"type":"websocket","enable":true,"host":"ws://localhost"},
                {"type":"websocket","enable":true,"host":"ws://localhost","retry_max_wait_mills":0},
                {"type":"websocket","enable":true,"host":"ws://localhost","retry_max_wait_mills":15000}
            ]
        }""")
        assertEquals(listOf(30000L, 0L, 15000L), config.connections.map { (it as ConnWebSocket.Impl).retryMaxWaitMills })
        assertEquals(0L, Config().retryMaxWaitMills)
    }

    @Test
    fun loginCheckAcceptsOnlyMatchingEchoAndSuccessfulAccount() {
        val check = LoginCheck(42, -1)
        assertEquals(LoginCheck.Result.WAIT, check.receive("not-json"))
        assertEquals(LoginCheck.Result.WAIT, check.receive("""{"echo":0}"""))
        assertEquals(LoginCheck.Result.REJECTED,
            check.receive("""{"echo":-1,"status":"failed","retcode":1,"data":{"user_id":42}}"""))
        assertEquals(LoginCheck.Result.REJECTED,
            check.receive("""{"echo":-1,"status":"ok","retcode":0,"data":{}}"""))
        assertEquals(LoginCheck.Result.VERIFIED,
            check.receive("""{"echo":"-1","status":"ok","retcode":"0","data":{"user_id":"42"}}"""))
    }

    @Test
    fun verificationQueueFiltersOtherAccountsAndHasABound() {
        val check = LoginCheck(42, -1)
        check.receive("""{"self_id":41}""")
        check.receive("""{"self_id":42,"meta_event_type":"heartbeat"}""")
        val events = (1..64).map { """{"self_id":42,"seq":$it}""" }
        events.forEach { assertEquals(LoginCheck.Result.WAIT, check.receive(it)) }
        assertEquals(LoginCheck.Result.OVERFLOW, check.receive(events.first()))
        val replay = mutableListOf<String>()
        check.replay { replay.add(it) }
        assertEquals(events, replay)
    }
}

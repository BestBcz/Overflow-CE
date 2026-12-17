import net.mamoe.mirai.message.data.AtAll
import net.mamoe.mirai.message.data.MessageChain
import net.mamoe.mirai.message.data.messageChainOf
import org.junit.jupiter.api.Test
import top.mrxiaom.overflow.internal.Overflow
import top.mrxiaom.overflow.internal.message.OnebotMessages
import kotlin.test.assertEquals
import kotlin.test.assertSame

// Overflow 在同一个测试 JVM 中只能初始化一次。
internal val testOverflow by lazy {
    Overflow.setup()
    Overflow.instance
}

class MessageSerializationTest {
    @Test
    fun serializesAtAll() {
        assertSame(testOverflow, net.mamoe.mirai.Mirai)
        OnebotMessages.registerSerializers()
        val message = messageChainOf(AtAll)

        val encoded = with(MessageChain) { message.serializeToJsonString() }
        val decoded = MessageChain.deserializeFromJsonString(encoded)

        assertEquals(message, decoded)
    }
}

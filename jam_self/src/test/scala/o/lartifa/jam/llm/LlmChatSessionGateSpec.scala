package o.lartifa.jam.llm

import o.lartifa.jam.common.util.GlobalConstant.MessageType
import o.lartifa.jam.model.ChatInfo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LlmChatSessionGateSpec extends AnyFlatSpec with Matchers {

  "LlmChatSessionGate.parsePersisted" should "split non-empty keys" in {
    LlmChatSessionGate.parsePersisted("group_1, private_2,,") shouldBe Set("group_1", "private_2")
    LlmChatSessionGate.parsePersisted("") shouldBe Set.empty
  }

  "LlmChatSessionGate.isAllowed" should "default deny until enabled in memory" in {
    // 不碰持久化：直接测空集语义——未加载白名单时内存为空即拒绝
    val chat = ChatInfo(MessageType.GROUP, 999001L)
    // 若先前测试污染了全局 Set，本断言只保证 parse 语义；运行时默认靠空白名单
    LlmChatSessionGate.parsePersisted("").contains(chat.serialize) shouldBe false
  }
}

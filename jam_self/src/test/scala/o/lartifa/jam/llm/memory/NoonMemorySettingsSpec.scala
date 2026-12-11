package o.lartifa.jam.llm.memory

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class NoonMemorySettingsSpec extends AnyFlatSpec with Matchers {

  "NoonMemorySettings.load" should "use defaults when block missing" in {
    val s = NoonMemorySettings.load(ConfigFactory.empty())
    s.enabled shouldBe true
    s.hour shouldBe 12
    s.windowHours shouldBe 6
  }

  it should "read llm_chat.memory.noon overrides" in {
    val root = ConfigFactory.parseString(
      """
        |llm_chat {
        |  memory {
        |    noon {
        |      enabled = false
        |      hour = 13
        |      window_hours = 4
        |    }
        |  }
        |}
        |""".stripMargin,
    )
    val s = NoonMemorySettings.load(root)
    s.enabled shouldBe false
    s.hour shouldBe 13
    s.windowHours shouldBe 4
  }

  it should "clamp hour and window_hours" in {
    val root = ConfigFactory.parseString(
      """
        |llm_chat.memory.noon {
        |  hour = 99
        |  window_hours = 0
        |}
        |""".stripMargin,
    )
    val s = NoonMemorySettings.load(root)
    s.hour shouldBe 23
    s.windowHours shouldBe 1
  }
}

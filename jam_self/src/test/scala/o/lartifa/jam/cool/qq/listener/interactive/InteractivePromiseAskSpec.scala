package o.lartifa.jam.cool.qq.listener.interactive

import o.lartifa.jam.model.SpecificSender
import o.lartifa.jam.onebot.domain.ChatMessage
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * #43：InteractiveSessionHub Queue+Fiber 注册/查找（不触发 JamContext 数据库初始化）。
 */
@RunWith(classOf[JUnitRunner])
class InteractivePromiseAskSpec extends AnyFlatSpec with Matchers {
  private val noopFn: InteractiveFunction = new InteractiveFunction {
    def apply(session: InteractiveSession, event: ChatMessage): Unit = ()
  }

  "InteractiveSessionHub.register" should "return a live session without ExtraActor" in {
    val sender = SpecificSender.privateOf(20001L)
    val session = InteractiveSessionHub.register(sender, noopFn)
    InteractiveSessionHub.search(sender) shouldBe Some(session)
    session.release()
    InteractiveSessionHub.search(sender) shouldBe None
  }

  it should "replace old session for the same sender" in {
    val sender = SpecificSender.privateOf(20002L)
    val first = InteractiveSessionHub.register(sender, noopFn)
    val second = InteractiveSessionHub.register(sender, noopFn)
    InteractiveSessionHub.search(sender) shouldBe Some(second)
    (first eq second) shouldBe false
    second.release()
  }

  "InteractiveSessionHub.search" should "be None when missing" in {
    InteractiveSessionHub.search(SpecificSender.privateOf(20003L)) shouldBe None
  }
}

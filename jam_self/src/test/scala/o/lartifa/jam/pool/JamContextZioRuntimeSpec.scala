package o.lartifa.jam.pool

import o.lartifa.jam.onebot.ZioRuntime
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import zio.ZIO

/**
 * #40 smoke：JamContext 出口复用唯一 ZioRuntime。
 */
@RunWith(classOf[JUnitRunner])
class JamContextZioRuntimeSpec extends AnyFlatSpec with Matchers {

  "JamContext ZIO Runtime" should "install and run via shared ZioRuntime" in {
    JamContext.installZioRuntime()
    JamContext.isZioRuntimeInstalled shouldBe true
    JamContext.runZIO(ZIO.succeed(42)) shouldBe 42
    noException should be thrownBy JamContext.runZIO(ZIO.logInfo("jam-context zio log"))
    (JamContext.zioUnderlying eq ZioRuntime.underlying) shouldBe true
  }

  it should "forkDaemon and join on the same Runtime" in {
    JamContext.installZioRuntime()
    val fiber = JamContext.forkDaemonZIO(ZIO.succeed("ok"))
    JamContext.runZIO(fiber.join) shouldBe "ok"
  }
}

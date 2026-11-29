package o.lartifa.jam.onebot

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.ZIO

/**
 * #46：共享 Runtime 走 SLF4J/Logback，ZIO.log* 可执行。
 */
class ZioLoggingSpec extends AnyFlatSpec with Matchers {

  "ZioRuntime" should "run ZIO.logInfo through the SLF4J backend" in {
    noException should be thrownBy {
      ZioRuntime.run(ZIO.logInfo("jam zio-logging smoke"))
    }
  }
}

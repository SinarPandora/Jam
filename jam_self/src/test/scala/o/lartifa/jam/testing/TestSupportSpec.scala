package o.lartifa.jam.testing

import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import zio.FiberFailure

import java.util.concurrent.TimeoutException

/** 等待条件超时必须让测试失败。以前各处私拷的版本超时后返回成功。 */
@RunWith(classOf[JUnitRunner])
class TestSupportSpec extends AnyFlatSpec with Matchers {

  "awaitUntil" should "fail when the condition stays false" in {
    val failed = intercept[FiberFailure] {
      TestSupport.runZio(TestSupport.awaitUntil(cond = false, timeoutMs = 40L))
    }
    failed.getCause shouldBe a[TimeoutException]
  }

  it should "return when the condition is already true" in {
    TestSupport.runZio(TestSupport.awaitUntil(cond = true, timeoutMs = 40L))
  }
}

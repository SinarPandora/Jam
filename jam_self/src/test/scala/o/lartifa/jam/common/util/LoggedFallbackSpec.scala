package o.lartifa.jam.common.util

import o.lartifa.jam.common.util.LoggedFallback.*
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import zio.{Cause, FiberId, FiberRefs, LogLevel, LogSpan, Runtime, Trace, Unsafe, ZIO, ZLogger}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * orLogDefault 必须接住普通失败和 Die，成功路径不计算默认值、也不写日志。
 */
@RunWith(classOf[JUnitRunner])
class LoggedFallbackSpec extends AnyFlatSpec with Matchers {

  private val messages = new ConcurrentLinkedQueue[String]()

  private val capturing: ZLogger[String, Unit] = new ZLogger[String, Unit] {
    def apply(
      trace: Trace,
      fiberId: FiberId,
      logLevel: LogLevel,
      message: () => String,
      cause: Cause[Any],
      context: FiberRefs,
      spans: List[LogSpan],
      annotations: Map[String, String],
    ): Unit = {
      val _ = (trace, fiberId, logLevel, cause, context, spans, annotations)
      messages.add(message())
    }
  }

  private val runtime: Runtime[Any] =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.unsafe.fromLayer(Runtime.removeDefaultLoggers >>> Runtime.addLogger(capturing))
    }

  private def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      runtime.unsafe.run(effect).getOrThrowFiberFailure()
    }

  "orLogDefault" should "接住 Die，记下场景后回到默认值" in {
    messages.clear()
    val died = ZIO.die(new NoClassDefFoundError("com.example.Missing"))
    run(died.orLogDefault("缺类", 7)) shouldBe 7
    val logged = messages.asScala.mkString("\n")
    logged should include("缺类")
    logged should include("NoClassDefFoundError")
    logged should include("com.example.Missing")
  }

  it should "接住普通失败，记下场景后回到默认值" in {
    messages.clear()
    val failed = ZIO.fail(new RuntimeException("数据库连不上"))
    run(failed.orLogDefault("读取近期消息失败", Seq.empty[Int])) shouldBe Seq.empty
    val logged = messages.asScala.mkString("\n")
    logged should include("读取近期消息失败")
    logged should include("数据库连不上")
  }

  it should "成功时不写日志，也不计算默认值" in {
    messages.clear()
    var hits = 0
    run(ZIO.succeed(3).orLogDefault("不该出现", { hits += 1; 0 })) shouldBe 3
    hits shouldBe 0
    messages.asScala shouldBe empty
  }
}

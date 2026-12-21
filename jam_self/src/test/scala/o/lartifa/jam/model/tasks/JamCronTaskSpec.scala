package o.lartifa.jam.model.tasks

import o.lartifa.jam.common.exception.ExecutionException
import o.lartifa.jam.pool.{CronTaskPool, JamContext}
import org.junit.runner.RunWith
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import zio.{Task, ZIO}

import java.util.concurrent.atomic.AtomicInteger

/**
 * #42：cancel 停调度并 interrupt；撞车 skip。
 */
@RunWith(classOf[JUnitRunner])
class JamCronTaskSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach {

  override def beforeEach(): Unit = {
    JamContext.installZioRuntime()
    JamContext.cronTaskPool.set(CronTaskPool())
  }

  override def afterEach(): Unit = {
    Option(JamContext.cronTaskPool.get()).foreach(_.cancelAll())
  }

  "JamCronTask.cancel" should "interrupt a waiting schedule fiber" in {
    val runs = new AtomicInteger(0)
    val task = new JamCronTask("wait-new-year") {
      override def run(): Task[Unit] = ZIO.succeed { runs.incrementAndGet(); () }
    }
    task.setUp("0 0 0 1 1 ?")
    task.isRunning.get() shouldBe false
    task.cancel()
    Thread.sleep(50)
    runs.get() shouldBe 0
    task.isRunning.get() shouldBe false
  }

  it should "refuse double setUp" in {
    val task = new JamCronTask("once") {
      override def run(): Task[Unit] = ZIO.unit
    }
    task.setUp("0 0 0 1 1 ?")
    intercept[ExecutionException] {
      task.setUp("0 0 0 1 1 ?")
    }
    task.cancel()
  }
}

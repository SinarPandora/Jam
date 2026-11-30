package o.lartifa.jam.llm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import zio.{Runtime, Task, Unsafe, ZIO}

import java.util.concurrent.atomic.AtomicInteger

class ChatDebouncerSpec extends AnyFlatSpec with Matchers {

  private def run[A](task: Task[A]): A =
    Unsafe.unsafe { implicit u =>
      Runtime.default.unsafe.run(task).getOrThrowFiberFailure()
    }

  "ChatDebouncer" should "cancel the previous pending task for the same key" in {
    val debouncer = new ChatDebouncer()
    val executed = new AtomicInteger(0)
    run {
      for {
        _ <- debouncer.schedule("g1", 200)(ZIO.succeed(executed.incrementAndGet()).unit)
        _ <- debouncer.schedule("g1", 50)(ZIO.succeed(executed.incrementAndGet()).unit)
        _ <- ZIO.sleep(zio.Duration.fromMillis(300))
      } yield ()
    }
    executed.get() shouldBe 1
    debouncer.pendingCount shouldBe 0
  }

  it should "allow different keys independently" in {
    val debouncer = new ChatDebouncer()
    val counter = new AtomicInteger(0)
    run {
      for {
        _ <- debouncer.schedule("a", 30)(ZIO.succeed(counter.incrementAndGet()).unit)
        _ <- debouncer.schedule("b", 30)(ZIO.succeed(counter.incrementAndGet()).unit)
        _ <- ZIO.sleep(zio.Duration.fromMillis(120))
      } yield ()
    }
    counter.get() shouldBe 2
  }
}

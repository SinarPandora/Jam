package o.lartifa.jam.llm.gate

import o.lartifa.jam.testing.TestSupport
import zio.ZIO

/** 单测用：未设日历的 BusyHoursRuntime（不打库）。 */
object BusyHoursTestSupport {

  def unsetRuntime: BusyHoursRuntime = {
    val cal = TestSupport.runZio(ActivityCalendar.make((_, _) => ZIO.succeed(None), ttlMs = 0L))
    val wake = TestSupport.runZio(WakeActiveWindow.make)
    BusyHoursRuntime.make(cal, wake)
  }
}

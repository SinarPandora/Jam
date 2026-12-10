package o.lartifa.jam.common.util

import o.lartifa.jam.pool.JamContext
import zio.{URIO, ZIO}

/**
 * 共享的失败回退：用 catchAllCause 接住失败和缺陷（含 Die / NoClassDefFoundError），
 * 记下场景和原因后再回到默认值。普通 catchAll 接不住 Die，调用方会整段静默。
 * 从外面打断这条效果时不会进到这里，取消仍向上传。
 */
object LoggedFallback {

  private def warnHy(message: String): Unit =
    try
      Option(JamContext.loggerFactory.get()).foreach(_.getLogger(LoggedFallback.getClass).warning(message))
    catch { case _: Throwable => () }

  extension [R, E, A](effect: ZIO[R, E, A]) {
    def orLogDefault(scene: String, default: => A): URIO[R, A] =
      effect.catchAllCause { cause =>
        val message = s"$scene：${cause.prettyPrint.take(800)}"
        ZIO.succeed(warnHy(message)) *> ZIO.logWarning(message).as(default)
      }
  }
}

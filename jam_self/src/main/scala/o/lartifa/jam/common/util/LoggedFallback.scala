package o.lartifa.jam.common.util

import zio.{URIO, ZIO}

/**
 * 共享的失败回退：用 catchAllCause 接住失败和缺陷（含 Die / NoClassDefFoundError），
 * 记下场景和原因后再回到默认值。普通 catchAll 接不住 Die，调用方会整段静默。
 * 从外面打断这条效果时不会进到这里，取消仍向上传。
 *
 * 扩展方法也经 `o.lartifa.jam` 包对象导出，子包里一般不用再 import。
 */
object LoggedFallback {

  extension [R, E, A](effect: ZIO[R, E, A]) {
    def orLogDefault(scene: String, default: => A): URIO[R, A] =
      effect.catchAllCause { cause =>
        val message = s"$scene：${cause.prettyPrint.take(800)}"
        ZIO.logWarning(message).as(default)
      }
  }
}

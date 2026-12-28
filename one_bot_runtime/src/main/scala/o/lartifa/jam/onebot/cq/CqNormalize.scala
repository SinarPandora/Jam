package o.lartifa.jam.onebot.cq

import java.util.regex.Matcher
import scala.util.matching.Regex

/**
 * 把协议端各自的 CQ 码写法统一成 NapCat 的写法，代码和脚本规则只需要认一种。
 *
 *  - `[CQ:at,qq=1,name=真葱]` → `[CQ:at,qq=1]`
 *  - `[CQ:image,…,subType=1,…]` → `[CQ:image,…,sub_type=1,…]`
 *
 * 必须在 [[Cq.decodeMessage]] 之前调用：解码后，名字里的逗号和方括号会和 CQ 码自己的分不开。
 */
object CqNormalize {
  private val Segment: Regex = """\[CQ:(at|image),([^\[\]]*)]""".r

  def normalize(raw: String): String =
    if (raw == null) ""
    else
      Segment.replaceAllIn(
        raw,
        m => {
          val kind = m.group(1)
          val params = m.group(2).split(",", -1).toList
          val unified =
            if (kind == "at") params.filterNot(_.startsWith("name="))
            else params.map(_.replaceFirst("^subType=", "sub_type="))
          Matcher.quoteReplacement(unified.mkString(s"[CQ:$kind,", ",", "]"))
        },
      )
}

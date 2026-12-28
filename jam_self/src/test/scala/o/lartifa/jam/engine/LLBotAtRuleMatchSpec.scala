package o.lartifa.jam.engine

import o.lartifa.jam.engine.ssdl.parser.{MatcherParser, ParseEngineContext}
import o.lartifa.jam.model.commands.RenderStrTemplate
import o.lartifa.jam.model.patterns.ContentMatcher
import o.lartifa.jam.onebot.domain.ChatMessage
import o.lartifa.jam.onebot.protocol.event.MessageEventCodec
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * 脚本里有些规则要求 `[CQ:at,qq=号码` 后面直接是 `]`。
 * 这里用同样的写法，走一遍「上报 JSON → 收到的消息 → 脚本规则匹配」。
 */
class LLBotAtRuleMatchSpec extends AnyFlatSpec with Matchers {

  private def rule(regex: String): ContentMatcher = {
    val context = ParseEngineContext(1L, Map.empty, Map("_0" -> RenderStrTemplate(regex)), "", "")
    MatcherParser.parseMatcher("当匹配%{_0}%时，什么也不做", 1L)(using context).get._1
  }

  private def receive(cq: String): ChatMessage =
    MessageEventCodec
      .tryDecode(
        s"""{"post_type":"message","message_type":"group","message_id":1,"group_id":7,"user_id":2,"self_id":3,"time":4,"message":"$cq","raw_message":"$cq"}""",
        null,
      )
      .get

  private def hits(matcher: ContentMatcher, cq: String): Boolean =
    matcher.matcher(receive(cq).message, "")

  "SXDL rules requiring a closing bracket right after the qq" should "match at messages from LLBot" in {
    val prefixed = rule("""^(?:屏蔽|孤立)\s*\[CQ:at,qq=(\d+)]\s*$""")
    val suffixed = rule("""^\[CQ:at,qq=(\d+)]\s*测谎$""")

    hits(prefixed, "屏蔽[CQ:at,qq=123,name=真葱]") shouldBe true
    hits(prefixed, "屏蔽 [CQ:at,qq=123,name=a&#44;b&#91;c&#93;] ") shouldBe true
    hits(prefixed, "屏蔽[CQ:at,qq=123]") shouldBe true
    hits(suffixed, "[CQ:at,qq=123,name=真葱] 测谎") shouldBe true

    hits(prefixed, "屏蔽[CQ:at,qq=all]") shouldBe false
    hits(suffixed, "[CQ:at,qq=123,name=真葱] 别的话") shouldBe false
  }

  "SXDL rules already accepting extra at params" should "keep matching" in {
    val loose = rule("""^背刺\s*\[CQ:at,qq=(\d+)[^\]]*]\s*$""")
    hits(loose, "背刺[CQ:at,qq=123,name=真葱]") shouldBe true
    hits(loose, "背刺[CQ:at,qq=123]") shouldBe true
  }

  "SXDL rules naming one qq" should "not match a longer qq" in {
    val fixed = rule("""^\[CQ:at,qq=123].*$""")
    hits(fixed, "[CQ:at,qq=123,name=真葱] 在吗") shouldBe true
    hits(fixed, "[CQ:at,qq=1234,name=杯子] 在吗") shouldBe false
  }
}

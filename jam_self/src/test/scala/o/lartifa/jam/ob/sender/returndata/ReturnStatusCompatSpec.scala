package o.lartifa.jam.ob.sender.returndata

import o.lartifa.jam.onebot.protocol.api.{GroupMemberInfo, QueryList}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/**
 * Lambda `关系网`：`ret.status != ReturnStatus.ok || ret.data == null`
 */
class ReturnStatusCompatSpec extends AnyFlatSpec with Matchers {

  "ReturnStatus.ok" should "match QueryList status so 群名片脚本不误判失败" in {
    val ret = QueryList(List(GroupMemberInfo(1L, "n", card = "c")))
    (ret.status != ReturnStatus.ok || ret.data == null) shouldBe false
    ret.data.head.getCard shouldBe "c"
  }
}

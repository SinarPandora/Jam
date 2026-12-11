package jam.plugins.cool.apis.commands

import o.lartifa.jam.engine.ssdl.parser.ParseEngineContext
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner

/**
 * cool_apis 指令解析：HyLogger 皮壳清掉后，关键词匹配不能漂。
 */
@RunWith(classOf[JUnitRunner])
class CoolApisCommandsParseSpec extends AnyFlatSpec with Matchers {

  private val ctx = ParseEngineContext(
    stepId = 1L,
    varKeys = Map.empty,
    templates = Map.empty,
    rawStr = "",
    processedStr = "",
  )

  "天气" should "命中运行天气预报小程序" in {
    WhatTheWeather.parse("运行天气预报小程序", ctx) shouldBe Some(WhatTheWeather)
    WhatTheWeather.parse("别的指令", ctx) shouldBe None
  }

  "彩虹屁" should "命中放彩虹屁" in {
    RainbowFart.parse("放彩虹屁", ctx) shouldBe Some(RainbowFart)
    RainbowFart.parse("别的指令", ctx) shouldBe None
  }

  "毒鸡汤" should "命中来一锅毒鸡汤" in {
    AntiMotivationalQuotes.parse("来一锅毒鸡汤", ctx) shouldBe Some(AntiMotivationalQuotes)
    AntiMotivationalQuotes.parse("别的指令", ctx) shouldBe None
  }
}

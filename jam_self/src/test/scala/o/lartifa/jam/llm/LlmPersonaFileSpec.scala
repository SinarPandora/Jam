package o.lartifa.jam.llm

import com.typesafe.config.ConfigFactory
import o.lartifa.jam.common.exception.ParseFailException
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files

class LlmPersonaFileSpec extends AnyFlatSpec with Matchers {

  "LlmChatConfig.resolvePersona" should "read persona_file relative to jam_config dir" in {
    val dir = Files.createTempDirectory("jam-persona")
    val confPath = dir.resolve("jam_config.conf")
    val personaPath = dir.resolve("persona.txt")
    Files.writeString(personaPath, "【名字】测试\n短人设\n", StandardCharsets.UTF_8)
    Files.writeString(confPath, "llm_chat {}\n", StandardCharsets.UTF_8)
    val conf = ConfigFactory.parseString("""persona_file = "persona.txt"""")
    LlmChatConfig.resolvePersona(conf, confPath.toString) shouldBe "【名字】测试\n短人设"
  }

  it should "fall back to inline persona when persona_file empty" in {
    val conf = ConfigFactory.parseString("""persona = "行内人设"""")
    LlmChatConfig.resolvePersona(conf, "/tmp/jam_config.conf") shouldBe "行内人设"
  }

  it should "fail when persona_file missing" in {
    val conf = ConfigFactory.parseString("""persona_file = "missing.txt"""")
    intercept[ParseFailException] {
      LlmChatConfig.resolvePersona(conf, "/tmp/jam_config.conf")
    }.getMessage should include("不存在")
  }

  "LlmChatConfig.resolveTextFile" should "resolve shipped reply/memory/dream prompt files from jam_config.conf" in {
    val confPath = Seq(
      "jam_self/conf/ssdl/config/jam_config.conf",
      "conf/ssdl/config/jam_config.conf",
    ).map(p => java.nio.file.Paths.get(p).toAbsolutePath).find(Files.isRegularFile(_))
    confPath shouldBe defined
    val root = ConfigFactory.parseFile(confPath.get.toFile).resolve()
    val llm = root.getConfig("llm_chat")
    val p = confPath.get.toString
    LlmChatConfig.resolveTextFile(llm.getConfig("reply"), "rules_file", "rules", "fallback", p) should include("静默背景")
    LlmChatConfig.resolveTextFile(llm.getConfig("memory.person"), "file", "prompt", "fallback", p) should include("一次性玩梗")
    LlmChatConfig.resolveTextFile(llm.getConfig("memory.event"), "file", "prompt", "fallback", p) should include("短摘要")
    LlmChatConfig.resolveTextFile(llm.getConfig("memory.dream"), "file", "prompt", "fallback", p) should include("第一人称短梦")
  }
}

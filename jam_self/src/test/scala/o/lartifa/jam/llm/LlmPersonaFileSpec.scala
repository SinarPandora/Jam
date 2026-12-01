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
}

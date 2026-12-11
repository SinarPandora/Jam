package o.lartifa.jam.cool.qq

import o.lartifa.jam.common.config.CoolQConfig.{postPort, postUrl}
import o.lartifa.jam.common.config.JamConfig
import o.lartifa.jam.cool.qq.command.{MasterCommandShell, MasterCommands}
import o.lartifa.jam.onebot.protocol.api.HttpBotApi
import o.lartifa.jam.onebot.{JamBot, OneBotHttpClient}
import o.lartifa.jam.pool.JamContext

/**
 * Bot 客户端生成器
 *
 * Author: sinar
 * 2020/1/13 22:03
 */
object CoolQQLoader {

  /**
   * 创建自有薄壳 JamBot。
   */
  def createJamBot(accessToken: String = ""): JamBot = {
    // #40：认领共享 ZioRuntime，供 jam_self 热路径经 JamContext 出口
    JamContext.installZioRuntime()
    val httpClient = new OneBotHttpClient(postUrl, postPort, accessToken)
    val api = new HttpBotApi(httpClient)
    new JamBot(
      name = JamConfig.config.name,
      httpClient = httpClient,
      api = api,
      multiAccountOptimizations = true,
    )
  }

  /**
   * 重载监护人指令
   */
  def reloadMasterCommands(): Unit = {
    MasterCommandShell.register(
      MasterCommands.commands,
      publicCommands = MasterCommands.publicCommands,
    )
  }
}

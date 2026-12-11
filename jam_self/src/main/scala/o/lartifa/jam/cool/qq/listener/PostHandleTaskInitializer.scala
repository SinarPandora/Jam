package o.lartifa.jam.cool.qq.listener

import o.lartifa.jam.common.config.PluginConfig
import o.lartifa.jam.cool.qq.listener.posthandle.{LLMChatFallbackTask, NvXingJiaoLiuSensitiveWordKiller, PostHandleTask}
import o.lartifa.jam.plugins.JamPluginLoader
import o.lartifa.jam.pool.JamContext
import zio.ZIO

/**
 * 后置任务初始化器
 *
 * Author: sinar
 * 2021/6/12 19:53
 */
object PostHandleTaskInitializer {
  def enableTasks: List[String] = PluginConfig.config.postHandle.enabledTasks

  /**
   * 获取当前启用的全部后置任务
   *
   * @return 后置任务
   */
  def tasks: List[PostHandleTask] = {
    val allTasks = Map(
      "女性♂交流" -> NvXingJiaoLiuSensitiveWordKiller,
      "LLM闲聊" -> LLMChatFallbackTask,
    ) ++ JamPluginLoader.loadedComponents.postHandleTasks.map(it => it.name -> it)
    val tasks = enableTasks.flatMap(allTasks.get)
    if (enableTasks.sizeIs == tasks.size) {
      JamContext.runZIO(ZIO.logInfo(s"已启动如下后置任务：${enableTasks.mkString(", ")}"))
    } else {
      JamContext.runZIO(ZIO.logWarning(
        s"配置文件中部分后置任务不存在，已启动的后置任务：${tasks.map(_.name).mkString(", ")}",
      ))
      JamContext.runZIO(ZIO.logWarning(s"全部可用任务如下：${allTasks.keys.mkString(", ")}"))
    }
    tasks
  }
}

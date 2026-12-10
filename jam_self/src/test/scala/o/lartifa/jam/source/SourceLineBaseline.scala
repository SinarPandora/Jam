package o.lartifa.jam.source

/**
 * 已经超过 [[SourceLineLimit.MaxLines]] 行的 Scala 源文件，以及写下这条基线时的行数。
 *
 * 不在这张表里的文件不能超过上限，超了就拆开，不要往这里加。
 * 在这张表里的文件只许变短或保持不变。变短之后，把数字改成现在的行数。
 * 短到不超过上限时，把这一条删掉。数字不能改大。
 */
object SourceLineBaseline {

  val lines: Map[String, Int] = Map(
    "jam_self/src/main/scala/o/lartifa/jam/cool/qq/command/LLMMasterCommands.scala" -> 541,
    "jam_self/src/main/scala/o/lartifa/jam/engine/ssdl/parser/CommandParser.scala" -> 682,
    "jam_self/src/main/scala/o/lartifa/jam/llm/ChatCurrentImages.scala" -> 547,
    "jam_self/src/main/scala/o/lartifa/jam/llm/ChatFallbackService.scala" -> 2207,
    "jam_self/src/main/scala/o/lartifa/jam/llm/LLMChatConfig.scala" -> 726,
    "jam_self/src/main/scala/o/lartifa/jam/llm/ReplyBubbles.scala" -> 534,
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/social/SocialMemoryService.scala" -> 715,
    "jam_self/src/main/scala/o/lartifa/jam/llm/memory/topic_card/TopicCardMemoryEngine.scala" -> 573,
    "jam_self/src/main/scala/o/lartifa/jam/pool/BotPreferencePool.scala" -> 581,
    "jam_self/src/main/scala/o/lartifa/jam/pool/SocialMemoryPool.scala" -> 1605,
    "jam_self/src/test/scala/o/lartifa/jam/llm/ReplyDecisionModuleSpec.scala" -> 552,
    "jam_self/src/test/scala/o/lartifa/jam/llm/memory/social/TopicCardSocialIntegrationSpec.scala" -> 1223,
    "jam_self/src/test/scala/o/lartifa/jam/pool/SocialMemoryPoolSpec.scala" -> 815,
  )
}

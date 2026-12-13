package o.lartifa.jam.llm.memory.social

import com.typesafe.config.{Config, ConfigFactory}
import o.lartifa.jam.common.util.BetterConfig.*

/** 从 `memory.topic_card.social` 配置节点读取 [[SocialSettings]]。 */
object SocialSettingsLoader {

  def fromTopicCardConf(topicCardConf: Config): SocialSettings = {
    val d = SocialSettings()
    val n =
      if (topicCardConf.hasPath("social")) topicCardConf.getConfig("social")
      else ConfigFactory.empty()
    SocialSettings(
      enabled = n.getBooleanOrElse("enabled", d.enabled),
      maxPromptChars = math.max(40, n.getIntOrElse("max_prompt_chars", d.maxPromptChars)),
      maxMentionedPeople = math.max(0, n.getIntOrElse("max_mentioned_people", d.maxMentionedPeople)),
      maxRelations = math.max(0, n.getIntOrElse("max_relations", d.maxRelations)),
      relationMinEvidence = math.max(1, n.getIntOrElse("relation_min_evidence", d.relationMinEvidence)),
      maxFamiliarityStep = math.max(0, n.getIntOrElse("max_familiarity_step", d.maxFamiliarityStep)),
      maxAffinityStep = math.max(0, n.getIntOrElse("max_affinity_step", d.maxAffinityStep)),
      suppressTtlDays = math.max(1, n.getIntOrElse("suppress_ttl_days", d.suppressTtlDays)),
      aliasMatchTopN = math.max(1, n.getIntOrElse("alias_match_top_n", d.aliasMatchTopN)),
      topicFallbackCards = math.max(0, n.getIntOrElse("topic_fallback_cards", d.topicFallbackCards)),
      consolidateMinFacts = math.max(2, n.getIntOrElse("consolidate_min_facts", d.consolidateMinFacts)),
      impressionIdleDays = math.max(1, n.getIntOrElse("impression_idle_days", d.impressionIdleDays)),
      preferenceIdleDays = math.max(1, n.getIntOrElse("preference_idle_days", d.preferenceIdleDays)),
      meritIdleDays = math.max(1, n.getIntOrElse("merit_idle_days", d.meritIdleDays)),
      addressIdleDays = math.max(1, n.getIntOrElse("address_idle_days", d.addressIdleDays)),
      relationIdleDays = math.max(1, n.getIntOrElse("relation_idle_days", d.relationIdleDays)),
      strongRelationIdleDays =
        math.max(1, n.getIntOrElse("strong_relation_idle_days", d.strongRelationIdleDays)),
      maxFactsPerBucket = math.max(1, n.getIntOrElse("max_facts_per_bucket", d.maxFactsPerBucket)),
      maxAliasesPerPerson =
        math.max(1, n.getIntOrElse("max_aliases_per_person", d.maxAliasesPerPerson)),
      coldWakeupMaxPerPerson =
        math.max(0, n.getIntOrElse("cold_wakeup_max_per_person", d.coldWakeupMaxPerPerson)),
      reheatConfirmThreshold =
        math.max(1, n.getIntOrElse("reheat_confirm_threshold", d.reheatConfirmThreshold)),
      pendingTtlDays = math.max(1, n.getIntOrElse("pending_ttl_days", d.pendingTtlDays)),
      groupMemberCacheTtlMs =
        math.max(0L, n.getLongOrElse("group_member_cache_ttl_ms", d.groupMemberCacheTtlMs)),
    )
  }
}

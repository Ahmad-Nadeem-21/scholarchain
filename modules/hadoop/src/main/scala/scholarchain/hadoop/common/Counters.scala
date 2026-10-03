package scholarchain.hadoop.common

import org.apache.hadoop.mapreduce.TaskInputOutputContext

/** Hadoop counters. Group `scholarchain`; the names are a stable reporting contract of this module.
  *
  * Required by the work order: INPUT_RECORDS, ACCEPTED_RECORDS, REJECTED_RECORDS,
  * DUPLICATE_RECORDS, CONFLICT_RECORDS, OVERSIZE_BLOCKS, OVERSIZE_AUTHOR_TEAMS, EMITTED_PAIRS,
  * MISSING_KEY_RECORDS, SCHEMA_FAILURE_RECORDS. The others give detail.
  *
  * Counters are incremented only in mappers (once per input record) and reducers (once per key),
  * never in combiners, because a combiner may run zero or more times and would make counter values
  * nondeterministic.
  */
enum Counter:
  case INPUT_RECORDS
  case ACCEPTED_RECORDS
  case REJECTED_RECORDS
  case DUPLICATE_RECORDS
  case CONFLICT_RECORDS
  case OVERSIZE_BLOCKS
  case OVERSIZE_AUTHOR_TEAMS
  case EMITTED_PAIRS
  case MISSING_KEY_RECORDS
  case SCHEMA_FAILURE_RECORDS
  // Detail counters.
  case UNSUPPORTED_RECORDS
  case FLAGGED_RECORDS
  case MENTIONS_WRITTEN
  case PROFILES_WRITTEN
  case DERIVED_ENTITIES_WRITTEN
  case DERIVED_ENTITY_DUPLICATES_MERGED
  case PAIRS_WRITTEN
  case PAIRS_SAME_SOURCE_AUTHOR
  case OVERSIZE_TEAM_PAIRS_NOT_EXPANDED
  case TEAMS_WRITTEN
  case TEAMS_SINGLE_AUTHOR
  case TEAMS_NO_AUTHOR
  case IDENTIFIER_KEYS_EMITTED
  case IDENTIFIER_GROUPS_WRITTEN
  case IDENTIFIER_SINGLETONS
  case BLOCK_KEYS_EMITTED
  case BLOCKS_WRITTEN
  case BLOCK_SINGLETONS
  case OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED
  case MATCH_CANDIDATES_GENERATED
  case MATCH_CANDIDATES_WRITTEN
  case MIXED_MEMBER_TYPE_BLOCKS
  // Phase 4 repair-05.
  /** Works above `pairs.max-team-size` whose mention block members omit coauthor context. */
  case COAUTHOR_CONTEXT_OMITTED_WORKS

  /** Author mentions of those works (each emitted without coauthor context). */
  case COAUTHOR_CONTEXT_OMITTED_MENTIONS

  /** A stage recorded as completed with zero results because its input does not exist (for example
    * match-candidates after a blocking run that wrote no block). Reported by the driver, see
    * MatchCandidateJob.recordNoBlocks.
    */
  case EMPTY_INPUT_STAGES

object Counters:
  val Group = "scholarchain"

  /** The ten counters the work order requires; every job reports them, zero included. */
  val Required: Vector[Counter] = Vector(
    Counter.INPUT_RECORDS,
    Counter.ACCEPTED_RECORDS,
    Counter.REJECTED_RECORDS,
    Counter.DUPLICATE_RECORDS,
    Counter.CONFLICT_RECORDS,
    Counter.OVERSIZE_BLOCKS,
    Counter.OVERSIZE_AUTHOR_TEAMS,
    Counter.EMITTED_PAIRS,
    Counter.MISSING_KEY_RECORDS,
    Counter.SCHEMA_FAILURE_RECORDS
  )

  def inc(ctx: TaskInputOutputContext[?, ?, ?, ?], c: Counter, by: Long = 1L): Unit =
    if by != 0 then ctx.getCounter(Group, c.toString).increment(by)

  /** Creates the required counters (value 0) so they are visible even when nothing happened. */
  def register(ctx: TaskInputOutputContext[?, ?, ?, ?]): Unit =
    Required.foreach(c => ctx.getCounter(Group, c.toString))

import type { Migration } from './migrations.js';
import { v16EngineSession } from './migrations/v16-engine-session.js';
import { v17AutonomyCost } from './migrations/v17-autonomy-cost.js';
import { v18Playbook } from './migrations/v18-playbook.js';
import { v19Replication } from './migrations/v19-replication.js';
import { v20Lease } from './migrations/v20-lease.js';
import { v21Dedupe } from './migrations/v21-dedupe.js';
import { v22Cards } from './migrations/v22-cards.js';
import { v23Advice } from './migrations/v23-advice.js';
import { v24LifeEvent } from './migrations/v24-life-event.js';
import { v25Facts } from './migrations/v25-facts.js';
import { v26Vision } from './migrations/v26-vision.js';
import { v27Suggestion } from './migrations/v27-suggestion.js';
import { v28Decision } from './migrations/v28-decision.js';
import { v29Exec } from './migrations/v29-exec.js';
import { v30PhoneHub } from './migrations/v30-phone-hub.js';

/**
 * 扩展迁移（v16 起）。旧迁移（v1–v15）在 migrations.ts，只追加不修改。
 *   v16 engine_session、engine_health
 *   v17 autonomy_level、autonomy_stat、model_usage
 *   v18 playbook_run、playbook_draft；memory 增加 subject / attribute
 *   v19 hlc_state、oplog、repl_*（复制）
 *   v20 executor_lease、reminder_fire、reminder_miss
 *   v21 pending_action.dedupe_key、butler_task.interrupted_count
 *   v22 card、card_mute（R06 M3 卡片存储）
 *   v23 advice、advice_version（R06 M7 专家顾问存储）
 *   v24 life_event；v25 fact、fact_source；v26 media_item 看图列；v27 suggestion；v28 decision_memo v2 列；v29 exec_plan、exec_step
 *   v30 phone_replica、phone_backup（系统收敛 P2：手机副本与加密备份，契约 X3）
 */
export const EXT_MIGRATIONS: readonly Migration[] = [
  v16EngineSession,
  v17AutonomyCost,
  v18Playbook,
  v19Replication,
  v20Lease,
  v21Dedupe,
  v22Cards,
  v23Advice,
  v24LifeEvent,
  v25Facts,
  v26Vision,
  v27Suggestion,
  v28Decision,
  v29Exec,
  v30PhoneHub,
];

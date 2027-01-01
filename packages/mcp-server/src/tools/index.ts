import type { z } from 'zod';
import type { ToolDef } from '../tool.js';
import {
  butlerBriefing,
  financeQuery,
  goalLog,
  goalsOverview,
  matterCreate,
  matterDecide,
  matterHandoff,
  matterList,
  matterStep,
  matterUpdate,
  matterWait,
} from './butler.js';
import { calendarQuery } from './calendar.js';
import { cardPresent } from './cards.js';
import { advicePublish } from './advice.js';
import { factsQuery, factsUpsert } from './facts.js';
import { decisionCard, decisionReview } from './decision.js';
import { docIngest } from './docs.js';
import {
  playbookAnswer,
  playbookDraftDecide,
  playbookDraftList,
  playbookList,
  playbookStart,
  playbookStepDone,
} from './playbooks.js';
import { budgetSet, budgetStatus, planCreate, planList, planUpdate } from './plans.js';
import { webFetch } from './web.js';
import {
  decisionMemo,
  insightList,
  insightRaise,
  mediaSearch,
  profileConfirm,
  profileLearn,
  profileRead,
  reviewList,
  webSearch,
} from './mind.js';
import { routineCancel, routineCreate, routineList } from './routines.js';
import { personaUpdate, weatherQuery } from './persona.js';
import {
  capabilitiesList,
  capabilityRequest,
  notifyOwner,
  observationsRead,
  stewardForget,
  stewardNote,
  stewardSchedule,
} from './steward.js';
import { memoryDelete, memoryReplace, memorySave, memorySearch } from './memory.js';
import {
  familyRemind,
  reminderCreate,
  reminderDelete,
  reminderList,
  reminderUpdate,
} from './reminder.js';

/** 工具清单。新增工具在此注册。 */
export const TOOLS: readonly ToolDef[] = [
  erase(memorySave),
  erase(memoryReplace),
  erase(memorySearch),
  erase(memoryDelete),
  erase(reminderCreate),
  erase(reminderList),
  erase(reminderUpdate),
  erase(reminderDelete),
  // 替家人操心（docs/ITERATIONS.md V7）
  erase(familyRemind),
  // 管家（docs/BUTLER_UPGRADE.md 3.1）
  erase(butlerBriefing),
  erase(matterList),
  erase(matterCreate),
  erase(matterUpdate),
  erase(matterStep),
  // 一本账推进（docs/TAKEOVER.md B3）：交接、等外部、请你决定
  erase(matterHandoff),
  erase(matterWait),
  erase(matterDecide),
  erase(financeQuery),
  erase(goalsOverview),
  erase(goalLog),
  // 日历（docs/PRODUCT_BACKLOG.md 3A.1）
  erase(calendarQuery),
  // 自主管家（docs/STEWARD.md）
  erase(observationsRead),
  erase(stewardNote),
  erase(stewardForget),
  erase(stewardSchedule),
  erase(notifyOwner),
  erase(capabilitiesList),
  erase(capabilityRequest),
  // 对标 Muse（docs/BENCHMARK_MUSE.md）：计划、预算、网页查询
  erase(planCreate),
  erase(planUpdate),
  erase(planList),
  erase(budgetSet),
  erase(budgetStatus),
  erase(webFetch),
  // 对标顶级个人智能体（docs/BENCHMARK.md）：定时任务、“管家眼中的我”、天气
  erase(routineCreate),
  erase(routineList),
  erase(routineCancel),
  erase(personaUpdate),
  erase(weatherQuery),
  // 懂我的管家（.kiro/specs/standalone-mobile-runtime 需求 26–29）
  erase(profileRead),
  erase(profileLearn),
  erase(profileConfirm),
  erase(decisionMemo),
  erase(insightRaise),
  erase(insightList),
  erase(reviewList),
  erase(mediaSearch),
  erase(webSearch),
  // 剧本：照着流程办事与起草（.kiro/specs/standalone-mobile-runtime 需求 8.2、8.3、8.5）
  erase(playbookList),
  erase(playbookStart),
  erase(playbookAnswer),
  erase(playbookStepDone),
  erase(playbookDraftList),
  erase(playbookDraftDecide),
  // 文件归档：拍照 / 截图转写的账单、证件、合同、处方（需求 9）
  erase(docIngest),
  // 精美卡片呈现（R06 M3，SPEC §10.4）
  erase(cardPresent),
  // 专家顾问（R06 M7，SPEC §13.7）
  erase(advicePublish),
  // E3 事实层 / E5 决策卡 v2
  erase(factsQuery),
  erase(factsUpsert),
  erase(decisionCard),
  erase(decisionReview),
];

/**
 * 擦除具体参数类型以便放进同一数组。安全性由执行器保证：
 * 每次调用前都用 tool.input 重新校验参数，run 收到的一定是校验后的对象。
 */
function erase<S extends z.ZodRawShape>(tool: ToolDef<S>): ToolDef {
  return tool as unknown as ToolDef;
}

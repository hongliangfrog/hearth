// 决策量化函数的实现在 @hearth/core（decide-calc.ts），mcp-server 的 decision_card 工具也要用它。
export {
  monthlyPayment,
  totalInterest,
  balanceAfter,
  loanPrepay,
  installmentApr,
  compareTotal,
} from '@hearth/core';
export type { PrepayResult } from '@hearth/core';

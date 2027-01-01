import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    include: ['packages/*/test/**/*.test.ts', 'apps/*/test/**/*.test.ts'],
    environment: 'node',
    // 测试中的日志不输出，避免干扰结果
    env: { LOG_LEVEL: 'silent' },
  },
});
